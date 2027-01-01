"""Settings dialog."""
from __future__ import annotations

import logging

from PySide6.QtCore import Qt, QTime
from PySide6.QtWidgets import (QCheckBox, QComboBox, QDialog, QDialogButtonBox, QDoubleSpinBox,
                               QFileDialog, QFormLayout, QGroupBox, QHBoxLayout, QLabel,
                               QLineEdit, QMessageBox, QPushButton, QSlider, QSpinBox, QTabWidget,
                               QTimeEdit, QVBoxLayout, QWidget)

from ..core.model import TIER_LABELS, TIERS
from .settings import Settings

log = logging.getLogger(__name__)
PAGER = [("Off", "off"), ("Green or higher", "green"), ("Yellow or higher", "yellow"),
         ("Orange or higher", "orange"), ("Red only", "red")]
MAP_STYLES = [("Dark", "dark"), ("Light", "light"), ("Streets", "streets"),
              ("Satellite", "satellite"), ("Terrain", "terrain")]
INTERVALS = [(5, "5 seconds (fastest, recommended)"), (10, "10 seconds"), (15, "15 seconds"),
             (30, "30 seconds"), (60, "1 minute"), (120, "2 minutes")]


def _combo(items, current):
    c = QComboBox()
    for label, val in items:
        c.addItem(label, val)
    i = c.findData(current)
    c.setCurrentIndex(max(0, i))
    return c


def _mag_spin(v: float) -> QDoubleSpinBox:
    s = QDoubleSpinBox()
    s.setRange(-1.0, 9.5)
    s.setDecimals(1)
    s.setSingleStep(0.5)
    s.setValue(float(v))
    s.setPrefix("M ")
    return s


