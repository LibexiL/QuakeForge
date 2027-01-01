"""Application entry point and controller (tray, alerts, lifecycle)."""
from __future__ import annotations

import logging
import os
import sys
import traceback
from logging.handlers import RotatingFileHandler
from pathlib import Path

from PySide6.QtCore import QTimer, Qt, QUrl
from PySide6.QtGui import QAction, QDesktopServices
from PySide6.QtNetwork import QLocalServer, QLocalSocket
from PySide6.QtWidgets import QApplication, QMenu, QMessageBox, QSystemTrayIcon

from .. import __version__
from ..core.alerts import Alert, highest_tier
from ..core.model import TIERS
from .audio import AudioManager
from .engine import Engine
from .mainwindow import MainWindow
from .net import now_ms
from .settings import Settings, data_dir
from .settings_dialog import SettingsDialog
from .updater import RELEASES_PAGE, Updater, can_self_install
from .style import apply_theme, make_icon

log = logging.getLogger("quakeforge")
INSTANCE_KEY = "QuakeForge-single-instance-" + (os.environ.get("USERNAME") or os.environ.get("USER") or "u")
TIER_BANNER = {"minor": "#3a6ea5", "light": "#8a7300", "moderate": "#c35a00",
               "strong": "#c0392b", "major": "#7b1fa2"}


def setup_logging() -> Path:
    d = data_dir() / "logs"
    d.mkdir(parents=True, exist_ok=True)
    p = d / "quakeforge.log"
    h = RotatingFileHandler(p, maxBytes=2_000_000, backupCount=3, encoding="utf-8")
    h.setFormatter(logging.Formatter("%(asctime)s %(levelname)s %(name)s: %(message)s"))
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    root.addHandler(h)
    if not getattr(sys, "frozen", False):
        root.addHandler(logging.StreamHandler())

    def hook(t, v, tb):
        logging.getLogger("crash").error("Unhandled exception:\n%s", "".join(traceback.format_exception(t, v, tb)))
    sys.excepthook = hook   # log instead of crashing out of the Qt event loop
    return p


def set_autostart(enabled: bool) -> None:
    try:
        if getattr(sys, "frozen", False):
            cmd = f'"{sys.executable}" --minimized'
        else:
            exe = sys.executable
            if sys.platform == "win32" and exe.lower().endswith("python.exe"):
                exe = exe[:-10] + "pythonw.exe"
            cmd = f'"{exe}" "{Path(sys.argv[0]).resolve()}" --minimized'
        if sys.platform == "win32":
            import winreg
            k = winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Run",
                               0, winreg.KEY_SET_VALUE)
            if enabled:
                winreg.SetValueEx(k, "QuakeForge", 0, winreg.REG_SZ, cmd)
            else:
                try:
                    winreg.DeleteValue(k, "QuakeForge")
                except FileNotFoundError:
                    pass
            winreg.CloseKey(k)
        elif sys.platform.startswith("linux"):
            d = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "autostart"
            f = d / "quakeforge.desktop"
            if enabled:
                d.mkdir(parents=True, exist_ok=True)
                f.write_text("[Desktop Entry]\nType=Application\nName=TremorTracker\n"
                             f"Exec={cmd}\nX-GNOME-Autostart-enabled=true\n", encoding="utf-8")
            elif f.exists():
                f.unlink()
    except Exception:  # noqa: BLE001
        log.exception("Could not update autostart")


def is_autostart() -> bool:
    try:
        if sys.platform == "win32":
            import winreg
            k = winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Run")
            try:
                winreg.QueryValueEx(k, "QuakeForge")
                return True
            except FileNotFoundError:
                return False
            finally:
                winreg.CloseKey(k)
        if sys.platform.startswith("linux"):
            d = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "autostart"
            return (d / "quakeforge.desktop").exists()
    except Exception:  # noqa: BLE001
        pass
    return False


