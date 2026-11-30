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
    usgs_interval_s: int = 15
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

    @staticmethod
    def path() -> Path:
        return data_dir() / "settings.json"

    @classmethod
    def load(cls) -> "Settings":
        d = read_json(cls.path(), {})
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
        for t in TIERS:
            s.tier_sounds.setdefault(t, "builtin")
        s.alerts.units = s.units
        s.usgs_interval_s = max(5, int(s.usgs_interval_s))
        return s

    def save(self) -> None:
        self.alerts.units = self.units
        try:
            atomic_write_json(self.path(), asdict(self))
        except Exception:  # noqa: BLE001
            log.exception("Could not save settings")
