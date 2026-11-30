"""Alert rules: decide which changes deserve a notification, sound or voice."""
from __future__ import annotations

import re
from dataclasses import dataclass, asdict
from typing import Optional

from .geo import haversine_km, fmt_distance
from .merge import Change
from .model import Event, fmt_mag, tier_for, TIERS

PAGER_LEVELS = ["green", "yellow", "orange", "red"]
_DIR_WORDS = {
    "N": "north", "S": "south", "E": "east", "W": "west",
    "NE": "northeast", "NW": "northwest", "SE": "southeast", "SW": "southwest",
    "NNE": "north-northeast", "ENE": "east-northeast", "ESE": "east-southeast",
    "SSE": "south-southeast", "SSW": "south-southwest", "WSW": "west-southwest",
    "WNW": "west-northwest", "NNW": "north-northwest",
}
_PLACE_RE = re.compile(r"^(\d+(?:\.\d+)?)\s*km\s+([NSEW]{1,3})\s+of\s+(.*)$")


@dataclass
class AlertRules:
    enabled: bool = True
    global_min: float = 5.0
    local_enabled: bool = False
    home_lat: Optional[float] = None
    home_lon: Optional[float] = None
    local_radius_km: float = 300.0
    local_min: float = 2.5
    max_age_min: int = 30
    notify_revisions: bool = True
    revision_delta: float = 0.3
    tsunami_always: bool = True
    pager_min: str = "yellow"           # off | green | yellow | orange | red
    quiet_enabled: bool = False
    quiet_start: str = "22:00"
    quiet_end: str = "07:00"
    quiet_override_mag: float = 6.0
    earthquakes_only: bool = True
    units: str = "km"

    def has_home(self) -> bool:
        return self.home_lat is not None and self.home_lon is not None


@dataclass
class Alert:
    key: str
    title: str
    body: str
    speak: str
    tier: str
    mag: Optional[float]
    reason: str
    is_revision: bool = False
    quiet: bool = False


def _hm(s: str) -> int:
    try:
        h, m = s.split(":")
        return (int(h) % 24) * 60 + int(m) % 60
    except Exception:  # noqa: BLE001
        return 0


def in_quiet_hours(rules: AlertRules, minute_of_day: int) -> bool:
    if not rules.quiet_enabled:
        return False
    a, b = _hm(rules.quiet_start), _hm(rules.quiet_end)
    if a == b:
        return False
    if a < b:
        return a <= minute_of_day < b
    return minute_of_day >= a or minute_of_day < b


def spoken_place(place: str, units: str = "km") -> str:
    m = _PLACE_RE.match(place.strip())
    if not m:
        return place
    dist, d, rest = m.groups()
    dist_v = float(dist)
    unit = "kilometers"
    if units == "mi":
        dist_v = dist_v / 1.609344
        unit = "miles"
    n = round(dist_v)
    if n == 1:
        unit = unit[:-1]
    return f"{n} {unit} {_DIR_WORDS.get(d, d)} of {rest}"


