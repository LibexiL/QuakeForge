"""Data model shared by every part of TremorTracker.

An *Event* is one physical earthquake. Each data source (USGS, EMSC) that
reports it contributes a *Solution*. The event's displayed values always come
from its preferred solution (USGS when available, since USGS publishes
reviewed solutions and PAGER/tsunami info; otherwise EMSC). Every meaningful
change to the displayed values is recorded as a *Revision*.
"""
from __future__ import annotations

from dataclasses import dataclass, field, asdict
from typing import Optional

SOURCE_PRIORITY = {"USGS": 0, "EMSC": 1}

TIERS = ["minor", "light", "moderate", "strong", "major"]
TIER_LABELS = {
    "minor": "Minor (< 4.0)",
    "light": "Light (4.0 – 4.9)",
    "moderate": "Moderate (5.0 – 5.9)",
    "strong": "Strong (6.0 – 6.9)",
    "major": "Major (7.0+)",
}


def tier_for(mag: Optional[float]) -> str:
    if mag is None or mag < 4.0:
        return "minor"
    if mag < 5.0:
        return "light"
    if mag < 6.0:
        return "moderate"
    if mag < 7.0:
        return "strong"
    return "major"


@dataclass(slots=True)
class Solution:
    source: str                 # "USGS" | "EMSC"
    sid: str                    # the source's id for this event
    time: int                   # origin time, epoch ms (UTC)
    updated: int                # source's last-update time, epoch ms
    lat: float
    lon: float
    depth: Optional[float]      # km, positive down
    mag: Optional[float]
    mag_type: str = ""
    place: str = ""
    status: str = "automatic"   # automatic | reviewed | deleted
    url: str = ""
    ids: list[str] = field(default_factory=list)   # every id known for it
    tsunami: bool = False
    alert: Optional[str] = None  # PAGER level: green/yellow/orange/red
    felt: Optional[int] = None
    mmi: Optional[float] = None
    sig: Optional[int] = None
    net: str = ""
    event_type: str = "earthquake"

    def all_ids(self) -> list[str]:
        out = [f"{self.source}:{self.sid}"]
        for i in self.ids:
            k = f"{self.source}:{i}"
            if k not in out:
                out.append(k)
        return out

    def to_dict(self) -> dict:
        return asdict(self)

    @staticmethod
    def from_dict(d: dict) -> "Solution":
        return Solution(**{k: d[k] for k in Solution.__dataclass_fields__ if k in d})


@dataclass(slots=True)
class Revision:
    at: int            # local wall-clock ms when we saw the change
    source: str
    kind: str          # new | mag | location | depth | status | source | alert | deleted
    text: str          # human readable, e.g. "M4.2 → M4.5"
    old_mag: Optional[float] = None
    new_mag: Optional[float] = None

    def to_dict(self) -> dict:
        return asdict(self)

    @staticmethod
    def from_dict(d: dict) -> "Revision":
        return Revision(**{k: d[k] for k in Revision.__dataclass_fields__ if k in d})


MAX_REVISIONS = 50


@dataclass(slots=True)
class Event:
    key: str
    first_seen: int
    solutions: dict[str, Solution] = field(default_factory=dict)
    revisions: list[Revision] = field(default_factory=list)
    deleted: bool = False

    # ---- preferred values -------------------------------------------------
    @property
    def pref(self) -> Solution:
        return min(self.solutions.values(), key=lambda s: SOURCE_PRIORITY.get(s.source, 9))

    @property
    def mag(self) -> Optional[float]:
        return self.pref.mag

    @property
    def time(self) -> int:
        return self.pref.time

    @property
    def lat(self) -> float:
        return self.pref.lat

    @property
    def lon(self) -> float:
        return self.pref.lon

    @property
    def depth(self) -> Optional[float]:
        return self.pref.depth

    @property
    def place(self) -> str:
        for s in sorted(self.solutions.values(), key=lambda s: SOURCE_PRIORITY.get(s.source, 9)):
            if s.place:
                return s.place
        return "Unknown location"

    @property
    def tier(self) -> str:
        return tier_for(self.mag)

    @property
    def revision_count(self) -> int:
        return sum(1 for r in self.revisions if r.kind != "new")

    @property
    def last_change(self) -> int:
        return self.revisions[-1].at if self.revisions else self.first_seen

    @property
    def tsunami(self) -> bool:
        return any(s.tsunami for s in self.solutions.values())

    @property
    def alert(self) -> Optional[str]:
        u = self.solutions.get("USGS")
        return u.alert if u else None

    def add_revision(self, r: Revision) -> None:
        self.revisions.append(r)
        if len(self.revisions) > MAX_REVISIONS:
            # keep the "new" record plus the most recent ones
            self.revisions = self.revisions[:1] + self.revisions[-(MAX_REVISIONS - 1):]

    def to_dict(self) -> dict:
        return {
            "key": self.key,
            "first_seen": self.first_seen,
            "deleted": self.deleted,
            "solutions": {k: v.to_dict() for k, v in self.solutions.items()},
            "revisions": [r.to_dict() for r in self.revisions],
        }

    @staticmethod
    def from_dict(d: dict) -> "Event":
        return Event(
            key=d["key"],
            first_seen=int(d.get("first_seen", 0)),
            deleted=bool(d.get("deleted", False)),
            solutions={k: Solution.from_dict(v) for k, v in d.get("solutions", {}).items()},
            revisions=[Revision.from_dict(r) for r in d.get("revisions", [])],
        )


def fmt_mag(m: Optional[float]) -> str:
    return "?" if m is None else f"{m:.1f}"
