"""HTML for the event details pane."""
from __future__ import annotations

import html
import time

from ..core.geo import bearing_deg, compass, fmt_distance, haversine_km
from ..core.model import Event, fmt_mag, TIER_LABELS
from .settings import Settings
from .style import fmt_full_time, fmt_time, mag_color, mag_text_color

PAGER_COLORS = {"green": "#30d158", "yellow": "#ffd60a", "orange": "#ff9f0a", "red": "#ff453a"}


def _ago(ms: int) -> str:
    s = max(0, int(time.time() - ms / 1000))
    if s < 60:
        return f"{s} seconds ago"
    if s < 3600:
        return f"{s // 60} min ago"
    if s < 86400:
        return f"{s // 3600} h {s % 3600 // 60} min ago"
    return f"{s // 86400} days ago"


def details_html(ev: Event | None, s: Settings, dark: bool) -> str:
    fg = "#e6e9ef" if dark else "#1c1c1e"
    sub = "#9aa3ad" if dark else "#5f6670"
    line = "#2c333e" if dark else "#d6d9de"
    css = f"""
    <style>
      body {{ color:{fg}; font-family:'Segoe UI',sans-serif; font-size:10pt; }}
      .sub {{ color:{sub}; }}
      td {{ padding:2px 10px 2px 0; vertical-align:top; }}
      td.k {{ color:{sub}; white-space:nowrap; }}
      a {{ color:#0a84ff; text-decoration:none; }}
      h2 {{ margin:0; font-size:15pt; }}
      .rev td {{ border-bottom:1px solid {line}; padding:3px 10px 3px 0; }}
    </style>"""
    if ev is None:
        return css + "<p class='sub' style='margin:16px'>Select an earthquake to see details, its sources and revision history.</p>"
    p = ev.pref
    mc = mag_color(ev.mag).name()
    tc = mag_text_color(ev.mag).name()
    loc_t, utc_t = fmt_full_time(ev.time, s.clock_24h)
    badge = (f"<table cellspacing=0 cellpadding=0><tr><td style='background:{mc};color:{tc};"
             f"font-size:22pt;font-weight:700;padding:6px 14px;'>{fmt_mag(ev.mag)}</td>"
             f"<td style='padding-left:12px'><h2>{html.escape(ev.place)}</h2>"
             f"<span class='sub'>{html.escape(TIER_LABELS[ev.tier])} · {html.escape(p.mag_type or 'mag')} · "
             f"{_ago(ev.time)}</span></td></tr></table>")
    rows = []

    def row(k, v):
        rows.append(f"<tr><td class='k'>{k}</td><td>{v}</td></tr>")

    if ev.deleted:
        row("Status", "<b style='color:#ff453a'>DELETED by the source (likely a false detection)</b>")
    row("Time (local)", html.escape(loc_t))
    row("Time (UTC)", html.escape(utc_t))
    row("Location", f"{p.lat:.4f}°, {p.lon:.4f}°")
    row("Depth", "unknown" if p.depth is None else fmt_distance(p.depth, s.units))
    a = s.alerts
    if a.home_lat is not None and a.home_lon is not None:
        d = haversine_km(a.home_lat, a.home_lon, p.lat, p.lon)
        b = compass(bearing_deg(a.home_lat, a.home_lon, p.lat, p.lon))
        row("From home", f"{fmt_distance(d, s.units)} {b}" + (f" of {html.escape(s.home_name)}" if s.home_name else ""))
    row("Review status", html.escape(p.status) + (" ✓" if p.status == "reviewed" else " (computer-generated, may change)"))
    if ev.alert:
        c = PAGER_COLORS.get(ev.alert, "#888")
        row("PAGER", f"<b style='color:{c}'>{ev.alert.upper()}</b> estimated impact level")
    if ev.tsunami:
        row("Tsunami", "<b style='color:#ff453a'>Flag set</b> — check <a href='https://www.tsunami.gov'>tsunami.gov</a> for official warnings")
    u = ev.solutions.get("USGS")
    if u and u.felt:
        row("Felt reports", f"{u.felt:,} (Did You Feel It?)")
    if u and u.mmi:
        row("Max intensity", f"MMI {u.mmi:.1f}")
    srcs = []
    for src, so in sorted(ev.solutions.items()):
        srcs.append(f"<a href='{html.escape(so.url)}'>{src}</a> "
                    f"<span class='sub'>M{fmt_mag(so.mag)} {html.escape(so.mag_type)} · id {html.escape(so.sid)}"
                    f"{' · ' + html.escape(so.net.upper()) if so.net else ''}</span>")
    row("Sources", "<br>".join(srcs))
    if p.event_type and p.event_type != "earthquake":
        row("Type", html.escape(p.event_type))

    revs = []
    for r in reversed(ev.revisions):
        revs.append(f"<tr><td class='sub' style='white-space:nowrap'>{fmt_time(r.at, s.time_utc, s.clock_24h)}</td>"
                    f"<td>{html.escape(r.source)}</td><td>{html.escape(r.text)}</td></tr>")
    rev_html = (f"<p style='margin:14px 0 4px'><b>Revision history</b> "
                f"<span class='sub'>({ev.revision_count} change{'s' if ev.revision_count != 1 else ''})</span></p>"
                f"<table class='rev' cellspacing=0 width='100%'>{''.join(revs)}</table>")
    links = []
    if u:
        links.append(f"<a href='{html.escape(u.url)}'>USGS event page</a>")
        links.append(f"<a href='{html.escape(u.url)}/shakemap'>ShakeMap</a>")
        links.append(f"<a href='{html.escape(u.url)}/tellus'>Did you feel it?</a>")
    e = ev.solutions.get("EMSC")
    if e:
        links.append(f"<a href='{html.escape(e.url)}'>EMSC details</a>")
    links.append(f"<a href='https://www.google.com/maps/search/?api=1&query={p.lat:.4f},{p.lon:.4f}'>Google Maps</a>")
    return (css + "<div style='margin:8px'>" + badge +
            f"<table style='margin-top:10px'>{''.join(rows)}</table>"
            f"<p style='margin-top:8px'>{' · '.join(links)}</p>" + rev_html + "</div>")