class Controller:
    def __init__(self, app: QApplication, start_minimized: bool) -> None:
        self.app = app
        self.s = Settings.load()
        apply_theme(app, self.s.theme)
        self.icon = make_icon()
        app.setWindowIcon(self.icon)
        self.engine = Engine(self.s)
        self.audio = AudioManager(self.s)
        self.win = MainWindow(self.s, self.engine, self.icon)
        self.win.open_settings.connect(self.show_settings)
        self.win.quit_requested.connect(self.quit)
        self.win.mute_btn.toggled.connect(self._mute_toggled)
        self.engine.alerts.connect(self.on_alerts)
        self.last_alert_key: str | None = None

        self.tray = None
        if QSystemTrayIcon.isSystemTrayAvailable():
            self.tray = QSystemTrayIcon(self.icon)
            self.tray.setToolTip("TremorTracker – monitoring earthquakes")
            m = QMenu()
            m.addAction("Open TremorTracker", self.win.bring_to_front)
            m.addSeparator()
            self.pause_act = QAction("Pause alerts for 1 hour", m)
            self.pause_act.setCheckable(True)
            self.pause_act.toggled.connect(self._pause_toggled)
            m.addAction(self.pause_act)
            m.addAction("Refresh now", self.engine.refresh_now)
            m.addAction("Settings…", self.show_settings)
            m.addSeparator()
            m.addAction("Quit", self.quit)
            self.tray_menu = m
            self.tray.setContextMenu(m)
            self.tray.activated.connect(self._tray_activated)
            self.tray.messageClicked.connect(self._message_clicked)
            self.tray.show()
        else:
            self.win.really_quit = True    # no tray: closing must quit

        self.s.start_with_os = is_autostart()   # the installer may have set it
        self.engine.load_cache()
        self.engine.start()
        if not (start_minimized or self.s.start_minimized) or self.tray is None:
            self.win.show()
        app.aboutToQuit.connect(self._shutdown)
        # ---- auto-updater
        self.update_info = None
        self.update_user_requested = False
        self.updater = Updater()
        self.updater.available.connect(self._update_available)
        self.updater.ready_to_install.connect(self._update_ready)
        self.updater.progress.connect(lambda p: self.win.show_update(f"⬇ Downloading update {p}%"))
        self.updater.failed.connect(self._update_failed)
        self.updater.up_to_date.connect(self._up_to_date)
        self.win.update_act.triggered.connect(self._update_clicked)
        self.updater.start(self.s.check_updates)
        self.pause_timer = QTimer()
        self.pause_timer.setSingleShot(True)
        self.pause_timer.timeout.connect(lambda: self.pause_act.setChecked(False))

    # ----------------------------------------------------------- tray
    def _tray_activated(self, reason) -> None:
        if reason in (QSystemTrayIcon.ActivationReason.Trigger, QSystemTrayIcon.ActivationReason.DoubleClick):
            if self.win.isVisible() and not self.win.isMinimized():
                self.win.hide()
            else:
                self.win.bring_to_front()

    def _message_clicked(self) -> None:
        self.win.bring_to_front()
        if self.last_alert_key:
            self.win.select_key(self.last_alert_key, True)

    def _pause_toggled(self, on: bool) -> None:
        if on:
            self.engine.paused_until = now_ms() + 3_600_000
            self.pause_timer.start(3_600_000)
            self.audio.stop()
        else:
            self.engine.paused_until = 0
            self.pause_timer.stop()

    def _mute_toggled(self, on: bool) -> None:
        self.audio.muted_until = now_ms() + 10 ** 12 if on else 0
        if on:
            self.audio.stop()
        self.win._update_mute_text()

    # --------------------------------------------------------- alerts
    def on_alerts(self, alerts: list[Alert]) -> None:
        try:
            self._handle_alerts(alerts)
        except Exception:  # noqa: BLE001
            log.exception("Alert handling failed")

    def _handle_alerts(self, alerts: list[Alert]) -> None:
        alerts = sorted(alerts, key=lambda a: (a.mag if a.mag is not None else -9), reverse=True)
        top = alerts[0]
        self.last_alert_key = top.key
        log.info("ALERT %s", " | ".join(a.title for a in alerts))
        if len(alerts) > 3:
            title = f"{len(alerts)} earthquakes match your alerts"
            body = "\n".join(a.title for a in alerts[:4]) + ("\n…" if len(alerts) > 4 else "")
            speak = f"{len(alerts)} earthquakes. Largest: {top.speak}"
        else:
            title, body, speak = top.title, top.body, top.speak
            for a in alerts[1:]:
                body += "\n" + a.title
        if self.tray is not None:
            icon = (QSystemTrayIcon.MessageIcon.Warning if TIERS.index(top.tier) >= 2
                    else QSystemTrayIcon.MessageIcon.Information)
            self.tray.showMessage(title, body, icon, 15_000)
        if TIERS.index(top.tier) >= 2 or not self.win.isVisible():
            self.win.show_banner(f"⚠ {title} — {top.body}", TIER_BANNER[top.tier], top.key)
        if TIERS.index(top.tier) >= 3:
            QApplication.alert(self.win, 0)
        quiet = all(a.quiet for a in alerts)
        muted = now_ms() < self.audio.muted_until
        if quiet or muted:
            return
        tier = highest_tier(alerts)
        played = False
        if self.s.sounds_enabled and TIERS.index(tier) >= TIERS.index(self.s.sound_min_tier):
            played = self.audio.play_tier(tier)
        if self.s.tts_enabled and TIERS.index(tier) >= TIERS.index(self.s.tts_min_tier):
            self.audio.speak(speak, after_sound=played)

    def test_alert(self, tier: str) -> None:
        mag = {"minor": 3.2, "light": 4.4, "moderate": 5.4, "strong": 6.3, "major": 7.4}[tier]
        a = Alert(key="", title=f"TEST – M{mag} earthquake — 12 km N of Testville",
                  body="This is a test alert from TremorTracker", tier=tier, mag=mag, reason="test",
                  speak=f"This is a test. Magnitude {mag} earthquake, 12 kilometers north of Testville.")
        if self.tray is not None:
            self.tray.showMessage(a.title, a.body, QSystemTrayIcon.MessageIcon.Information, 8000)
        played = self.audio.play_tier(tier, force=True)
        if self.s.tts_enabled:
            self.audio.speak(a.speak, after_sound=played)

    # ------------------------------------------------------- updates
    def _update_available(self, info) -> None:
        self.update_info = info
        if can_self_install():
            self.win.show_update(f"⬆ Update to {info.version}", "Download and install the new version")
            if self.s.auto_install_updates:
                log.info("Auto-installing update %s", info.version)
                self.updater.download(info)
            elif self.tray is not None:
                self.tray.showMessage("TremorTracker update available",
                                      f"Version {info.version} is ready. Click ⬆ Update in the toolbar to install.",
                                      QSystemTrayIcon.MessageIcon.Information, 10_000)
        else:
            self.win.show_update(f"⬆ {info.version} available", "Open the download page")
            if self.tray is not None:
                self.tray.showMessage("TremorTracker update available",
                                      f"Version {info.version} is available on GitHub.",
                                      QSystemTrayIcon.MessageIcon.Information, 10_000)

    def _update_clicked(self) -> None:
        info = self.update_info
        if info is None:
            return
        if not can_self_install():
            QDesktopServices.openUrl(QUrl(info.page_url or RELEASES_PAGE))
            return
        notes = info.notes.strip()
        if len(notes) > 900:
            notes = notes[:900] + "…"
        r = QMessageBox.question(self.win, "Update TremorTracker",
                                 f"Install TremorTracker {info.version} now?\n\nThe app closes for a few seconds "
                                 f"and reopens automatically.\n\n{notes}")
        if r == QMessageBox.StandardButton.Yes:
            self.update_user_requested = True
            self.updater.download(info)

    def _update_ready(self, info) -> None:
        if not (self.s.auto_install_updates or self.update_user_requested):
            return
        if self.tray is not None:
            self.tray.showMessage("Updating TremorTracker", f"Installing {info.version}. TremorTracker will restart.",
                                  QSystemTrayIcon.MessageIcon.Information, 5000)
        self.win.show_update(f"Installing {info.version}…")
        if self.updater.launch_installer(info):
            QTimer.singleShot(1500, self.quit)

    def _update_failed(self, msg: str) -> None:
        if self.update_info is not None:
            self.win.show_update(f"⬆ Update to {self.update_info.version}", msg)
        if self.update_user_requested or self.updater._manual:
            QMessageBox.warning(self.win, "TremorTracker update", msg)
        self.update_user_requested = False

    def _up_to_date(self) -> None:
        if self.updater._manual:
            from .. import __version__
            QMessageBox.information(self.win, "TremorTracker", f"You're on the latest version ({__version__}).")

    def check_updates_now(self) -> None:
        self.updater.check(True)

    # ------------------------------------------------------- settings
    def show_settings(self) -> None:
        self.win.bring_to_front()
        old_theme = self.s.theme
        self.s.start_with_os = is_autostart()
        old_auto = self.s.start_with_os
        dlg = SettingsDialog(self.s, self.audio, self.test_alert, self.win, self.check_updates_now)
        if dlg.exec():
            if self.s.theme != old_theme:
                apply_theme(self.app, self.s.theme)
            self.audio.apply_settings()
            self.engine.apply_settings()
            if getattr(dlg, "want_clear_cache", False):
                self.engine.clear_cache()
            if self.s.start_with_os != old_auto:
                set_autostart(self.s.start_with_os)
            if self.tray is not None:
                self.win.really_quit = False
            self.win.reload_settings()
            self.updater.start(self.s.check_updates)
        else:
            self.audio.apply_settings()

    # ------------------------------------------------------- shutdown
    def quit(self) -> None:
        self.win.really_quit = True
        self.app.quit()

    def _shutdown(self) -> None:
        try:
            self.engine.stop()
            self.s.save()
        except Exception:  # noqa: BLE001
            log.exception("Shutdown error")


