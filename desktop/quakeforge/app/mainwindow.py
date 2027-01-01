"""Main window: event list, live map, details pane and status bar."""
from __future__ import annotations

import json
import os
import logging
import time
from pathlib import Path

from PySide6.QtCore import QItemSelectionModel, QObject, Qt, QTimer, QUrl, Signal, Slot
from PySide6.QtGui import QAction, QCloseEvent, QKeySequence
from PySide6.QtWidgets import (QAbstractItemView, QCheckBox, QComboBox, QDoubleSpinBox,
                               QHBoxLayout, QHeaderView, QLabel, QLineEdit, QMainWindow,
                               QPushButton, QSizePolicy, QSplitter, QTableView, QTextBrowser,
                               QToolBar, QToolButton, QVBoxLayout, QWidget)

from ..core.merge import Change
from ..core.track import TrackRules, pick_track_target
from ..core.model import fmt_mag
from .details import details_html
from .engine import Engine
from .models import (C_MAG, C_TIME, KEY_ROLE, EventFilterProxy, EventTableModel, MagDelegate,
                     WINDOWS)
from .net import now_ms
from .settings import Settings

log = logging.getLogger(__name__)
def _web_dir() -> Path:
    """Bundled builds ship the shared map in app/web; source checkouts use ../shared/web."""
    here = Path(__file__).resolve().parent
    for d in (here / "web", here.parents[2] / "shared" / "web"):
        if (d / "map.html").exists():
            return d
    return here / "web"


WEB_DIR = _web_dir()


class MapBridge(QObject):
    selected = Signal(str)
    loaded = Signal()

    @Slot(str)
    def select(self, key: str) -> None:
        if key:
            self.selected.emit(key)

    @Slot()
    def ready(self) -> None:
        self.loaded.emit()


class StatusDot(QLabel):
    def __init__(self, name: str) -> None:
        super().__init__()
        self.name = name
        self.ok = None
        self.msg = ""
        self.setTextFormat(Qt.TextFormat.RichText)

    def set_state(self, ok, text: str) -> None:
        color = "#8e8e93" if ok is None else ("#30d158" if ok else "#ff453a")
        self.setText(f"<span style='color:{color}'>●</span> <b>{self.name}</b> {text}")


