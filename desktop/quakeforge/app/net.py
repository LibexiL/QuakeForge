"""Network sources. Everything runs on Qt's event loop (no threads), with
timeouts, conditional requests, exponential backoff and auto-reconnect, so a
flaky connection can never freeze or crash the app.
"""
from __future__ import annotations

import json
import logging
import time
from datetime import datetime, timezone

from PySide6.QtCore import QByteArray, QObject, QTimer, QUrl, Signal
from PySide6.QtNetwork import QNetworkAccessManager, QNetworkReply, QNetworkRequest

from .. import __version__
from ..core.parse import parse_emsc_collection, parse_emsc_message, parse_usgs_collection

log = logging.getLogger(__name__)
UA = f"QuakeForge/{__version__} (+https://github.com/LibexiL/QuakeForge)"

USGS_BASE = "https://earthquake.usgs.gov/earthquakes/feed/v1.0/summary/"
# The summary feeds are rebuilt about once a minute and cached; the FDSN event service reads
# the live catalog, so asking it "what changed since last time" gets quakes up to a minute sooner.
USGS_LIVE = "https://earthquake.usgs.gov/fdsnws/event/1/query"
EMSC_WS = "wss://www.seismicportal.eu/standing_order/websocket"
EMSC_FDSN = "https://www.seismicportal.eu/fdsnws/event/1/query"

DAY_MS = 86_400_000


def now_ms() -> int:
    return int(time.time() * 1000)


def get_header(reply: QNetworkReply, name: str) -> bytes:
    """rawHeader() takes str, bytes or QByteArray depending on the PySide6
    version; try each so a binding change can never break data loading."""
    for arg in (name, name.encode(), QByteArray(name.encode())):
        try:
            v = reply.rawHeader(arg)
            return bytes(v) if v else b""
        except TypeError:
            continue
    return b""


def set_header(req: QNetworkRequest, name: str, value: bytes) -> None:
    for k, v in ((name.encode(), value), (QByteArray(name.encode()), QByteArray(value)),
                 (name, value.decode("latin-1"))):
        try:
            req.setRawHeader(k, v)
            return
        except TypeError:
            continue


class _Feed:
    def __init__(self, name: str, file: str, interval_s: int, window_ms: int) -> None:
        self.name = name
        self.url = USGS_BASE + file
        self.interval_s = interval_s
        self.window_ms = window_ms
        self.etag = b""
        self.last_modified = b""
        self.fails = 0
        self.busy = False
        self.timer: QTimer | None = None


