"""Parsers that turn raw feed JSON into Solution objects.

Every parser is defensive: a malformed feature returns None instead of
raising, so one bad record can never take down a refresh.
"""
from __future__ import annotations

import re
from datetime import datetime, timezone
from typing import Iterable, Optional

from .model import Solution

_ISO_RE = re.compile(
    r"^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:?\d{2})?$"
)


def parse_iso_ms(s: str) -> Optional[int]:
    if not s:
        return None
    m = _ISO_RE.match(s.strip())
    if not m:
        return None
    y, mo, d, h, mi, se, frac, tz = m.groups()
    try:
        dt = datetime(int(y), int(mo), int(d), int(h), int(mi), int(se), tzinfo=timezone.utc)
    except ValueError:
        return None
    ms = int(dt.timestamp() * 1000)
    if frac:
        ms += int((frac + "000")[:3])
    if tz and tz != "Z":
        sign = 1 if tz[0] == "+" else -1
        tz = tz[1:].replace(":", "")
        ms -= sign * (int(tz[:2]) * 3600 + int(tz[2:]) * 60) * 1000
    return ms


def _f(v) -> Optional[float]:
    try:
        if v is None or v == "":
            return None
        x = float(v)
        return x if x == x else None  # NaN check
    except (TypeError, ValueError):
        return None


def _i(v) -> Optional[int]:
    f = _f(v)
    return None if f is None else int(f)


# --------------------------------------------------------------------------
# USGS GeoJSON (https://earthquake.usgs.gov/earthquakes/feed/v1.0/geojson.php)
# --------------------------------------------------------------------------
def parse_usgs_feature(f: dict) -> Optional[Solution]:
    try:
        p = f.get("properties") or {}
        c = (f.get("geometry") or {}).get("coordinates") or []
        if len(c) < 2:
            return None
        lon, lat = _f(c[0]), _f(c[1])
        t = _i(p.get("time"))
        sid = f.get("id")
        if lon is None or lat is None or t is None or not sid:
            return None
        ids = [i for i in str(p.get("ids") or "").split(",") if i]
        if sid not in ids:
            ids.insert(0, sid)
        return Solution(
            source="USGS",
            sid=str(sid),
            time=t,
            updated=_i(p.get("updated")) or t,
            lat=lat,
            lon=lon,
            depth=_f(c[2]) if len(c) > 2 else None,
            mag=_f(p.get("mag")),
            mag_type=str(p.get("magType") or ""),
            place=str(p.get("place") or ""),
            status=str(p.get("status") or "automatic").lower(),
            url=str(p.get("url") or f"https://earthquake.usgs.gov/earthquakes/eventpage/{sid}"),
            ids=ids,
            tsunami=bool(_i(p.get("tsunami")) or 0),
            alert=(str(p["alert"]) if p.get("alert") else None),
            felt=_i(p.get("felt")),
            mmi=_f(p.get("mmi")),
            sig=_i(p.get("sig")),
            net=str(p.get("net") or ""),
            event_type=str(p.get("type") or "earthquake"),
        )
    except Exception:  # noqa: BLE001 - never let one record break a batch
        return None


def parse_usgs_collection(doc: dict) -> tuple[list[Solution], Optional[int]]:
    feats = doc.get("features") or []
    gen = _i((doc.get("metadata") or {}).get("generated"))
    out = [s for s in (parse_usgs_feature(f) for f in feats) if s]
    return out, gen


# --------------------------------------------------------------------------
# EMSC Seismic Portal (websocket + FDSN JSON share the same feature shape)
# --------------------------------------------------------------------------
_EMSC_QUAKE_TYPES = {"ke", "se", "fe", "", None}


def _title_region(s: str) -> str:
    if not s:
        return ""
    small = {"of", "and", "the", "near", "off", "in"}
    words = s.lower().split()
    out = []
    for i, w in enumerate(words):
        if i and w in small:
            out.append(w)
        else:
            out.append("-".join(x[:1].upper() + x[1:] for x in w.split("-")))
    return " ".join(out)


def parse_emsc_feature(f: dict) -> Optional[Solution]:
    try:
        p = f.get("properties") or {}
        unid = p.get("unid") or f.get("id")
        lat, lon = _f(p.get("lat")), _f(p.get("lon"))
        if lat is None or lon is None:
            c = (f.get("geometry") or {}).get("coordinates") or []
            if len(c) >= 2:
                lon, lat = _f(c[0]), _f(c[1])
        t = parse_iso_ms(str(p.get("time") or ""))
        if not unid or lat is None or lon is None or t is None:
            return None
        depth = _f(p.get("depth"))
        if depth is None:
            c = (f.get("geometry") or {}).get("coordinates") or []
            if len(c) > 2 and _f(c[2]) is not None:
                depth = abs(_f(c[2]))
        evtype = p.get("evtype")
        return Solution(
            source="EMSC",
            sid=str(unid),
            time=t,
            updated=parse_iso_ms(str(p.get("lastupdate") or "")) or t,
            lat=lat,
            lon=lon,
            depth=depth,
            mag=_f(p.get("mag")),
            mag_type=str(p.get("magtype") or ""),
            place=_title_region(str(p.get("flynn_region") or "")),
            status="automatic",
            url=f"https://www.seismicportal.eu/eventdetails.html?unid={unid}",
            ids=[str(unid)],
            net=str(p.get("auth") or ""),
            event_type="earthquake" if evtype in _EMSC_QUAKE_TYPES else str(evtype),
        )
    except Exception:  # noqa: BLE001
        return None


def parse_emsc_message(msg: dict) -> tuple[str, Optional[Solution]]:
    """Websocket message: {"action": "create"|"update", "data": Feature}."""
    action = str(msg.get("action") or "update")
    return action, parse_emsc_feature(msg.get("data") or {})


def parse_emsc_collection(doc: dict) -> list[Solution]:
    return [s for s in (parse_emsc_feature(f) for f in (doc.get("features") or [])) if s]


def ids_in(sols: Iterable[Solution]) -> set[str]:
    out: set[str] = set()
    for s in sols:
        out.update(s.all_ids())
    return out