def main() -> int:
    log_path = setup_logging()
    log.info("TremorTracker %s starting (log: %s)", __version__, log_path)
    if sys.platform == "win32":
        try:
            import ctypes
            ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("LibexiL.QuakeForge")
        except Exception:  # noqa: BLE001
            pass
    # The globe needs WebGL. Chromium refuses it on blocklisted drivers and no longer
    # falls back to software rendering on its own; allow both so the map always draws.
    flags = os.environ.get("QTWEBENGINE_CHROMIUM_FLAGS", "")
    for f in ("--ignore-gpu-blocklist", "--enable-unsafe-swiftshader", "--renderer-process-limit=1"):
        if f not in flags:
            flags += " " + f
    os.environ["QTWEBENGINE_CHROMIUM_FLAGS"] = flags.strip()
    log.info("Chromium flags: %s", os.environ["QTWEBENGINE_CHROMIUM_FLAGS"])
    QApplication.setAttribute(Qt.ApplicationAttribute.AA_ShareOpenGLContexts)
    app = QApplication(sys.argv)
    app.setApplicationName("QuakeForge")
    app.setOrganizationName("LibexiL")
    app.setApplicationVersion(__version__)
    app.setQuitOnLastWindowClosed(False)

    # single instance: a second launch just brings the first one forward
    sock = QLocalSocket()
    sock.connectToServer(INSTANCE_KEY)
    if sock.waitForConnected(400):
        sock.write(b"show")
        sock.waitForBytesWritten(400)
        sock.disconnectFromServer()
        return 0
    QLocalServer.removeServer(INSTANCE_KEY)
    server = QLocalServer()
    server.listen(INSTANCE_KEY)

    try:
        ctl = Controller(app, "--minimized" in sys.argv)
    except Exception:  # noqa: BLE001
        log.exception("Startup failed")
        QMessageBox.critical(None, "TremorTracker", "TremorTracker failed to start. See the log:\n" + str(log_path))
        return 1

    def on_conn():
        c = server.nextPendingConnection()
        if c:
            c.readyRead.connect(lambda: ctl.win.bring_to_front())
    server.newConnection.connect(on_conn)

    if "--selftest" in sys.argv:
        ms = int(os.environ.get("QF_SELFTEST_MS", "4000"))
        QTimer.singleShot(max(1000, ms - 1500), lambda: log.info("SELFTEST %s", ctl.win.map_pixel_report()))
        QTimer.singleShot(ms, app.quit)
    return app.exec()
