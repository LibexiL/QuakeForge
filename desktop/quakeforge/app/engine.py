"""Engine: owns the catalog, the data sources and the alert rules, and
broadcasts changes to the UI. All persistence is atomic and debounced."""
from __future__ import annotations

import logging
from datetime import datetime

from PySide6.QtCore import QObject, QTimer, Signal

from ..core.alerts import AlertEngine
from ..core.merge import Catalog, Change, DAY
from ..core.parse import ids_in
from .net import EmscStream, UsgsPoller, now_ms
from .settings import Settings, atomic_write_json, data_dir, read_json

log = logging.getLogger(__name__)


class Engine(QObject):
    changed = Signal(list)        # list[Change]
    reset = Signal()              # whole catalog replaced (cache load / clear)
    alerts = Signal(list)         # list[Alert]
    source_status = Signal(str, bool, str)   # source, ok, message

    def __init__(self, settings: Settings, parent=None) -> None:
        super().__init__(parent)
        self.s = settings
        self.catalog = Catalog(retention_ms=(settings.retention_days + 1) * DAY)
        self.alert_engine = AlertEngine(settings.alerts)
        self.cache_path = data_dir() / "events.json"
        self.state_path = data_dir() / "alert_state.json"
        self.dirty = False
        self.paused_until = 0

        self.usgs = UsgsPoller(settings.usgs_interval_s, self)
        self.usgs.batch.connect(self._on_usgs)
        self.usgs.status.connect(lambda ok, m: self.source_status.emit("USGS", ok, m))
        self.emsc = EmscStream(self)
        self.emsc.solution.connect(self._on_emsc)
        self.emsc.backfill.connect(self._on_emsc_backfill)
        self.emsc.status.connect(lambda ok, m: self.source_status.emit("EMSC", ok, m))

        self.save_timer = QTimer(self)
        self.save_timer.setInterval(60_000)
        self.save_timer.timeout.connect(self.save_if_dirty)
        # notice when the computer wakes from sleep/hibernate and catch up immediately
        self._last_beat = now_ms()
        self.wake_timer = QTimer(self)
        self.wake_timer.setInterval(5000)
        self.wake_timer.timeout.connect(self._heartbeat)
        self.prune_timer = QTimer(self)
        self.prune_timer.setInterval(30 * 60_000)
        self.prune_timer.timeout.connect(self.prune)

    # ------------------------------------------------------------ lifecycle
    def load_cache(self) -> None:
        self.catalog.load_dict(read_json(self.cache_path, {}))
        self.alert_engine.load_state(read_json(self.state_path, {}))
        self.catalog.prune(now_ms())
        log.info("Loaded %d cached events", len(self.catalog.events))
        self.reset.emit()

    def start(self) -> None:
        self.usgs.start()
        if self.s.emsc_enabled:
            self.emsc.start()
        self.save_timer.start()
        self.prune_timer.start()
        self.wake_timer.start()

    def stop(self) -> None:
        self.usgs.stop()
        self.emsc.stop()
        self.save_if_dirty(force=True)

    def apply_settings(self) -> None:
        self.alert_engine.rules = self.s.alerts
        self.catalog.retention_ms = (self.s.retention_days + 1) * DAY
        self.usgs.set_interval(self.s.usgs_interval_s)
        if self.s.emsc_enabled:
            self.emsc.start()
        else:
            self.emsc.stop()

    def refresh_now(self) -> None:
        self.usgs.refresh_now()

    def _heartbeat(self) -> None:
        now = now_ms()
        gap = now - self._last_beat
        self._last_beat = now
        if gap > 30_000:
            log.info("Woke up after %d s asleep: refreshing everything", gap // 1000)
            self.usgs.refresh_now()
            if self.s.emsc_enabled:
                self.emsc.reconnect()

    def clear_cache(self) -> None:
        self.catalog.events.clear()
        self.catalog.load_dict({})
        self.dirty = True
        self.save_if_dirty(force=True)
        self.reset.emit()
        self.usgs.feeds["week"].etag = b""
        self.usgs.feeds["week"].last_modified = b""
        self.usgs.feeds["day"].etag = b""
        self.usgs.feeds["day"].last_modified = b""
        self.usgs.feeds["hour"].etag = b""
        self.usgs.feeds["hour"].last_modified = b""
        self.usgs.start()

    def save_if_dirty(self, force: bool = False) -> None:
        if not (self.dirty or force):
            return
        try:
            atomic_write_json(self.cache_path, self.catalog.to_dict())
            atomic_write_json(self.state_path, self.alert_engine.state())
            self.dirty = False
        except Exception:  # noqa: BLE001
            log.exception("Saving cache failed")

    def prune(self) -> None:
        gone = self.catalog.prune(now_ms())
        if gone:
            self.alert_engine.forget_missing(set(self.catalog.events))
            self.dirty = True
            self.reset.emit()

    # -------------------------------------------------------------- inputs
    def _on_usgs(self, feed: str, sols: list, generated, window_ms: int) -> None:
        now = now_ms()
        changes = self.catalog.upsert_many(sols, now)
        if feed == "day" and generated:
            changes += self.catalog.reconcile_usgs(ids_in(sols), generated - window_ms,
                                                   generated, now)
        self._publish(changes, now)

    def _on_emsc(self, action: str, sol) -> None:
        self.usgs.kick_live()      # USGS often has its own solution moments later; go get it
        now = now_ms()
        c = self.catalog.upsert(sol, now)
        if c is not None:
            self._publish([c], now)

    def _on_emsc_backfill(self, sols: list) -> None:
        now = now_ms()
        self._publish(self.catalog.upsert_many(sols, now), now)

    def _publish(self, changes: list[Change], now: int) -> None:
        if not changes:
            return
        self.dirty = True
        try:
            self.changed.emit(changes)
        except Exception:  # noqa: BLE001
            log.exception("UI update failed")
        try:
            lt = datetime.now()
            al = self.alert_engine.evaluate(changes, now, lt.hour * 60 + lt.minute)
            if al and now < self.paused_until:
                log.info("Alerts paused; suppressed %d", len(al))
                al = []
            if al:
                self.alerts.emit(al)
        except Exception:  # noqa: BLE001
            log.exception("Alert evaluation failed")
