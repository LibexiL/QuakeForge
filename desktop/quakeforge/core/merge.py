"""The catalog: merges solutions from all sources into events and records
revisions. Pure Python, no Qt, fully unit-tested.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Iterable, Optional

from .geo import haversine_km
from .model import Event, Revision, Solution, fmt_mag

MINUTE = 60_000
HOUR = 60 * MINUTE
DAY = 24 * HOUR


@dataclass
class Change:
    event: Event
    kind: str                      # new | revised | updated | deleted
    revisions: list[Revision] = field(default_factory=list)
    prev_mag: Optional[float] = None


def _values(s: Solution) -> tuple:
    return (s.time, s.lat, s.lon, s.depth, s.mag, s.mag_type, s.status,
            s.tsunami, s.alert, s.felt, s.place, s.sid)


def diff_solutions(old: Solution, new: Solution, now: int) -> list[Revision]:
    revs: list[Revision] = []
    src = new.source

    def rev(kind: str, text: str) -> None:
        revs.append(Revision(at=now, source=src, kind=kind, text=text,
                             old_mag=old.mag, new_mag=new.mag))

    if old.source != new.source:
        rev("source", f"Switched to {new.source} solution")
    if (old.mag is None) != (new.mag is None) or (
        old.mag is not None and new.mag is not None and abs(old.mag - new.mag) >= 0.05
    ):
        mt = f" {new.mag_type}" if new.mag_type else ""
        rev("mag", f"M{fmt_mag(old.mag)} → M{fmt_mag(new.mag)}{mt}")
    moved = haversine_km(old.lat, old.lon, new.lat, new.lon)
    if moved >= 3.0:
        rev("location", f"Epicenter moved {moved:.0f} km")
    if old.depth is not None and new.depth is not None and abs(old.depth - new.depth) >= 3.0:
        rev("depth", f"Depth {old.depth:.0f} → {new.depth:.0f} km")
    if old.status.lower() != new.status.lower() and "deleted" not in (old.status, new.status):
        rev("status", f"Status {old.status} → {new.status}")
    if old.source == new.source == "USGS":
        if (old.alert or None) != (new.alert or None):
            rev("alert", f"PAGER alert {old.alert or 'none'} → {new.alert or 'none'}")
        if old.tsunami != new.tsunami:
            rev("alert", "Tsunami flag " + ("SET" if new.tsunami else "cleared"))
    return revs


class Catalog:
    def __init__(self, assoc_seconds: float = 25.0, assoc_km: float = 150.0,
                 retention_ms: int = 8 * DAY) -> None:
        self.assoc_ms = int(assoc_seconds * 1000)
        self.assoc_km = assoc_km
        self.retention_ms = retention_ms
        self.events: dict[str, Event] = {}
        self._index: dict[str, str] = {}            # "SRC:id" -> event key
        self._buckets: dict[int, set[str]] = {}     # minute -> keys
        self._bucket_of: dict[str, int] = {}
        self._strikes: dict[str, int] = {}

    # ------------------------------------------------------------ indexing
    def _index_event(self, ev: Event) -> None:
        for s in ev.solutions.values():
            for i in s.all_ids():
                self._index[i] = ev.key
        b = ev.time // MINUTE
        old = self._bucket_of.get(ev.key)
        if old != b:
            if old is not None:
                self._buckets.get(old, set()).discard(ev.key)
            self._buckets.setdefault(b, set()).add(ev.key)
            self._bucket_of[ev.key] = b

    def _rebuild(self) -> None:
        self._index.clear()
        self._buckets.clear()
        self._bucket_of.clear()
        for ev in self.events.values():
            self._index_event(ev)

    def find(self, sol: Solution) -> Optional[Event]:
        for i in sol.all_ids():
            k = self._index.get(i)
            if k is not None and k in self.events:
                return self.events[k]
        return None

    def _associate(self, sol: Solution) -> Optional[Event]:
        best, best_score = None, 1e9
        b = sol.time // MINUTE
        span = self.assoc_ms // MINUTE + 1
        for bb in range(b - span, b + span + 1):
            for k in self._buckets.get(bb, ()):
                ev = self.events.get(k)
                if ev is None or ev.deleted or sol.source in ev.solutions:
                    continue
                p = ev.pref
                dt = abs(p.time - sol.time)
                if dt > self.assoc_ms:
                    continue
                dist = haversine_km(p.lat, p.lon, sol.lat, sol.lon)
                if dist > self.assoc_km:
                    continue
                if p.mag is not None and sol.mag is not None and abs(p.mag - sol.mag) > 1.2:
                    continue
                score = dt / self.assoc_ms + dist / self.assoc_km
                if score < best_score:
                    best, best_score = ev, score
        return best

    # ------------------------------------------------------------- updates
    def upsert(self, sol: Solution, now: int) -> Optional[Change]:
        ev = self.find(sol) or self._associate(sol)
        if ev is None:
            if sol.status == "deleted":
                return None
            key = sol.all_ids()[0]
            while key in self.events:          # extremely unlikely
                key += "+"
            ev = Event(key=key, first_seen=now, solutions={sol.source: sol})
            mt = f" {sol.mag_type}" if sol.mag_type else ""
            ev.add_revision(Revision(at=now, source=sol.source, kind="new",
                                     text=f"First reported by {sol.source}: M{fmt_mag(sol.mag)}{mt}",
                                     new_mag=sol.mag))
            self.events[key] = ev
            self._index_event(ev)
            return Change(ev, "new", list(ev.revisions), None)

        existing = ev.solutions.get(sol.source)
        if existing is not None:
            if sol.updated < existing.updated:
                return None
            if _values(existing) == _values(sol) and existing.updated == sol.updated:
                self._index_event_ids(ev, sol)
                return None

        if sol.status == "deleted":
            if existing is None:
                return None          # nothing of ours to delete
            return self._drop_solution(ev, sol.source, now, sol)

        old = ev.pref
        was_deleted = ev.deleted

        ev.solutions[sol.source] = sol
        ev.deleted = False
        self._strikes.pop(ev.key, None)
        new = ev.pref
        revs = diff_solutions(old, new, now)
        if was_deleted:
            revs.insert(0, Revision(at=now, source=sol.source, kind="status",
                                    text="Event reinstated", old_mag=old.mag, new_mag=new.mag))
        for r in revs:
            ev.add_revision(r)
        self._index_event(ev)
        return Change(ev, "revised" if revs else "updated", revs, old.mag)

    def _index_event_ids(self, ev: Event, sol: Solution) -> None:
        for i in sol.all_ids():
            self._index[i] = ev.key

    def _drop_solution(self, ev: Event, source: str, now: int,
                       sol: Optional[Solution] = None) -> Optional[Change]:
        old = ev.pref
        if len(ev.solutions) > 1:
            ev.solutions.pop(source, None)
            new = ev.pref
            revs = [Revision(at=now, source=source, kind="status",
                             text=f"{source} deleted its solution", old_mag=old.mag, new_mag=new.mag)]
            revs += diff_solutions(old, new, now)
            for r in revs:
                ev.add_revision(r)
            self._index_event(ev)
            return Change(ev, "revised", revs, old.mag)
        if ev.deleted:
            return None
        ev.deleted = True
        if sol is not None:
            ev.solutions[source] = sol
        r = Revision(at=now, source=source, kind="deleted",
                     text=f"Deleted by {source}", old_mag=old.mag, new_mag=old.mag)
        ev.add_revision(r)
        return Change(ev, "deleted", [r], old.mag)

    def upsert_many(self, sols: Iterable[Solution], now: int) -> list[Change]:
        out = []
        # oldest first so associations are made in a natural order
        for s in sorted(sols, key=lambda s: s.time):
            c = self.upsert(s, now)
            if c is not None:
                out.append(c)
        return out

    def reconcile_usgs(self, present_ids: set[str], window_start: int,
                       generated: int, now: int) -> list[Change]:
        """USGS feeds silently drop deleted events. If an event that should be
        well inside a feed's window is missing from two consecutive fetches,
        treat its USGS solution as deleted."""
        out: list[Change] = []
        for ev in list(self.events.values()):
            u = ev.solutions.get("USGS")
            if u is None or ev.deleted:
                continue
            if u.time < window_start + HOUR or u.time > generated - 5 * MINUTE:
                continue
            if ev.first_seen > generated - 5 * MINUTE:
                continue
            if any(i in present_ids for i in u.all_ids()):
                self._strikes.pop(ev.key, None)
                continue
            n = self._strikes.get(ev.key, 0) + 1
            self._strikes[ev.key] = n
            if n >= 2:
                self._strikes.pop(ev.key, None)
                c = self._drop_solution(ev, "USGS", now)
                if c:
                    out.append(c)
        return out

    def prune(self, now: int) -> list[str]:
        cutoff = now - self.retention_ms
        gone = [k for k, e in self.events.items() if e.time < cutoff]
        for k in gone:
            del self.events[k]
            self._strikes.pop(k, None)
        if gone:
            self._rebuild()
        return gone

    # -------------------------------------------------------- persistence
    def to_dict(self) -> dict:
        return {"v": 1, "events": [e.to_dict() for e in self.events.values()]}

    def load_dict(self, d: dict) -> None:
        self.events.clear()
        for ed in d.get("events", []):
            try:
                ev = Event.from_dict(ed)
                if ev.solutions:
                    self.events[ev.key] = ev
            except Exception:  # noqa: BLE001 - skip corrupt records
                continue
        self._rebuild()
