"""Auto-updater: checks GitHub releases, downloads the Windows installer
(verifying size + SHA-256), installs it silently and restarts the app."""
from __future__ import annotations

import hashlib
import json
import logging
import os
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

from PySide6.QtCore import QObject, QTimer, QUrl, Signal
from PySide6.QtNetwork import QNetworkAccessManager, QNetworkReply, QNetworkRequest

from .. import __version__
from .net import UA, set_header
from .settings import data_dir

log = logging.getLogger(__name__)
API = "https://api.github.com/repos/LibexiL/QuakeForge/releases/latest"
RELEASES_PAGE = "https://github.com/LibexiL/QuakeForge/releases/latest"


def parse_version(v: str) -> tuple:
    out = []
    for part in v.strip().lstrip("vV").replace("-", ".").replace("+", ".").split("."):
        try:
            out.append(int(part))
        except ValueError:
            out.append(0)
    while len(out) < 3:
        out.append(0)
    return tuple(out)


def is_newer(remote: str, local: str) -> bool:
    return parse_version(remote) > parse_version(local)


def can_self_install() -> bool:
    """Only the installed Windows build can replace itself."""
    if sys.platform != "win32" or not getattr(sys, "frozen", False):
        return False
    exe = Path(sys.executable).resolve()
    return (exe.parent / "unins000.exe").exists()


@dataclass
class UpdateInfo:
    version: str
    notes: str
    page_url: str
    asset_url: str = ""
    asset_name: str = ""
    size: int = 0
    sha256: str = ""


def parse_release(doc: dict) -> UpdateInfo | None:
    tag = str(doc.get("tag_name") or "").lstrip("vV")
    if not tag or doc.get("draft") or doc.get("prerelease"):
        return None
    info = UpdateInfo(version=tag, notes=str(doc.get("body") or ""),
                      page_url=str(doc.get("html_url") or RELEASES_PAGE))
    for a in doc.get("assets") or []:
        name = str(a.get("name") or "")
        if name.lower().startswith("quakeforge-setup") and name.lower().endswith(".exe"):
            info.asset_url = str(a.get("browser_download_url") or "")
            info.asset_name = name
            info.size = int(a.get("size") or 0)
            dg = str(a.get("digest") or "")
            info.sha256 = dg.split(":", 1)[1].lower() if dg.startswith("sha256:") else ""
    return info