class MainWindow(QMainWindow):
    open_settings = Signal()
    quit_requested = Signal()

    def __init__(self, settings: Settings, engine: Engine, icon) -> None:
        super().__init__()
        self.s = settings
        self.engine = engine
        self.setWindowTitle("TremorTracker")
        self.setWindowIcon(icon)
        self.resize(1400, 860)
        self.really_quit = False
        self.map_ready = False
        self.map_dirty = False
        self._last_map_sig = None
        self.selected_key: str | None = None
        self._syncing = False

        # ---------------- toolbar
        tb = QToolBar("Main")
        tb.setMovable(False)
        self.addToolBar(tb)
        title = QLabel("<b style='font-size:13pt'>TremorTracker</b>")
        tb.addWidget(title)
        tb.addSeparator()
        tb.addWidget(QLabel("Min M"))
        self.min_mag = QDoubleSpinBox()
        self.min_mag.setRange(-1.0, 9.0)
        self.min_mag.setSingleStep(0.5)
        self.min_mag.setDecimals(1)
        self.min_mag.setValue(self.s.list_min_mag)
        tb.addWidget(self.min_mag)
        self.window_box = QComboBox()
        self.window_box.addItems(["Past hour", "Past day", "Past week"])
        self.window_box.setCurrentIndex(["hour", "day", "week"].index(self.s.list_window)
                                        if self.s.list_window in WINDOWS else 1)
        tb.addWidget(self.window_box)
        self.near = QCheckBox("Near home")
        self.near.setChecked(self.s.near_me_only)
        self.near.setToolTip("Only show events within your local alert radius")
        tb.addWidget(self.near)
        self.search = QLineEdit()
        self.search.setPlaceholderText("Search places…  (Ctrl+F)")
        self.search.setClearButtonEnabled(True)
        self.search.setMaximumWidth(260)
        tb.addWidget(self.search)
        spacer = QWidget()
        spacer.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Preferred)
        tb.addWidget(spacer)
        self.usgs_dot = StatusDot("USGS")
        self.emsc_dot = StatusDot("EMSC")
        self.usgs_dot.set_state(None, "connecting…")
        self.emsc_dot.set_state(None, "off" if not self.s.emsc_enabled else "connecting…")
        tb.addWidget(self.usgs_dot)
        tb.addWidget(QLabel("  "))
        tb.addWidget(self.emsc_dot)
        tb.addSeparator()
        self.track_act = QAction("🎯 Auto-track", self)
        self.track_act.setCheckable(True)
        self.track_act.setChecked(self.s.track_enabled)
        self.track_act.setToolTip("Fly the map to new quakes automatically (settings: ⚙ → Auto-track)")
        self.track_act.toggled.connect(self._track_toggled)
        tb.addAction(self.track_act)
        self.update_act = QAction("⬆ Update", self)
        self.update_act.setVisible(False)
        tb.addAction(self.update_act)
        self.mute_btn = QToolButton()
        self.mute_btn.setCheckable(True)
        self.mute_btn.setToolTip("Mute sounds and voice")
        self._update_mute_text()
        self.track_act.blockSignals(True)
        self.track_act.setChecked(self.s.track_enabled)
        self.track_act.blockSignals(False)
        tb.addWidget(self.mute_btn)
        refresh = QAction("⟳ Refresh", self)
        refresh.setShortcut(QKeySequence("F5"))
        refresh.triggered.connect(self.engine.refresh_now)
        tb.addAction(refresh)
        settings_act = QAction("⚙ Settings", self)
        settings_act.setShortcut(QKeySequence("Ctrl+,"))
        settings_act.triggered.connect(self.open_settings.emit)
        tb.addAction(settings_act)
        find = QAction(self)
        find.setShortcut(QKeySequence.StandardKey.Find)
        find.triggered.connect(lambda: (self.search.setFocus(), self.search.selectAll()))
        self.addAction(find)
        quit_act = QAction(self)
        quit_act.setShortcut(QKeySequence("Ctrl+Q"))
        quit_act.triggered.connect(self.quit_requested.emit)
        self.addAction(quit_act)

        # ---------------- banner (for big alerts)
        self.banner = QLabel()
        self.banner.setObjectName("banner")
        self.banner.setVisible(False)
        self.banner.setWordWrap(True)
        self.banner_close = QPushButton("Dismiss")
        self.banner_close.setVisible(False)
        self.banner_close.clicked.connect(self.hide_banner)
        self.banner_key = None
        self.banner.mousePressEvent = lambda e: self.banner_key and self.select_key(self.banner_key, True)

        # ---------------- table
        self.model = EventTableModel(engine.catalog, settings, self)
        self.proxy = EventFilterProxy(settings, self)
        self.proxy.setSourceModel(self.model)
        self.table = QTableView()
        self.table.setModel(self.proxy)
        self.table.setSortingEnabled(True)
        self.table.sortByColumn(C_TIME, Qt.SortOrder.DescendingOrder)
        self.table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        self.table.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        self.table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        self.table.setAlternatingRowColors(True)
        self.table.setShowGrid(False)
        self.table.setWordWrap(False)
        self.table.verticalHeader().setVisible(False)
        self.table.verticalHeader().setDefaultSectionSize(28)
        self.table.setItemDelegateForColumn(C_MAG, MagDelegate(self.table))
        h = self.table.horizontalHeader()
        h.setSectionResizeMode(QHeaderView.ResizeMode.Interactive)
        h.setStretchLastSection(True)
        for col, w in enumerate([58, 235, 150, 64, 76, 110]):
            self.table.setColumnWidth(col, w)
        self.table.selectionModel().currentRowChanged.connect(self._on_row)

        # ---------------- map
        self.bridge = MapBridge(self)
        self.bridge.selected.connect(lambda k: self.select_key(k, False))
        self.bridge.loaded.connect(self._on_map_ready)
        self.map_view = self._make_map()

        # ---------------- details
        self.details = QTextBrowser()
        self.details.setOpenExternalLinks(True)
        self.details.setHtml(details_html(None, self.s, self.s.theme != "light"))

        right = QSplitter(Qt.Orientation.Vertical)
        right.addWidget(self.map_view)
        right.addWidget(self.details)
        right.setStretchFactor(0, 3)
        right.setStretchFactor(1, 2)
        main = QSplitter(Qt.Orientation.Horizontal)
        main.addWidget(self.table)
        main.addWidget(right)
        main.setStretchFactor(0, 4)
        main.setStretchFactor(1, 5)
        main.setSizes([700, 700])
        self.main_split, self.right_split = main, right

        central = QWidget()
        lay = QVBoxLayout(central)
        lay.setContentsMargins(6, 4, 6, 4)
        bl = QHBoxLayout()
        bl.addWidget(self.banner, 1)
        bl.addWidget(self.banner_close)
        lay.addLayout(bl)
        lay.addWidget(main, 1)
        self.setCentralWidget(central)

        self.stats = QLabel()
        self.statusBar().addWidget(self.stats, 1)
        self.clock = QLabel()
        self.statusBar().addPermanentWidget(self.clock)

        # ---------------- wiring
        self.min_mag.valueChanged.connect(self._filters_changed)
        self.window_box.currentIndexChanged.connect(self._filters_changed)
        self.near.toggled.connect(self._filters_changed)
        self.search.textChanged.connect(self._search_changed)
        engine.changed.connect(self.on_changes)
        engine.reset.connect(self.on_reset)
        engine.source_status.connect(self.on_source_status)

        self.map_timer = QTimer(self)
        self.map_timer.setSingleShot(True)
        self.map_timer.timeout.connect(self.push_map)
        self.sleep_timer = QTimer(self)
        self.sleep_timer.setSingleShot(True)
        self.sleep_timer.setInterval(int(os.environ.get("QF_MAP_SLEEP_MS", "60000")))
        self.sleep_timer.timeout.connect(self._sleep_map)
        self.tracked: set[str] = set()
        self.track_return = QTimer(self)
        self.track_return.setSingleShot(True)
        self.track_return.timeout.connect(
            lambda: self._js(f"QF.overview({str(self.s.track_respect_user).lower()})"))
        self.tick_timer = QTimer(self)
        self.tick_timer.setInterval(1000)
        self.tick_timer.timeout.connect(self._tick)
        self.tick_timer.start()
        self._ticks = 0

    # ------------------------------------------------------------ map setup
    def _make_map(self) -> QWidget:
        try:
            from PySide6.QtWebChannel import QWebChannel
            from PySide6.QtWebEngineCore import QWebEngineSettings
            from PySide6.QtWebEngineWidgets import QWebEngineView
        except Exception:  # noqa: BLE001
            log.exception("QtWebEngine unavailable; map disabled")
            lbl = QLabel("Map unavailable (QtWebEngine could not be loaded).")
            lbl.setAlignment(Qt.AlignmentFlag.AlignCenter)
            self.web = None
            return lbl
        from PySide6.QtWebEngineCore import QWebEnginePage

        class LoggingPage(QWebEnginePage):
            """Sends the map page's console output to the TremorTracker log."""
            def javaScriptConsoleMessage(self, level, message, line, source):  # noqa: N802
                log.info("map js [%s] %s (line %s)", getattr(level, "name", level), message, line)

        view = QWebEngineView()
        view.setPage(LoggingPage(view))
        view.page().loadFinished.connect(lambda ok: log.info("map page loaded: %s (%s)", ok, WEB_DIR))
        st = view.settings()
        st.setAttribute(QWebEngineSettings.WebAttribute.LocalContentCanAccessRemoteUrls, True)
        st.setAttribute(QWebEngineSettings.WebAttribute.LocalContentCanAccessFileUrls, True)
        self.channel = QWebChannel(view.page())
        self.channel.registerObject("bridge", self.bridge)
        view.page().setWebChannel(self.channel)
        view.setUrl(QUrl.fromLocalFile(str(WEB_DIR / "map.html")))
        view.page().renderProcessTerminated.connect(self._on_map_crash)
        self.web = view
        return view

    def map_pixel_report(self) -> str:
        """Self-test helper: what is actually on screen where the map is."""
        try:
            from PySide6.QtGui import QGuiApplication
            if self.web is None:
                return "no map widget"
            scr = QGuiApplication.primaryScreen()
            img = scr.grabWindow(0).toImage()
            tl = self.web.mapToGlobal(self.web.rect().topLeft())
            w, h = self.web.width(), self.web.height()
            dpr = scr.devicePixelRatio()
            cols = {}
            black = total = 0
            for j in range(12):
                for i in range(16):
                    x = int((tl.x() + (i + 0.5) * w / 16) * dpr)
                    y = int((tl.y() + (j + 0.5) * h / 12) * dpr)
                    if not (0 <= x < img.width() and 0 <= y < img.height()):
                        continue
                    c = img.pixelColor(x, y)
                    total += 1
                    if max(c.red(), c.green(), c.blue()) < 12:
                        black += 1
                    key = (c.red() // 32 * 32, c.green() // 32 * 32, c.blue() // 32 * 32)
                    cols[key] = cols.get(key, 0) + 1
            top = sorted(cols.items(), key=lambda kv: -kv[1])[:5]
            return f"map {w}x{h}: black {black}/{total}; colours {top}"
        except Exception as e:  # noqa: BLE001
            return f"pixel report failed: {e}"

    def _on_map_crash(self, *args) -> None:
        log.error("Map renderer terminated %s; reloading", args)
        self.map_ready = False
        QTimer.singleShot(1500, lambda: self.web and self.web.reload())

    def _on_map_ready(self) -> None:
        self.map_ready = True
        self._last_map_sig = None
        self.push_map_options()
        self.push_map()

    def _js(self, code: str) -> None:
        if self.web is not None and self.map_ready:
            self.web.page().runJavaScript(code)

    def push_map_options(self) -> None:
        a = self.s.alerts
        home = None
        if a.home_lat is not None and a.home_lon is not None:
            home = [a.home_lat, a.home_lon, a.local_radius_km if a.local_enabled or self.s.near_me_only else 0]
        o = {"style": self.s.map_style, "colorBy": self.s.color_by, "plates": self.s.show_plates,
             "home": home, "units": self.s.units, "globe": self.s.globe, "key": self.s.map_key.strip()}
        self._js(f"QF.setOptions({json.dumps(o)})")

    def schedule_map(self, delay_ms: int = 800) -> None:
        if not self.isVisible():
            self.map_dirty = True          # pushed when the window is shown again
            return
        if not self.map_timer.isActive():
            self.map_timer.start(delay_ms)

    def push_map(self) -> None:
        if not self.map_ready or not self.isVisible():
            self.map_dirty = True
            return
        self.map_dirty = False
        now = time.time() * 1000
        out = []
        for ev in self.engine.catalog.events.values():
            if not self.proxy.accepts(ev, now):
                continue
            p = ev.pref
            out.append({"k": ev.key, "la": round(p.lat, 4), "lo": round(p.lon, 4), "m": ev.mag,
                        "t": ev.time, "d": p.depth, "p": ev.place, "dl": ev.deleted})
        payload = json.dumps(out, separators=(",", ":"))
        sig = hash(payload)
        if sig != self._last_map_sig:      # nothing visible changed -> don't make the map redo work
            self._last_map_sig = sig
            self._js(f"QF.setEvents({payload})")
        if self.selected_key:
            self._js(f"QF.select({json.dumps(self.selected_key)}, false)")

    # ------------------------------------------------------------- updates
    def on_changes(self, changes: list[Change]) -> None:
        self.model.apply_changes(changes)
        try:
            self._maybe_track(changes)
        except Exception:  # noqa: BLE001
            log.exception("Auto-track failed")
        if self.selected_key and any(c.event.key == self.selected_key for c in changes):
            self._show_details(self.selected_key)
        self.schedule_map()
        self._update_stats()

    def on_reset(self) -> None:
        key = self.selected_key
        self.model.reset_all()
        if key:
            self.select_key(key, False)
        self.schedule_map(50)
        self._update_stats()

    def on_source_status(self, src: str, ok: bool, msg: str) -> None:
        dot = self.usgs_dot if src == "USGS" else self.emsc_dot
        dot.ok, dot.msg = ok, msg
        if src == "EMSC":
            dot.set_state(ok if self.s.emsc_enabled else None,
                          ("live" if ok else msg.replace("EMSC ", "")) if self.s.emsc_enabled else "off")
        else:
            self._tick()

    def _tick(self) -> None:
        self._ticks += 1
        last = self.engine.usgs.last_ok
        if last:
            age = int((now_ms() - last) / 1000)
            ok = self.usgs_dot.ok is not False or age < 120
            self.usgs_dot.set_state(ok, f"{age}s ago" if age < 3600 else "stale")
        elif self.usgs_dot.ok is False:
            self.usgs_dot.set_state(False, "offline – retrying")
        self.clock.setText(time.strftime("%H:%M:%S  ") + time.strftime("%Z"))
        if self._ticks % 60 == 0 and self.isVisible():
            self.model.refresh_all_rows()      # keep "x min ago" fresh
        if self._ticks % 60 == 0 and self.isVisible():
            self.proxy.invalidate()            # age events out of the window
            self.schedule_map()
            if self.selected_key:
                self._show_details(self.selected_key)

    def _update_stats(self) -> None:
        now = now_ms()
        evs = [e for e in self.engine.catalog.events.values() if not e.deleted]
        hour = sum(1 for e in evs if now - e.time < 3_600_000)
        day = [e for e in evs if now - e.time < 86_400_000]
        big = max(day, key=lambda e: e.mag if e.mag is not None else -9, default=None)
        biggest = f"Largest 24 h: M{fmt_mag(big.mag)} {big.place}" if big else ""
        self.stats.setText(f"Showing {self.proxy.rowCount():,}  ·  Past hour: {hour}  ·  "
                           f"Past day: {len(day):,}  ·  {biggest}")

    # ------------------------------------------------------------ filters
    def _filters_changed(self) -> None:
        self.s.list_min_mag = float(self.min_mag.value())
        self.s.list_window = ["hour", "day", "week"][self.window_box.currentIndex()]
        self.s.near_me_only = self.near.isChecked()
        self.s.save()
        self.proxy.invalidate()
        self.push_map_options()
        self.schedule_map(50)
        self._update_stats()

    def _search_changed(self, t: str) -> None:
        self.proxy.set_search(t)
        self.schedule_map(250)
        self._update_stats()

    def reload_settings(self) -> None:
        self.min_mag.blockSignals(True)
        self.min_mag.setValue(self.s.list_min_mag)
        self.min_mag.blockSignals(False)
        self.proxy.invalidate()
        self.model.refresh_all_rows()
        self.push_map_options()
        self.schedule_map(50)
        if self.selected_key:
            self._show_details(self.selected_key)
        else:
            self.details.setHtml(details_html(None, self.s, self.s.theme != "light"))
        self.emsc_dot.set_state(None if not self.s.emsc_enabled else self.emsc_dot.ok,
                                "off" if not self.s.emsc_enabled else "connecting…")
        self._update_mute_text()

    def _update_mute_text(self) -> None:
        self.mute_btn.setText("🔇 Muted" if self.mute_btn.isChecked() else "🔊 Sound")

    # ---------------------------------------------------------- selection
    def _on_row(self, current, _prev) -> None:
        if self._syncing or not current.isValid():
            return
        key = self.proxy.index(current.row(), 0).data(KEY_ROLE)
        if key:
            self.selected_key = key
            self._show_details(key)
            self._js(f"QF.select({json.dumps(key)}, true)")

    def select_key(self, key: str, fly: bool) -> None:
        ev = self.engine.catalog.events.get(key)
        if ev is None:
            return
        self.selected_key = key
        row = self.model.row_of.get(key)
        if row is not None:
            src = self.model.index(row, 0)
            pidx = self.proxy.mapFromSource(src)
            if not pidx.isValid():
                # it's filtered out: relax filters just enough to show it
                if ev.mag is not None and ev.mag < self.s.list_min_mag:
                    self.min_mag.setValue(max(-1.0, float(int(ev.mag * 2)) / 2))
                if time.time() * 1000 - ev.time > WINDOWS.get(self.s.list_window, 0):
                    self.window_box.setCurrentIndex(2)
                self.search.clear()
                pidx = self.proxy.mapFromSource(src)
            if pidx.isValid():
                self._syncing = True
                self.table.selectionModel().setCurrentIndex(
                    pidx, QItemSelectionModel.SelectionFlag.ClearAndSelect |
                    QItemSelectionModel.SelectionFlag.Rows)
                self.table.scrollTo(pidx, QAbstractItemView.ScrollHint.PositionAtCenter)
                self._syncing = False
        self._show_details(key)
        self._js(f"QF.select({json.dumps(key)}, {str(fly).lower()})")

    def _show_details(self, key: str) -> None:
        ev = self.engine.catalog.events.get(key)
        sb = self.details.verticalScrollBar().value()
        self.details.setHtml(details_html(ev, self.s, self.s.theme != "light"))
        self.details.verticalScrollBar().setValue(sb)

    # --------------------------------------------------------- auto-track
    def _track_toggled(self, on: bool) -> None:
        self.s.track_enabled = on
        self.s.save()
        if not on:
            self.track_return.stop()

    def _maybe_track(self, changes: list[Change]) -> None:
        s = self.s
        a = s.alerts
        rules = TrackRules(enabled=s.track_enabled, min_mag=s.track_min_mag, near_only=s.track_near_only,
                           home_lat=a.home_lat, home_lon=a.home_lon, radius_km=a.local_radius_km,
                           on_revision=s.track_on_revision, earthquakes_only=a.earthquakes_only)
        c = pick_track_target(changes, rules, now_ms(), self.tracked)
        if c is None:
            return
        ev = c.event
        self.tracked.add(ev.key)
        if len(self.tracked) > 500:
            self.tracked = set(list(self.tracked)[-200:])
        log.info("Auto-tracking M%s %s", ev.mag, ev.place)
        self.schedule_map(0)
        # select in the list only if it's visible with the current filters (never change the user's filters)
        row = self.model.row_of.get(ev.key)
        if row is not None:
            pidx = self.proxy.mapFromSource(self.model.index(row, 0))
            if pidx.isValid():
                self._syncing = True
                self.table.selectionModel().setCurrentIndex(
                    pidx, QItemSelectionModel.SelectionFlag.ClearAndSelect | QItemSelectionModel.SelectionFlag.Rows)
                self.table.scrollTo(pidx, QAbstractItemView.ScrollHint.EnsureVisible)
                self._syncing = False
        self.selected_key = ev.key
        self._show_details(ev.key)
        js = (f"QF.track({json.dumps(ev.key)}, {ev.lat}, {ev.lon}, {int(s.track_zoom)}, "
              f"{str(s.track_respect_user).lower()})")
        # let the new point reach the map first
        QTimer.singleShot(600, lambda: self._js(js))
        if s.track_return_s > 0:
            self.track_return.start(int(s.track_return_s * 1000) + 2500)
        if s.track_raise_window and not self.isVisible():
            self.bring_to_front()

    # ------------------------------------------------------------- banner
    def show_banner(self, text: str, color: str, key: str | None) -> None:
        self.banner.setText(text)
        self.banner.setStyleSheet(f"background:{color}; color:white;")
        self.banner.setVisible(True)
        self.banner_close.setVisible(True)
        self.banner_key = key

    def hide_banner(self) -> None:
        self.banner.setVisible(False)
        self.banner_close.setVisible(False)
        self.banner_key = None

    def show_update(self, text: str | None, tip: str = "") -> None:
        self.update_act.setVisible(bool(text))
        if text:
            self.update_act.setText(text)
            self.update_act.setToolTip(tip)

    def bring_to_front(self) -> None:
        self.showNormal() if self.isMinimized() else self.show()
        self.raise_()
        self.activateWindow()

    # ----------------------------------------------------- tray efficiency
    def showEvent(self, e) -> None:  # noqa: N802
        super().showEvent(e)
        self.sleep_timer.stop()
        if self.web is not None:
            try:
                from PySide6.QtWebEngineCore import QWebEnginePage
                page = self.web.page()
                if page.lifecycleState() != QWebEnginePage.LifecycleState.Active:
                    log.info("Waking the map")
                    self.map_ready = False          # a discarded page reloads; the bridge reconnects
                    page.setLifecycleState(QWebEnginePage.LifecycleState.Active)
            except Exception:  # noqa: BLE001
                log.exception("Could not wake the map")
        self._js("QF.setActive(true)")
        self.model.refresh_all_rows()
        if self.map_dirty:
            self.schedule_map(50)

    def hideEvent(self, e) -> None:  # noqa: N802
        super().hideEvent(e)
        self._js("QF.setActive(false)")
        self.sleep_timer.start()

    def _sleep_map(self) -> None:
        if self.web is None or self.isVisible():
            return
        try:
            from PySide6.QtWebEngineCore import QWebEnginePage
            page = self.web.page()
            if page.lifecycleState() == QWebEnginePage.LifecycleState.Active:
                page.setLifecycleState(QWebEnginePage.LifecycleState.Frozen)
            page.setLifecycleState(QWebEnginePage.LifecycleState.Discarded)
            self.map_ready = False
            log.info("Map put to sleep while in the tray")
        except Exception:  # noqa: BLE001
            log.exception("Could not put the map to sleep")

    # -------------------------------------------------------------- close
    def closeEvent(self, e: QCloseEvent) -> None:  # noqa: N802
        if self.s.close_to_tray and not self.really_quit:
            e.ignore()
            self.hide()
            return
        e.accept()