class UsgsPoller(QObject):
    batch = Signal(str, list, object, int)   # feed, solutions, generated_ms, window_ms
    status = Signal(bool, str)               # ok, message

    def __init__(self, interval_s: int, parent=None) -> None:
        super().__init__(parent)
        self.nam = QNetworkAccessManager(self)
        self.live_since = 0
        self._last_kick = 0
        self.feeds = {
            "live": _Feed("live", "", interval_s, 3_600_000),
            "hour": _Feed("hour", "all_hour.geojson", 60, 3_600_000),
            "day": _Feed("day", "all_day.geojson", 120, DAY_MS),
            "week": _Feed("week", "all_week.geojson", 1800, 7 * DAY_MS),
        }
        for f in self.feeds.values():
            t = QTimer(self)
            t.setSingleShot(True)
            t.timeout.connect(lambda f=f: self._fetch(f))
            f.timer = t
        self.last_ok = 0
        self.running = False

    def start(self) -> None:
        self.running = True
        # week first (history), then day, then the fast hourly loop
        self._fetch(self.feeds["week"])
        QTimer.singleShot(1500, lambda: self._fetch(self.feeds["day"]))
        QTimer.singleShot(2500, lambda: self._fetch(self.feeds["hour"]))
        QTimer.singleShot(3500, lambda: self._fetch(self.feeds["live"]))

    def stop(self) -> None:
        self.running = False
        for f in self.feeds.values():
            f.timer.stop()

    def set_interval(self, s: int) -> None:
        self.feeds["live"].interval_s = max(5, int(s))

    def kick_live(self) -> None:
        """Check USGS's live catalog right now (e.g. because EMSC just pushed a quake)."""
        f = self.feeds["live"]
        if not self.running or f.busy or now_ms() - self._last_kick < 5000:
            return
        self._last_kick = now_ms()
        f.timer.stop()
        self._fetch(f)

    def refresh_now(self) -> None:
        for n in ("live", "hour", "day"):
            f = self.feeds[n]
            f.timer.stop()
            self._fetch(f)

    def _schedule(self, f: _Feed) -> None:
        if not self.running:
            return
        delay = f.interval_s if f.fails == 0 else min(300, f.interval_s * (2 ** min(f.fails, 6)))
        f.timer.start(int(delay * 1000))

    def _fetch(self, f: _Feed) -> None:
        if not self.running or f.busy:
            return
        f.busy = True
        url = f.url
        if f.name == "live":
            since = (self.live_since or now_ms() - 20 * 60_000) - 2 * 60_000   # overlap: never miss an update
            iso = datetime.fromtimestamp(since / 1000, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S")
            url = f"{USGS_LIVE}?format=geojson&orderby=time&limit=1000&updatedafter={iso}"
        req = QNetworkRequest(QUrl(url))
        set_header(req, "User-Agent", UA.encode())
        if f.etag:
            set_header(req, "If-None-Match", f.etag)
        if f.last_modified:
            set_header(req, "If-Modified-Since", f.last_modified)
        req.setTransferTimeout(25_000)
        reply = self.nam.get(req)
        reply.finished.connect(lambda r=reply, f=f: self._done(f, r))

    def _done(self, f: _Feed, reply: QNetworkReply) -> None:
        f.busy = False
        try:
            code = reply.attribute(QNetworkRequest.Attribute.HttpStatusCodeAttribute) or 0
            if reply.error() != QNetworkReply.NetworkError.NoError and code != 304:
                raise RuntimeError(reply.errorString())
            if code == 204 and f.name == "live":      # nothing changed
                f.fails = 0
                self.live_since = now_ms() - 30_000
                self.last_ok = now_ms()
                self.status.emit(True, "USGS up to date")
                return
            if code == 304:
                f.fails = 0
                self.last_ok = now_ms()
                self.status.emit(True, "USGS up to date")
                return
            data = bytes(reply.readAll())
            doc = json.loads(data)
            sols, generated = parse_usgs_collection(doc)
            if f.name == "live":
                self.live_since = (generated or now_ms()) - 30_000
                self.last_ok = now_ms()
                f.fails = 0
                if sols:
                    log.debug("USGS live: %d updated events", len(sols))
                    self.batch.emit(f.name, sols, generated, f.window_ms)
                return
            try:
                f.etag = get_header(reply, "ETag")
                f.last_modified = get_header(reply, "Last-Modified")
            except Exception:  # noqa: BLE001 - caching headers are optional
                f.etag = f.last_modified = b""
            f.fails = 0
            (log.info if f.name != "hour" else log.debug)("USGS %s: %d events", f.name, len(sols))
            self.last_ok = now_ms()
            self.status.emit(True, f"USGS {f.name}: {len(sols)} events")
            self.batch.emit(f.name, sols, generated, f.window_ms)
        except Exception as e:  # noqa: BLE001
            f.fails += 1
            log.warning("USGS %s fetch failed (%d): %s", f.name, f.fails, e)
            self.status.emit(False, f"USGS: {e}")
        finally:
            reply.deleteLater()
            self._schedule(f)


class EmscStream(QObject):
    """EMSC Seismic Portal real-time websocket + FDSN backfill."""
    solution = Signal(str, object)        # action, Solution
    backfill = Signal(list)
    status = Signal(bool, str)

    def __init__(self, parent=None) -> None:
        super().__init__(parent)
        self.nam = QNetworkAccessManager(self)
        self.ws = None
        self.enabled = False
        self.connected = False
        self.fails = 0
        self.last_activity = 0
        self.disconnected_at = 0
        self.last_msg = 0
        self.reconnect_timer = QTimer(self)
        self.reconnect_timer.setSingleShot(True)
        self.reconnect_timer.timeout.connect(self._open)
        self.watchdog = QTimer(self)
        self.watchdog.setInterval(30_000)
        self.watchdog.timeout.connect(self._tick)
        self.backfill_timer = QTimer(self)
        self.backfill_timer.setInterval(10 * 60_000)
        self.backfill_timer.timeout.connect(lambda: self._backfill(now_ms() - 2 * 3_600_000))
        try:
            from PySide6.QtWebSockets import QWebSocket  # noqa: F401
            self._ws_ok = True
        except Exception:  # noqa: BLE001
            log.warning("QtWebSockets unavailable; EMSC realtime disabled (backfill only)")
            self._ws_ok = False

    def start(self) -> None:
        if self.enabled:
            return
        self.enabled = True
        self._backfill(now_ms() - DAY_MS)
        self.backfill_timer.start()
        self.watchdog.start()
        self._open()

    def stop(self) -> None:
        self.enabled = False
        self.reconnect_timer.stop()
        self.watchdog.stop()
        self.backfill_timer.stop()
        if self.ws is not None:
            try:
                self.ws.abort()
            except Exception:  # noqa: BLE001
                pass
            self.ws.deleteLater()
            self.ws = None
        self.connected = False
        self.status.emit(False, "EMSC off")

    def reconnect(self) -> None:
        """Drop and reopen the push connection (after the computer wakes from sleep)."""
        if self.enabled:
            self.disconnected_at = self.disconnected_at or now_ms() - 60_000
            self._open()

    def _open(self) -> None:
        if not self.enabled or not self._ws_ok:
            return
        from PySide6.QtWebSockets import QWebSocket
        if self.ws is not None:
            try:
                self.ws.abort()
            except Exception:  # noqa: BLE001
                pass
            self.ws.deleteLater()
        ws = QWebSocket("", parent=self)
        ws.connected.connect(self._on_connected)
        ws.disconnected.connect(self._on_disconnected)
        ws.textMessageReceived.connect(self._on_text)
        ws.pong.connect(lambda *_: self._touch())
        err = getattr(ws, "errorOccurred", None) or getattr(ws, "error", None)
        if err is not None:
            try:
                err.connect(lambda *_: log.warning("EMSC websocket error: %s", ws.errorString()))
            except Exception:  # noqa: BLE001
                pass
        self.ws = ws
        self.last_activity = now_ms()
        ws.open(QUrl(EMSC_WS))

    def _touch(self) -> None:
        self.last_activity = now_ms()

    def _on_connected(self) -> None:
        self.connected = True
        self.fails = 0
        self._touch()
        self.status.emit(True, "EMSC live")
        log.info("EMSC websocket connected")
        if self.disconnected_at:
            self._backfill(self.disconnected_at - 10 * 60_000)
            self.disconnected_at = 0

    def _on_disconnected(self) -> None:
        was = self.connected
        self.connected = False
        if was:
            self.disconnected_at = now_ms()
        if not self.enabled:
            return
        self.fails += 1
        delay = min(60, 2 ** min(self.fails, 6))
        self.status.emit(False, f"EMSC reconnecting in {delay}s")
        self.reconnect_timer.start(delay * 1000)

    def _tick(self) -> None:
        if not self.enabled or self.ws is None:
            return
        if self.connected:
            try:
                self.ws.ping(b"qf")
            except Exception:  # noqa: BLE001
                pass
        if now_ms() - self.last_activity > 150_000:
            log.info("EMSC websocket silent for too long; reconnecting")
            self.connected = False
            self.disconnected_at = self.disconnected_at or now_ms()
            self._open()

    def _on_text(self, text: str) -> None:
        self._touch()
        self.last_msg = now_ms()
        try:
            action, sol = parse_emsc_message(json.loads(text))
        except Exception:  # noqa: BLE001
            return
        if sol is not None:
            self.solution.emit(action, sol)

    def _backfill(self, since_ms: int) -> None:
        if not self.enabled:
            return
        start = datetime.fromtimestamp(since_ms / 1000, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S")
        url = QUrl(f"{EMSC_FDSN}?format=json&limit=2500&orderby=time&start={start}")
        req = QNetworkRequest(url)
        set_header(req, "User-Agent", UA.encode())
        req.setTransferTimeout(40_000)
        reply = self.nam.get(req)
        reply.finished.connect(lambda r=reply: self._backfill_done(r))

    def _backfill_done(self, reply: QNetworkReply) -> None:
        try:
            code = reply.attribute(QNetworkRequest.Attribute.HttpStatusCodeAttribute) or 0
            if code == 204:
                return
            if reply.error() != QNetworkReply.NetworkError.NoError:
                raise RuntimeError(reply.errorString())
            sols = parse_emsc_collection(json.loads(bytes(reply.readAll())))
            log.info("EMSC backfill: %d events", len(sols))
            if sols:
                self.backfill.emit(sols)
        except Exception as e:  # noqa: BLE001
            log.warning("EMSC backfill failed: %s", e)
        finally:
            reply.deleteLater()