def ago(ms: int) -> str:
    s = max(0, ms // 1000)
    if s < 60:
        return f"{s}s ago"
    if s < 3600:
        return f"{s // 60} min ago"
    if s < 86400:
        return f"{s // 3600} h {s % 3600 // 60} min ago"
    return f"{s // 86400} d ago"


@dataclass
class _Seen:
    mag: Optional[float]
    tsunami: bool
    pager: Optional[str]


class AlertEngine:
    def __init__(self, rules: AlertRules) -> None:
        self.rules = rules
        self.notified: dict[str, _Seen] = {}

    # -- persistence of what we've already alerted on (survives restarts)
    def state(self) -> dict:
        return {k: asdict(v) for k, v in self.notified.items()}

    def load_state(self, d: dict) -> None:
        self.notified = {}
        for k, v in (d or {}).items():
            try:
                self.notified[k] = _Seen(v.get("mag"), bool(v.get("tsunami")), v.get("pager"))
            except Exception:  # noqa: BLE001
                continue

    def forget_missing(self, keys: set[str]) -> None:
        for k in list(self.notified):
            if k not in keys:
                del self.notified[k]

    # -- matching
    def distance_km(self, ev: Event) -> Optional[float]:
        r = self.rules
        if not r.has_home():
            return None
        return haversine_km(r.home_lat, r.home_lon, ev.lat, ev.lon)

    def match_reason(self, ev: Event) -> Optional[str]:
        r = self.rules
        mag = ev.mag
        if r.tsunami_always and ev.tsunami:
            return "Tsunami flag"
        if r.pager_min in PAGER_LEVELS and ev.alert in PAGER_LEVELS:
            if PAGER_LEVELS.index(ev.alert) >= PAGER_LEVELS.index(r.pager_min):
                return f"PAGER {ev.alert} alert"
        if mag is None:
            return None
        if mag >= r.global_min:
            return f"M{r.global_min:g}+ anywhere"
        if r.local_enabled and r.has_home() and mag >= r.local_min:
            d = self.distance_km(ev)
            if d is not None and d <= r.local_radius_km:
                return f"M{r.local_min:g}+ within {fmt_distance(r.local_radius_km, r.units)}"
        return None

    def evaluate(self, changes: list[Change], now: int, minute_of_day: int) -> list[Alert]:
        r = self.rules
        if not r.enabled:
            # still remember them so enabling later doesn't dump a backlog
            for c in changes:
                if c.kind != "deleted" and self.match_reason(c.event):
                    self._remember(c.event)
            return []
        out: list[Alert] = []
        quiet_now = in_quiet_hours(r, minute_of_day)
        for c in changes:
            ev = c.event
            if c.kind == "deleted" or ev.deleted:
                continue
            if r.earthquakes_only and ev.pref.event_type != "earthquake":
                continue
            age = now - ev.time
            reason = self.match_reason(ev)
            seen = self.notified.get(ev.key)
            if seen is None:
                if reason is None or age > r.max_age_min * 60_000 or age < -10 * 60_000:
                    continue
                self._remember(ev)
                out.append(self._build(ev, reason, now, quiet_now, None))
                continue
            # already alerted once: only re-alert on significant revisions
            if not r.notify_revisions or age > 12 * 3_600_000:
                self._remember(ev)
                continue
            big_mag = (ev.mag is not None and seen.mag is not None
                       and abs(ev.mag - seen.mag) >= r.revision_delta - 1e-9)
            new_tsu = ev.tsunami and not seen.tsunami
            pager_up = (ev.alert in PAGER_LEVELS and
                        (seen.pager not in PAGER_LEVELS or
                         PAGER_LEVELS.index(ev.alert) > PAGER_LEVELS.index(seen.pager)))
            if big_mag or new_tsu or pager_up:
                why = ("Tsunami flag" if new_tsu else
                       f"PAGER {ev.alert} alert" if pager_up else "Magnitude revised")
                prev = seen.mag
                self._remember(ev)
                out.append(self._build(ev, why, now, quiet_now, prev))
            elif ev.mag is not None and seen.mag is not None and reason is None:
                # revised below thresholds; keep tracking silently
                self._remember(ev)
        return out

    def _remember(self, ev: Event) -> None:
        self.notified[ev.key] = _Seen(ev.mag, ev.tsunami, ev.alert)

    def _build(self, ev: Event, reason: str, now: int, quiet_now: bool,
               prev_mag: Optional[float]) -> Alert:
        r = self.rules
        p = ev.pref
        tier = tier_for(ev.mag)
        is_rev = prev_mag is not None
        if prev_mag is not None and ev.mag is not None and abs(prev_mag - ev.mag) >= 0.05:
            title = f"Revised: M{fmt_mag(prev_mag)} → M{fmt_mag(ev.mag)} — {ev.place}"
        elif prev_mag is not None:
            title = f"Update: M{fmt_mag(ev.mag)} — {ev.place} ({reason})"
        else:
            title = f"M{fmt_mag(ev.mag)} earthquake — {ev.place}"
        bits = []
        if p.depth is not None:
            bits.append(f"Depth {fmt_distance(p.depth, r.units)}")
        bits.append(ago(now - ev.time))
        d = self.distance_km(ev)
        if d is not None:
            bits.append(f"{fmt_distance(d, r.units)} from home")
        bits.append(f"{p.source} ({p.status})")
        if ev.tsunami:
            bits.append("TSUNAMI FLAG")
        if ev.alert:
            bits.append(f"PAGER {ev.alert.upper()}")
        body = " · ".join(bits)
        place = spoken_place(ev.place, r.units)
        mag_word = "unknown magnitude" if ev.mag is None else f"magnitude {ev.mag:.1f}"
        if prev_mag is not None and ev.mag is not None and abs(prev_mag - ev.mag) >= 0.05:
            speak = f"Earthquake revised to {mag_word}, {place}."
        else:
            speak = f"{mag_word.capitalize()} earthquake, {place}."
        if ev.tsunami:
            speak += " A tsunami flag has been issued."
        quiet = quiet_now and not ev.tsunami and (
            ev.mag is None or ev.mag < r.quiet_override_mag)
        return Alert(key=ev.key, title=title, body=body, speak=speak, tier=tier,
                     mag=ev.mag, reason=reason, is_revision=is_rev, quiet=quiet)


def highest_tier(alerts: list[Alert]) -> str:
    return max((a.tier for a in alerts), key=TIERS.index, default="minor")