class SettingsDialog(QDialog):
    def __init__(self, settings: Settings, audio, test_alert_cb, parent=None, check_updates_cb=None) -> None:
        super().__init__(parent)
        self.setWindowTitle("TremorTracker settings")
        self.setMinimumWidth(620)
        self.s = settings
        self.audio = audio
        self.test_alert_cb = test_alert_cb
        self.check_updates_cb = check_updates_cb
        tabs = QTabWidget()
        tabs.addTab(self._alerts_tab(), "Alerts")
        tabs.addTab(self._track_tab(), "Auto-track")
        tabs.addTab(self._sound_tab(), "Sound && voice")
        tabs.addTab(self._location_tab(), "Location")
        tabs.addTab(self._display_tab(), "Display")
        tabs.addTab(self._data_tab(), "Data && app")
        bb = QDialogButtonBox(QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel)
        bb.accepted.connect(self.accept)
        bb.rejected.connect(self.reject)
        lay = QVBoxLayout(self)
        lay.addWidget(tabs)
        lay.addWidget(bb)

    # ------------------------------------------------------------- tabs
    def _alerts_tab(self) -> QWidget:
        a = self.s.alerts
        w = QWidget()
        v = QVBoxLayout(w)
        self.al_enabled = QCheckBox("Enable earthquake notifications")
        self.al_enabled.setChecked(a.enabled)
        v.addWidget(self.al_enabled)

        g = QGroupBox("Worldwide")
        f = QFormLayout(g)
        self.al_global = _mag_spin(a.global_min)
        f.addRow("Notify for any earthquake of at least", self.al_global)
        v.addWidget(g)

        g = QGroupBox("Near home")
        f = QFormLayout(g)
        self.al_local = QCheckBox("Also notify for smaller quakes near home")
        self.al_local.setChecked(a.local_enabled)
        f.addRow(self.al_local)
        self.al_local_min = _mag_spin(a.local_min)
        f.addRow("Minimum magnitude near home", self.al_local_min)
        self.al_radius = QSpinBox()
        self.al_radius.setRange(10, 5000)
        self.al_radius.setSingleStep(25)
        self.al_radius.setSuffix(" km")
        self.al_radius.setValue(int(a.local_radius_km))
        f.addRow("Radius", self.al_radius)
        f.addRow(QLabel("<i>Set your home on the Location tab.</i>"))
        v.addWidget(g)

        g = QGroupBox("Special conditions (always notify)")
        f = QFormLayout(g)
        self.al_tsunami = QCheckBox("Tsunami flag issued (any magnitude)")
        self.al_tsunami.setChecked(a.tsunami_always)
        f.addRow(self.al_tsunami)
        self.al_pager = _combo(PAGER, a.pager_min)
        f.addRow("USGS PAGER impact alert", self.al_pager)
        v.addWidget(g)

        g = QGroupBox("Revisions and timing")
        f = QFormLayout(g)
        self.al_rev = QCheckBox("Notify again when an alerted quake's magnitude is revised")
        self.al_rev.setChecked(a.notify_revisions)
        f.addRow(self.al_rev)
        self.al_rev_delta = QDoubleSpinBox()
        self.al_rev_delta.setRange(0.1, 2.0)
        self.al_rev_delta.setSingleStep(0.1)
        self.al_rev_delta.setDecimals(1)
        self.al_rev_delta.setValue(a.revision_delta)
        self.al_rev_delta.setPrefix("± ")
        f.addRow("Revision must change magnitude by at least", self.al_rev_delta)
        self.al_age = QSpinBox()
        self.al_age.setRange(5, 1440)
        self.al_age.setSuffix(" min")
        self.al_age.setValue(a.max_age_min)
        f.addRow("Ignore quakes older than", self.al_age)
        self.al_eq_only = QCheckBox("Earthquakes only (hide quarry blasts, explosions, etc.)")
        self.al_eq_only.setChecked(a.earthquakes_only)
        f.addRow(self.al_eq_only)
        v.addWidget(g)

        g = QGroupBox("Quiet hours (notifications still appear, but silently)")
        f = QFormLayout(g)
        self.q_on = QCheckBox("Enable quiet hours")
        self.q_on.setChecked(a.quiet_enabled)
        f.addRow(self.q_on)
        row = QHBoxLayout()
        self.q_start = QTimeEdit(QTime.fromString(a.quiet_start, "HH:mm"))
        self.q_end = QTimeEdit(QTime.fromString(a.quiet_end, "HH:mm"))
        for t in (self.q_start, self.q_end):
            t.setDisplayFormat("HH:mm")
        row.addWidget(self.q_start)
        row.addWidget(QLabel("to"))
        row.addWidget(self.q_end)
        row.addStretch()
        f.addRow("From", row)
        self.q_override = _mag_spin(a.quiet_override_mag)
        f.addRow("Still play sound for quakes of at least", self.q_override)
        v.addWidget(g)

        test = QPushButton("Send a test alert")
        test.clicked.connect(lambda: self.test_alert_cb(self._tier_test_value()))
        self.test_tier = QComboBox()
        for t in TIERS:
            self.test_tier.addItem(TIER_LABELS[t], t)
        self.test_tier.setCurrentIndex(2)
        h = QHBoxLayout()
        h.addWidget(self.test_tier)
        h.addWidget(test)
        h.addStretch()
        v.addLayout(h)
        v.addStretch()
        return w

    def _tier_test_value(self) -> str:
        return self.test_tier.currentData()

    def _track_tab(self) -> QWidget:
        s = self.s
        w = QWidget()
        f = QFormLayout(w)
        f.addRow(QLabel("When a new quake comes in, the map flies to it, highlights it and shows its details."))
        self.tr_on = QCheckBox("Auto-track new earthquakes")
        self.tr_on.setChecked(s.track_enabled)
        f.addRow(self.tr_on)
        self.tr_min = _mag_spin(s.track_min_mag)
        f.addRow("Minimum magnitude", self.tr_min)
        self.tr_where = _combo([("Anywhere in the world", False), ("Only near home (alert radius)", True)], s.track_near_only)
        f.addRow("Track quakes", self.tr_where)
        self.tr_rev = QCheckBox("Re-track when a quake's magnitude is revised by 0.3 or more")
        self.tr_rev.setChecked(s.track_on_revision)
        f.addRow(self.tr_rev)
        self.tr_zoom = _combo([("Region (wide)", 3), ("Area", 4), ("Close (recommended)", 5), ("Very close", 6), ("Street level", 8)],
                              s.track_zoom)
        f.addRow("Zoom in to", self.tr_zoom)
        self.tr_return = _combo([("Stay on the quake", 0), ("After 30 seconds", 30), ("After 1 minute", 60),
                                 ("After 2 minutes", 120), ("After 5 minutes", 300)], s.track_return_s)
        f.addRow("Zoom back out", self.tr_return)
        self.tr_respect = QCheckBox("Don't move the map while I'm using it (20 s after I pan or zoom)")
        self.tr_respect.setChecked(s.track_respect_user)
        f.addRow(self.tr_respect)
        self.tr_raise = QCheckBox("Open the TremorTracker window when a quake is tracked")
        self.tr_raise.setChecked(s.track_raise_window)
        f.addRow(self.tr_raise)
        return w

    def _sound_tab(self) -> QWidget:
        s = self.s
        w = QWidget()
        v = QVBoxLayout(w)
        g = QGroupBox("Alert sounds")
        f = QFormLayout(g)
        self.snd_on = QCheckBox("Play a sound with alerts")
        self.snd_on.setChecked(s.sounds_enabled)
        f.addRow(self.snd_on)
        self.vol = QSlider(Qt.Orientation.Horizontal)
        self.vol.setRange(0, 100)
        self.vol.setValue(s.volume)
        f.addRow("Volume", self.vol)
        self.snd_min = _combo([(TIER_LABELS[t], t) for t in TIERS], s.sound_min_tier)
        f.addRow("Only play sound for", self.snd_min)
        self.tier_rows = {}
        for t in TIERS:
            row = QHBoxLayout()
            cb = QComboBox()
            cb.addItem("Built-in tone", "builtin")
            cb.addItem("None", "none")
            cur = s.tier_sounds.get(t, "builtin")
            if cur not in ("builtin", "none"):
                cb.addItem(cur, cur)
            cb.setCurrentIndex(max(0, cb.findData(cur)))
            cb.setMinimumWidth(240)
            browse = QPushButton("Custom…")
            browse.clicked.connect(lambda _=False, cb=cb: self._browse_sound(cb))
            play = QPushButton("▶")
            play.setFixedWidth(34)
            play.clicked.connect(lambda _=False, t=t, cb=cb: self._preview(t, cb))
            row.addWidget(cb, 1)
            row.addWidget(browse)
            row.addWidget(play)
            self.tier_rows[t] = cb
            f.addRow(TIER_LABELS[t], row)
        self.repeat = QSpinBox()
        self.repeat.setRange(1, 10)
        self.repeat.setValue(s.repeat_major)
        self.repeat.setSuffix(" ×")
        f.addRow("Repeat the Major (M7+) sound", self.repeat)
        v.addWidget(g)

        g = QGroupBox("Spoken announcements")
        f = QFormLayout(g)
        self.tts_on = QCheckBox("Read alerts out loud (e.g. “Magnitude 5.4 earthquake, 12 kilometers north of …”)")
        self.tts_on.setChecked(s.tts_enabled)
        f.addRow(self.tts_on)
        self.tts_min = _combo([(TIER_LABELS[t], t) for t in TIERS], s.tts_min_tier)
        f.addRow("Only speak for", self.tts_min)
        self.voice = QComboBox()
        self.voice.addItem("System default", "")
        for name in self.audio.voices():
            self.voice.addItem(name, name)
        self.voice.setCurrentIndex(max(0, self.voice.findData(s.tts_voice)))
        f.addRow("Voice", self.voice)
        self.rate = QSlider(Qt.Orientation.Horizontal)
        self.rate.setRange(-10, 10)
        self.rate.setValue(int(s.tts_rate * 10))
        f.addRow("Speaking rate", self.rate)
        say = QPushButton("Test voice")
        say.clicked.connect(self._test_voice)
        f.addRow(say)
        if self.audio.tts is None:
            f.addRow(QLabel("<i>No text-to-speech engine was found on this system.</i>"))
        v.addWidget(g)
        v.addStretch()
        return w

    def _browse_sound(self, cb: QComboBox) -> None:
        path, _ = QFileDialog.getOpenFileName(self, "Choose a sound", "",
                                              "Audio (*.wav *.mp3 *.ogg *.flac *.m4a);;All files (*)")
        if path:
            if cb.findData(path) < 0:
                cb.addItem(path, path)
            cb.setCurrentIndex(cb.findData(path))

    def _preview(self, tier: str, cb: QComboBox) -> None:
        old = dict(self.s.tier_sounds)
        old_vol = self.s.volume
        self.s.tier_sounds[tier] = cb.currentData()
        self.s.volume = self.vol.value()
        self.audio.apply_settings()
        self.audio.play_tier(tier, force=True)
        self.s.tier_sounds = old
        self.s.volume = old_vol

    def _test_voice(self) -> None:
        if self.audio.tts is None:
            return
        old = (self.s.tts_rate, self.s.tts_voice)
        self.s.tts_rate, self.s.tts_voice = self.rate.value() / 10.0, self.voice.currentData()
        self.audio.apply_settings()
        self.audio.speak("Magnitude 5.4 earthquake, 12 kilometers north of Ridgecrest, California.", False)
        self.s.tts_rate, self.s.tts_voice = old

    def _location_tab(self) -> QWidget:
        a = self.s.alerts
        w = QWidget()
        f = QFormLayout(w)
        f.addRow(QLabel("Your home location is used for distances, “Near home” filtering and local alerts. "
                        "It never leaves your computer."))
        self.home_name = QLineEdit(self.s.home_name)
        self.home_name.setPlaceholderText("e.g. Home")
        f.addRow("Name", self.home_name)
        self.lat = QLineEdit("" if a.home_lat is None else f"{a.home_lat:.5f}")
        self.lon = QLineEdit("" if a.home_lon is None else f"{a.home_lon:.5f}")
        self.lat.setPlaceholderText("Latitude, e.g. 40.7128")
        self.lon.setPlaceholderText("Longitude, e.g. -74.0060 (west is negative)")
        f.addRow("Latitude", self.lat)
        f.addRow("Longitude", self.lon)
        row = QHBoxLayout()
        locate = QPushButton("Use my current location")
        locate.clicked.connect(self._locate)
        clear = QPushButton("Clear")
        clear.clicked.connect(lambda: (self.lat.clear(), self.lon.clear()))
        row.addWidget(locate)
        row.addWidget(clear)
        row.addStretch()
        f.addRow(row)
        self.loc_status = QLabel("Tip: right-click a spot in Google Maps to copy its coordinates.")
        self.loc_status.setWordWrap(True)
        f.addRow(self.loc_status)
        return w

    def _locate(self) -> None:
        try:
            from PySide6.QtPositioning import QGeoPositionInfoSource
        except Exception:  # noqa: BLE001
            self.loc_status.setText("Location services are not available. Enter coordinates manually.")
            return
        src = QGeoPositionInfoSource.createDefaultSource(self)
        if src is None:
            self.loc_status.setText("No location provider found. On Windows, turn on Settings → Privacy & "
                                    "security → Location, or enter coordinates manually.")
            return
        self._geo = src
        self.loc_status.setText("Finding your location…")

        def got(pos):
            c = pos.coordinate()
            self.lat.setText(f"{c.latitude():.5f}")
            self.lon.setText(f"{c.longitude():.5f}")
            self.loc_status.setText("Location found.")

        def err(*_):
            self.loc_status.setText("Couldn't get your location. Check that location services are on, "
                                    "or enter coordinates manually.")
        src.positionUpdated.connect(got)
        try:
            src.errorOccurred.connect(err)
        except Exception:  # noqa: BLE001
            pass
        src.requestUpdate(20_000)

    def _display_tab(self) -> QWidget:
        s = self.s
        w = QWidget()
        f = QFormLayout(w)
        self.theme = _combo([("Dark", "dark"), ("Light", "light")], s.theme)
        f.addRow("Theme", self.theme)
        self.units = _combo([("Kilometers", "km"), ("Miles", "mi")], s.units)
        f.addRow("Distance units", self.units)
        self.utc = QCheckBox("Show times in UTC instead of local time")
        self.utc.setChecked(s.time_utc)
        f.addRow(self.utc)
        self.h24 = QCheckBox("24-hour clock")
        self.h24.setChecked(s.clock_24h)
        f.addRow(self.h24)
        self.map_style = _combo(MAP_STYLES, s.map_style)
        f.addRow("Map style", self.map_style)
        self.color_by = _combo([("Age (hour / day / week)", "age"), ("Magnitude", "magnitude")], s.color_by)
        f.addRow("Colour map dots by", self.color_by)
        self.globe = QCheckBox("3D globe (turn off for a flat map)")
        self.globe.setChecked(s.globe)
        f.addRow(self.globe)
        self.map_key = QLineEdit(s.map_key)
        self.map_key.setPlaceholderText("Optional – leave empty to use the free Esri map")
        f.addRow("MapTiler API key", self.map_key)
        key_help = QLabel("<small>A free key from <a href='https://cloud.maptiler.com/account/keys/'>cloud.maptiler.com</a> "
                          "unlocks MapTiler's vector map styles. Without one, Esri maps are used (no key needed).</small>")
        key_help.setOpenExternalLinks(True)
        key_help.setWordWrap(True)
        f.addRow(key_help)
        self.plates = QCheckBox("Show tectonic plate boundaries")
        self.plates.setChecked(s.show_plates)
        f.addRow(self.plates)
        self.show_del = QCheckBox("Show events that were deleted by the source")
        self.show_del.setChecked(s.show_deleted)
        f.addRow(self.show_del)
        return w

    def _data_tab(self) -> QWidget:
        s = self.s
        w = QWidget()
        v = QVBoxLayout(w)
        g = QGroupBox("Data sources")
        f = QFormLayout(g)
        self.interval = QComboBox()
        for sec, label in INTERVALS:
            self.interval.addItem(label, sec)
        self.interval.setCurrentIndex(max(0, self.interval.findData(s.usgs_interval_s)))
        f.addRow("Check USGS every", self.interval)
        self.emsc = QCheckBox("EMSC real-time push feed (instant worldwide detections, merged with USGS)")
        self.emsc.setChecked(s.emsc_enabled)
        f.addRow(self.emsc)
        self.retention = QSpinBox()
        self.retention.setRange(1, 30)
        self.retention.setSuffix(" days")
        self.retention.setValue(s.retention_days)
        f.addRow("Keep history for", self.retention)
        self.clear_cache = QCheckBox("Clear cached events when I press OK")
        f.addRow(self.clear_cache)
        v.addWidget(g)
        g = QGroupBox("App")
        f = QFormLayout(g)
        self.tray = QCheckBox("Keep running in the system tray when the window is closed")
        self.tray.setChecked(s.close_to_tray)
        f.addRow(self.tray)
        self.autostart = QCheckBox("Start TremorTracker when I sign in")
        self.autostart.setChecked(s.start_with_os)
        f.addRow(self.autostart)
        self.start_min = QCheckBox("Start minimized to the tray")
        self.start_min.setChecked(s.start_minimized)
        f.addRow(self.start_min)
        self.upd_check = QCheckBox("Check for updates automatically")
        self.upd_check.setChecked(s.check_updates)
        f.addRow(self.upd_check)
        self.upd_auto = QCheckBox("Install updates automatically (the app restarts for a few seconds)")
        self.upd_auto.setChecked(s.auto_install_updates)
        f.addRow(self.upd_auto)
        from .. import __version__
        row = QHBoxLayout()
        btn = QPushButton("Check for updates now")
        btn.clicked.connect(lambda: self.check_updates_cb and self.check_updates_cb())
        row.addWidget(btn)
        row.addWidget(QLabel(f"Installed version {__version__}"))
        row.addStretch()
        f.addRow(row)
        v.addWidget(g)
        g = QGroupBox("Your settings")
        f = QFormLayout(g)
        f.addRow(QLabel("Settings are kept across updates automatically. Export them to move to another PC "
                        "or to keep a copy before reinstalling."))
        row = QHBoxLayout()
        exp = QPushButton("Export settings…")
        exp.clicked.connect(self._export)
        imp = QPushButton("Import settings…")
        imp.clicked.connect(self._import)
        row.addWidget(exp)
        row.addWidget(imp)
        row.addStretch()
        f.addRow(row)
        v.addWidget(g)
        v.addWidget(QLabel("Data: U.S. Geological Survey (earthquake.usgs.gov) and EMSC Seismic Portal "
                           "(seismicportal.eu). TremorTracker is not an official warning system."))
        v.addStretch()
        return w

    def _export(self) -> None:
        path, _ = QFileDialog.getSaveFileName(self, "Export settings", "QuakeForge-settings.json", "JSON (*.json)")
        if not path:
            return
        try:
            self.s.export_to(path)
            QMessageBox.information(self, "Export settings", "Settings exported.")
        except Exception as e:  # noqa: BLE001
            QMessageBox.warning(self, "Export settings", f"Couldn't export: {e}")

    def _import(self) -> None:
        path, _ = QFileDialog.getOpenFileName(self, "Import settings", "", "JSON (*.json);;All files (*)")
        if not path:
            return
        try:
            self.s.import_from(path)
        except Exception as e:  # noqa: BLE001
            QMessageBox.warning(self, "Import settings", f"Couldn't import: {e}")
            return
        QMessageBox.information(self, "Import settings", "Settings imported and applied.")
        self.done(2)   # tells the app to apply the imported settings (without reading this dialog's fields)

    # ------------------------------------------------------------- apply
    def accept(self) -> None:  # noqa: D401
        lat_t, lon_t = self.lat.text().strip(), self.lon.text().strip()
        lat = lon = None
        if lat_t or lon_t:
            try:
                lat, lon = float(lat_t), float(lon_t)
                if not (-90 <= lat <= 90 and -180 <= lon <= 180):
                    raise ValueError
            except ValueError:
                QMessageBox.warning(self, "Location", "Latitude must be −90…90 and longitude −180…180.")
                return
        s, a = self.s, self.s.alerts
        a.enabled = self.al_enabled.isChecked()
        a.global_min = self.al_global.value()
        a.local_enabled = self.al_local.isChecked()
        a.local_min = self.al_local_min.value()
        a.local_radius_km = float(self.al_radius.value())
        a.tsunami_always = self.al_tsunami.isChecked()
        a.pager_min = self.al_pager.currentData()
        a.notify_revisions = self.al_rev.isChecked()
        a.revision_delta = round(self.al_rev_delta.value(), 1)
        a.max_age_min = self.al_age.value()
        a.earthquakes_only = self.al_eq_only.isChecked()
        a.quiet_enabled = self.q_on.isChecked()
        a.quiet_start = self.q_start.time().toString("HH:mm")
        a.quiet_end = self.q_end.time().toString("HH:mm")
        a.quiet_override_mag = self.q_override.value()
        a.home_lat, a.home_lon = lat, lon
        s.home_name = self.home_name.text().strip()
        s.sounds_enabled = self.snd_on.isChecked()
        s.volume = self.vol.value()
        s.sound_min_tier = self.snd_min.currentData()
        s.tier_sounds = {t: cb.currentData() for t, cb in self.tier_rows.items()}
        s.repeat_major = self.repeat.value()
        s.tts_enabled = self.tts_on.isChecked()
        s.tts_min_tier = self.tts_min.currentData()
        s.tts_voice = self.voice.currentData()
        s.tts_rate = self.rate.value() / 10.0
        s.track_enabled = self.tr_on.isChecked()
        s.track_min_mag = self.tr_min.value()
        s.track_near_only = bool(self.tr_where.currentData())
        s.track_on_revision = self.tr_rev.isChecked()
        s.track_zoom = int(self.tr_zoom.currentData())
        s.track_return_s = int(self.tr_return.currentData())
        s.track_respect_user = self.tr_respect.isChecked()
        s.track_raise_window = self.tr_raise.isChecked()
        s.theme = self.theme.currentData()
        s.units = self.units.currentData()
        s.time_utc = self.utc.isChecked()
        s.clock_24h = self.h24.isChecked()
        s.map_style = self.map_style.currentData()
        s.color_by = self.color_by.currentData()
        s.show_plates = self.plates.isChecked()
        s.globe = self.globe.isChecked()
        s.map_key = self.map_key.text().strip()
        s.show_deleted = self.show_del.isChecked()
        s.usgs_interval_s = int(self.interval.currentData())
        s.emsc_enabled = self.emsc.isChecked()
        s.retention_days = self.retention.value()
        s.close_to_tray = self.tray.isChecked()
        s.start_with_os = self.autostart.isChecked()
        s.start_minimized = self.start_min.isChecked()
        s.check_updates = self.upd_check.isChecked()
        s.auto_install_updates = self.upd_auto.isChecked()
        self.want_clear_cache = self.clear_cache.isChecked()
        s.save()
        super().accept()
