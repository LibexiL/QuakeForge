"""Measures how quickly each public earthquake source reports new quakes.

Polls/streams every source for DURATION seconds and records when each source
first reports each quake. Quakes from different sources are matched by origin
time (±90 s) and distance (≤ 300 km). Prints a table of reporting delays
(first-seen minus origin time) per source.
"""
import asyncio
import json
import math
import os
import ssl
import time
import urllib.request
from datetime import datetime, timezone

import websockets

DURATION = int(os.environ.get("DURATION", "1800"))
UA = {"User-Agent": "QuakeForge-latency-probe (+https://github.com/LibexiL/QuakeForge)"}
START = time.time()
seen = {}          # (source, id) -> record
headers_noted = set()


def iso(ts):
    return datetime.fromtimestamp(ts, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S")


def parse_time(s):
    s = s.strip().replace(" ", "T").rstrip("Z")
    if "." in s:
        a, b = s.split(".", 1)
        s = a + "." + (b + "000000")[:6]
    else:
        s += ".000000"
    return datetime.strptime(s, "%Y-%m-%dT%H:%M:%S.%f").replace(tzinfo=timezone.utc).timestamp()


def note(source, eid, origin, lat, lon, mag, place=""):
    k = (source, str(eid))
    if k in seen:
        return
    seen[k] = dict(source=source, id=str(eid), origin=origin, lat=lat, lon=lon, mag=mag, place=place, seen=time.time())


def fetch(url, label):
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=25, context=ssl.create_default_context()) as r:
        if label not in headers_noted:
            headers_noted.add(label)
            print(f"[{label}] HTTP {r.status} cache-control={r.headers.get('Cache-Control')} age={r.headers.get('Age')} "
                  f"last-modified={r.headers.get('Last-Modified')}", flush=True)
        return r.status, r.read()


async def poll(label, every, fn):
    while time.time() - START < DURATION:
        t0 = time.time()
        try:
            await asyncio.to_thread(fn)
        except Exception as e:  # noqa: BLE001
            print(f"[{label}] error: {e}", flush=True)
        await asyncio.sleep(max(1, every - (time.time() - t0)))


def usgs_live():
    st, body = fetch("https://earthquake.usgs.gov/fdsnws/event/1/query?format=geojson&orderby=time&limit=500"
                     f"&updatedafter={iso(time.time() - 600)}", "usgs-live")
    if st == 204 or not body:
        return
    for f in json.loads(body)["features"]:
        p, c = f["properties"], f["geometry"]["coordinates"]
        note("USGS live", f["id"], p["time"] / 1000, c[1], c[0], p.get("mag"), p.get("place") or "")


def usgs_feed():
    st, body = fetch("https://earthquake.usgs.gov/earthquakes/feed/v1.0/summary/all_hour.geojson", "usgs-feed")
    for f in json.loads(body)["features"]:
        p, c = f["properties"], f["geometry"]["coordinates"]
        note("USGS feed", f["id"], p["time"] / 1000, c[1], c[0], p.get("mag"), p.get("place") or "")


def fdsn_text(label, base):
    def run():
        st, body = fetch(f"{base}?format=text&orderby=time&starttime={iso(time.time() - 3600)}", label)
        if st == 204:
            return
        for line in body.decode("utf-8", "replace").splitlines():
            if not line or line.startswith("#"):
                continue
            c = line.split("|")
            try:
                note(label, c[0], parse_time(c[1]), float(c[2]), float(c[3]), float(c[10]) if c[10] else None,
                     c[12] if len(c) > 12 else "")
            except (ValueError, IndexError):
                continue
    return run


def jma():
    st, body = fetch("https://www.jma.go.jp/bosai/quake/data/list.json", "jma")
    for e in json.loads(body)[:30]:
        import re
        m = re.match(r"([+-]\d+(?:\.\d+)?)([+-]\d+(?:\.\d+)?)", e.get("cod") or "")   # ISO 6709, e.g. +35.6+139.7-10000/
        if not m:
            continue
        lat, lon = float(m.group(1)), float(m.group(2))
        try:
            origin = datetime.fromisoformat(e["at"]).timestamp()
            mag = float(e["mag"]) if e.get("mag") not in (None, "", "Ｍ不明") else None
        except (ValueError, KeyError):
            continue
        note("JMA", e.get("eid") or e.get("json"), origin, lat, lon, mag, e.get("en_anm") or e.get("anm") or "Japan")


