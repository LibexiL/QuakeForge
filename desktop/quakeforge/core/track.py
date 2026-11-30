"""Auto-track: decide which incoming change (if any) the map should fly to."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Optional

from .geo import haversine_km
from .merge import Change

MAX_AGE_MS = 15 * 60_000      # only fresh quakes; never fly around while back-filling history


@dataclass
class TrackRules:
    enabled: bool = True
    min_mag: float = 4.5
    near_only: bool = False
    home_lat: Optional[float] = None
    home_lon: Optional[float] = None
    radius_km: float = 300.0
    on_revision: bool = True
    earthquakes_only: bool = True


def pick_track_target(changes: list[Change], r: TrackRules, now: int,
                      already: set[str]) -> Optional[Change]:
    """Returns the most significant change worth tracking, or None.

    A quake qualifies when it is fresh, big enough and inside the chosen area,
    and either newly reported or revised up across the minimum. A quake that
    was already tracked is re-focused only when its magnitude is revised by
    0.3 or more (if on_revision is enabled).
    """
    if not r.enabled:
        return None
    best: Optional[Change] = None
    for c in changes:
        ev = c.event
        if ev.deleted or c.kind == "deleted":
            continue
        if r.earthquakes_only and ev.pref.event_type != "earthquake":
            continue
        m = ev.mag
        if m is None or m < r.min_mag:
            continue
        if now - ev.time > MAX_AGE_MS or ev.time - now > 10 * 60_000:
            continue
        if r.near_only:
            if r.home_lat is None or r.home_lon is None:
                continue
            if haversine_km(r.home_lat, r.home_lon, ev.lat, ev.lon) > r.radius_km:
                continue
        if c.kind == "new":
            if ev.key in already:
                continue
        elif c.kind == "revised":
            crossed = c.prev_mag is None or c.prev_mag < r.min_mag
            if ev.key not in already:
                if not crossed:            # was already big but we never tracked it (too old etc.)
                    continue
            else:
                # already tracked once: only re-focus on a significant magnitude revision
                big_change = c.prev_mag is not None and abs(m - c.prev_mag) >= 0.3
                if not (r.on_revision and big_change):
                    continue
        else:
            continue
        if best is None or (m > (best.event.mag or -9)):
            best = c
    return best
