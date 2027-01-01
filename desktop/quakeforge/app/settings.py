"""User settings, stored as JSON in the per-user app-data folder."""
from __future__ import annotations

import json
import logging
import os
import sys
from dataclasses import dataclass, field, asdict, fields
from pathlib import Path

from ..core.alerts import AlertRules
from ..core.model import TIERS

log = logging.getLogger(__name__)


def data_dir() -> Path:
    if sys.platform == "win32":
        base = Path(os.environ.get("APPDATA") or Path.home() / "AppData" / "Roaming")
    elif sys.platform == "darwin":
        base = Path.home() / "Library" / "Application Support"
    else:
        base = Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local" / "share")
    d = base / "QuakeForge"
    d.mkdir(parents=True, exist_ok=True)
    return d


def atomic_write_json(path: Path, obj) -> None:
    tmp = path.with_suffix(path.suffix + ".tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(obj, f, separators=(",", ":"))
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def read_json(path: Path, default):
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except FileNotFoundError:
        return default
    except Exception:  # noqa: BLE001 - corrupt file: keep a copy and start fresh
        log.exception("Could not read %s; starting fresh", path)
        try:
            os.replace(path, path.with_suffix(path.suffix + ".corrupt"))
        except OSError:
            pass
        return default


def _default_tier_sounds() -> dict:
    return {t: "builtin" for t in TIERS}


@dataclass
class Settings:
    # general
    close_to_tray: bool = True
    start_with_os: bool = False
    start_minimized: bool = False
    check_updates: bool = True
    auto_install_updates: bool = True
    # data
    usgs_interval_s: int = 5
    emsc_enabled: bool = True
    retention_days: int = 7
    # display
    theme: str = "dark"                 # dark | light
    units: str = "km"                   # km | mi
    time_utc: bool = False
    clock_24h: bool = False
    map_style: str = "dark"             # dark | light | streets | satellite | terrain
    color_by: str = "age"               # age | magnitude
    show_plates: bool = True
    globe: bool = True
    map_key: str = ""                   # optional MapTiler API key
    list_window: str = "day"            # hour | day | week
    list_min_mag: float = 2.5
    near_me_only: bool = False
    show_deleted: bool = False
    # auto-track
    track_enabled: bool = True
    track_min_mag: float = 4.5
    track_near_only: bool = False
    track_on_revision: bool = True
    track_zoom: int = 5
    track_return_s: int = 60            # 0 = stay on the quake
    track_respect_user: bool = True     # don't move the map while you're using it
    track_raise_window: bool = False
    # location
    home_name: str = ""
    # sound / voice
    sounds_enabled: bool = True
    volume: int = 80
    sound_min_tier: str = "minor"
    tier_sounds: dict = field(default_factory=_default_tier_sounds)
    repeat_major: int = 3
    tts_enabled: bool = True
    tts_min_tier: str = "light"
    tts_rate: float = 0.0
    tts_voice: str = ""
    # alerts
    alerts: AlertRules = field(default_factory=AlertRules)
    settings_version: int = 3

    @staticmethod
    def path() -> Path:
        return data_dir() / "settings.json"

    @staticmethod
    def backup_path() -> Path:
        return data_dir() / "settings.backup.json"

    @classmethod
    def load(cls) -> "Settings":
        """Settings live in the user's app-data folder, which installs and updates never touch.
        A backup copy is restored automatically if the main file is ever missing or damaged."""
        d = read_json(cls.path(), None)
        if not isinstance(d, dict) or not d:
            b = read_json(cls.backup_path(), None)
            if isinstance(b, dict) and b:
                log.warning("Settings file missing or damaged; restored from backup")
                d = b
            else:
                d = {}
        return cls.from_dict(d)

    @classmethod
    def from_dict(cls, d: dict) -> "Settings":
        s = cls()
        if not isinstance(d, dict):
            return s
        names = {f.name for f in fields(cls)}
        for k, v in d.items():
            if k == "alerts" and isinstance(v, dict):
                rn = {f.name for f in fields(AlertRules)}
                for rk, rv in v.items():
                    if rk in rn:
                        setattr(s.alerts, rk, rv)
            elif k in names:
                setattr(s, k, v)
        if int(d.get("settings_version", 1)) < 2:
            # 1.0.x defaulted to checking every 15 s; the faster USGS live lane makes 10 s worthwhile
            if s.usgs_interval_s == 15:
                s.usgs_interval_s = 10
            s.settings_version = 2
        if int(d.get("settings_version", 1)) < 3:
            # faster alerts: the live-catalog check is tiny, so check every 5 s
            if s.usgs_interval_s == 10:
                s.usgs_interval_s = 5
            s.settings_version = 3
        for t in TIERS:
            s.tier_sounds.setdefault(t, "builtin")
        s.alerts.units = s.units
        s.usgs_interval_s = max(5, int(s.usgs_interval_s))
        return s

    def to_dict(self) -> dict:
        self.alerts.units = self.units
        d = asdict(self)
        d["_app"] = "QuakeForge"
        return d

    def save(self) -> None:
        try:
            d = self.to_dict()
            atomic_write_json(self.path(), d)
            atomic_write_json(self.backup_path(), d)
        except Exception:  # noqa: BLE001
            log.exception("Could not save settings")

    def export_to(self, path: str) -> None:
        with open(path, "w", encoding="utf-8") as f:
            json.dump(self.to_dict(), f, indent=2)

    def import_from(self, path: str) -> None:
        """Replaces every setting with the ones in an exported file (raises ValueError if invalid)."""
        with open(path, "r", encoding="utf-8") as f:
            d = json.load(f)
        if not isinstance(d, dict) or not ({"alerts", "theme", "units"} & set(d)):
            raise ValueError("this isn't a TremorTracker settings file")
        new = Settings.from_dict(d)
        for f_ in fields(Settings):
            setattr(self, f_.name, getattr(new, f_.name))
        self.save()