def afad():
    url = ("https://deprem.afad.gov.tr/apiv2/event/filter?start=" + iso(time.time() - 3600) +
           "&end=" + iso(time.time() + 60) + "&orderby=timedesc&limit=100&format=json")
    st, body = fetch(url, "afad")
    for e in json.loads(body):
        try:
            note("AFAD", e["eventID"], parse_time(e["date"]), float(e["latitude"]), float(e["longitude"]),
                 float(e["magnitude"]), e.get("location") or "Türkiye")
        except (ValueError, KeyError):
            continue


async def emsc_ws():
    while time.time() - START < DURATION:
        try:
            async with websockets.connect("wss://www.seismicportal.eu/standing_order/websocket", ping_interval=25) as ws:
                print("[emsc-ws] connected", flush=True)
                while time.time() - START < DURATION:
                    try:
                        msg = await asyncio.wait_for(ws.recv(), timeout=30)
                    except asyncio.TimeoutError:
                        continue
                    d = json.loads(msg)["data"]
                    p = d["properties"]
                    note("EMSC push", p.get("unid") or d.get("id"), parse_time(p["time"]), p["lat"], p["lon"],
                         p.get("mag"), p.get("flynn_region") or "")
        except Exception as e:  # noqa: BLE001
            print(f"[emsc-ws] error: {e}; reconnecting", flush=True)
            await asyncio.sleep(3)


def dist(a, b):
    p1, p2 = math.radians(a["lat"]), math.radians(b["lat"])
    dl = math.radians(b["lon"] - a["lon"])
    x = math.sin((p2 - p1) / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 12742 * math.asin(min(1, math.sqrt(x)))


def report():
    recs = sorted(seen.values(), key=lambda r: r["origin"])
    clusters = []
    for r in recs:
        for c in clusters:
            ref = c[0]
            if abs(ref["origin"] - r["origin"]) <= 90 and dist(ref, r) <= 300 and not any(x["source"] == r["source"] for x in c):
                c.append(r)
                break
        else:
            clusters.append([r])
    sources = ["EMSC push", "USGS live", "USGS feed", "GFZ", "INGV", "JMA", "AFAD"]
    # only quakes that happened after the probe started, so every source had a fair chance
    fair = [c for c in clusters if min(x["origin"] for x in c) >= START + 30]
    print(f"\n==== {len(fair)} quakes that happened during the {DURATION // 60}-minute probe ====")
    print("origin(UTC)  mag  " + "  ".join(f"{s:>10}" for s in sources) + "  place")
    per = {s: [] for s in sources}
    for c in fair:
        o = min(x["origin"] for x in c)
        mags = [x["mag"] for x in c if x["mag"] is not None]
        row = []
        for s in sources:
            x = next((x for x in c if x["source"] == s), None)
            if x:
                d = (x["seen"] - x["origin"]) / 60
                per[s].append(d)
                row.append(f"{d:9.1f}m")
            else:
                row.append(f"{'-':>10}")
        place = next((x["place"] for x in c if x["place"]), "")[:40]
        print(f"{datetime.fromtimestamp(o, timezone.utc):%H:%M:%S}  {max(mags) if mags else 0:3.1f}  " + "  ".join(row) + f"  {place}")
    print("\n==== reporting delay per source (minutes after the quake) ====")
    for s in sources:
        v = sorted(per[s])
        if v:
            print(f"{s:>10}: {len(v):3d} quakes  median {v[len(v)//2]:5.1f}  fastest {v[0]:5.1f}  slowest {v[-1]:5.1f}")
        else:
            print(f"{s:>10}:   0 quakes")
    # which source was first, per quake (only quakes seen by 2+ sources)
    firsts = {}
    for c in fair:
        if len(c) > 1:
            w = min(c, key=lambda x: x["seen"])["source"]
            firsts[w] = firsts.get(w, 0) + 1
    print("\n==== first to report (quakes seen by 2+ sources) ====")
    for s, n in sorted(firsts.items(), key=lambda kv: -kv[1]):
        print(f"{s:>10}: {n}")


async def main():
    tasks = [
        poll("USGS live", 5, usgs_live),
        poll("USGS feed", 5, usgs_feed),
        poll("GFZ", 15, fdsn_text("GFZ", "https://geofon.gfz.de/fdsnws/event/1/query")),
        poll("INGV", 15, fdsn_text("INGV", "https://webservices.ingv.it/fdsnws/event/1/query")),
        poll("JMA", 15, jma),
        poll("AFAD", 15, afad),
        emsc_ws(),
    ]
    async def ticker():
        while time.time() - START < DURATION:
            await asyncio.sleep(300)
            print(f"... {int(time.time() - START) // 60} min, {len(seen)} reports so far", flush=True)
    await asyncio.gather(*tasks, ticker())
    report()

asyncio.run(main())