class Updater(QObject):
    available = Signal(object)          # UpdateInfo
    up_to_date = Signal()
    progress = Signal(int)              # percent
    failed = Signal(str)
    ready_to_install = Signal(object)   # UpdateInfo

    def __init__(self, parent=None) -> None:
        super().__init__(parent)
        self.nam = QNetworkAccessManager(self)
        self.latest: UpdateInfo | None = None
        self.downloading = False
        self._file = None
        self._reply: QNetworkReply | None = None
        self._manual = False
        self.timer = QTimer(self)
        self.timer.setInterval(6 * 3600 * 1000)
        self.timer.timeout.connect(lambda: self.check(False))

    def start(self, enabled: bool) -> None:
        if enabled:
            QTimer.singleShot(20_000, lambda: self.check(False))   # let the app settle first
            self.timer.start()
        else:
            self.timer.stop()

    # ------------------------------------------------------------- check
    def check(self, manual: bool = True) -> None:
        self._manual = manual
        req = QNetworkRequest(QUrl(API))
        set_header(req, "User-Agent", UA.encode())
        set_header(req, "Accept", b"application/vnd.github+json")
        req.setTransferTimeout(20_000)
        reply = self.nam.get(req)
        reply.finished.connect(lambda r=reply: self._checked(r))

    def _checked(self, reply: QNetworkReply) -> None:
        try:
            if reply.error() != QNetworkReply.NetworkError.NoError:
                raise RuntimeError(reply.errorString())
            info = parse_release(json.loads(bytes(reply.readAll())))
            if info is None or not is_newer(info.version, __version__):
                log.info("No update (latest %s, running %s)", info.version if info else "?", __version__)
                self.up_to_date.emit()
                return
            log.info("Update available: %s -> %s", __version__, info.version)
            self.latest = info
            self.available.emit(info)
        except Exception as e:  # noqa: BLE001
            log.warning("Update check failed: %s", e)
            if self._manual:
                self.failed.emit(f"Couldn't check for updates: {e}")
        finally:
            reply.deleteLater()

    # ---------------------------------------------------------- download
    def download(self, info: UpdateInfo) -> None:
        if self.downloading or not info.asset_url:
            return
        d = data_dir() / "updates"
        d.mkdir(parents=True, exist_ok=True)
        for old in d.iterdir():
            if old.name != info.asset_name:
                try:
                    old.unlink()
                except OSError:
                    pass
        target = d / info.asset_name
        if target.exists() and self._verify(target, info):
            self.ready_to_install.emit(info)
            return
        self.downloading = True
        self._part = d / (info.asset_name + ".part")
        self._file = open(self._part, "wb")
        req = QNetworkRequest(QUrl(info.asset_url))
        set_header(req, "User-Agent", UA.encode())
        req.setAttribute(QNetworkRequest.Attribute.RedirectPolicyAttribute,
                         QNetworkRequest.RedirectPolicy.NoLessSafeRedirectPolicy)
        reply = self.nam.get(req)
        self._reply = reply
        reply.readyRead.connect(lambda: self._file and self._file.write(bytes(reply.readAll())))
        reply.downloadProgress.connect(self._on_progress)
        reply.finished.connect(lambda: self._downloaded(reply, info, target))

    def _on_progress(self, got: int, total: int) -> None:
        if total > 0:
            self.progress.emit(int(got * 100 / total))

    def _downloaded(self, reply: QNetworkReply, info: UpdateInfo, target: Path) -> None:
        self.downloading = False
        try:
            if self._file:
                self._file.write(bytes(reply.readAll()))
                self._file.close()
                self._file = None
            if reply.error() != QNetworkReply.NetworkError.NoError:
                raise RuntimeError(reply.errorString())
            if not self._verify(self._part, info):
                raise RuntimeError("the download was incomplete or corrupted")
            os.replace(self._part, target)
            self.ready_to_install.emit(info)
        except Exception as e:  # noqa: BLE001
            log.warning("Update download failed: %s", e)
            try:
                self._part.unlink()
            except OSError:
                pass
            self.failed.emit(f"Update download failed: {e}")
        finally:
            reply.deleteLater()
            self._reply = None

    @staticmethod
    def _verify(path: Path, info: UpdateInfo) -> bool:
        try:
            if info.size and path.stat().st_size != info.size:
                return False
            if info.sha256:
                h = hashlib.sha256()
                with open(path, "rb") as f:
                    for chunk in iter(lambda: f.read(1 << 20), b""):
                        h.update(chunk)
                return h.hexdigest() == info.sha256
            return True
        except OSError:
            return False

    def cancel(self) -> None:
        if self._reply is not None:
            self._reply.abort()

    # ----------------------------------------------------------- install
    def launch_installer(self, info: UpdateInfo) -> bool:
        """Runs the installer silently; it closes this app, upgrades and restarts it."""
        path = data_dir() / "updates" / info.asset_name
        try:
            flags = 0
            if sys.platform == "win32":
                flags = subprocess.DETACHED_PROCESS | subprocess.CREATE_NEW_PROCESS_GROUP
            subprocess.Popen([str(path), "/SILENT", "/SUPPRESSMSGBOXES", "/NORESTART", "/CLOSEAPPLICATIONS"],
                             creationflags=flags, close_fds=True)
            log.info("Launched installer for %s", info.version)
            return True
        except Exception as e:  # noqa: BLE001
            log.exception("Could not start installer")
            self.failed.emit(f"Could not start the installer: {e}")
            return False
