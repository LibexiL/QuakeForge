import json

from quakeforge.core.alerts import AlertEngine, AlertRules, in_quiet_hours, spoken_place
from quakeforge.core.merge import Catalog, DAY, HOUR, MINUTE
from quakeforge.core.parse import (parse_emsc_message, parse_iso_ms, parse_usgs_collection,
                                   parse_usgs_feature)

NOW = 1_764_460_800_000  # 2025-11-30T00:00:00Z


def usgs(id_, t, mag, lat=35.0, lon=-118.0, depth=8.0, updated=None, ids=None, status="automatic",
         tsunami=0, alert=None, place="10 km SSW of Ridgecrest, CA", typ="earthquake"):
    return {
        "type": "Feature", "id": id_,
        "properties": {"mag": mag, "place": place, "time": t, "updated": updated or t,
                       "status": status, "tsunami": tsunami, "alert": alert, "magType": "ml",
                       "ids": ids or f",{id_},", "net": id_[:2], "type": typ,
                       "url": f"https://earthquake.usgs.gov/earthquakes/eventpage/{id_}"},
        "geometry": {"type": "Point", "coordinates": [lon, lat, depth]},
    }


def emsc(unid, iso, mag, lat=35.05, lon=-118.02, depth=10.0, lastupdate=None, action="create"):
    return {"action": action, "data": {
        "type": "Feature", "id": unid,
        "geometry": {"type": "Point", "coordinates": [lon, lat, -depth]},
        "properties": {"unid": unid, "time": iso, "lastupdate": lastupdate or iso, "lat": lat,
                       "lon": lon, "depth": depth, "mag": mag, "magtype": "mb",
                       "flynn_region": "SOUTHERN CALIFORNIA", "evtype": "ke", "auth": "EMSC"}}}


def iso(ms):
    from datetime import datetime, timezone
    return datetime.fromtimestamp(ms / 1000, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-5] + "Z"


def test_iso():
    assert parse_iso_ms("2025-11-30T00:00:00Z") == NOW
    assert parse_iso_ms("2025-11-30T00:00:00.5Z") == NOW + 500
    assert parse_iso_ms("2025-11-30T01:00:00+01:00") == NOW
    assert parse_iso_ms("garbage") is None


def test_parse_bad_records_are_skipped():
    doc = {"metadata": {"generated": NOW},
           "features": [usgs("us1", NOW, 4.0), {"bad": True}, {"geometry": {"coordinates": []}}]}
    sols, gen = parse_usgs_collection(doc)
    assert len(sols) == 1 and gen == NOW


def test_new_then_revision():
    c = Catalog()
    ch = c.upsert(parse_usgs_feature(usgs("ci1", NOW, 4.1)), NOW)
    assert ch.kind == "new"
    # identical re-fetch is a no-op
    assert c.upsert(parse_usgs_feature(usgs("ci1", NOW, 4.1)), NOW + 1000) is None
    ch = c.upsert(parse_usgs_feature(usgs("ci1", NOW, 4.6, updated=NOW + 60_000)), NOW + 61_000)
    assert ch.kind == "revised"
    assert any(r.kind == "mag" for r in ch.revisions)
    assert ch.event.mag == 4.6 and ch.event.revision_count == 1
    # a stale update is ignored
    assert c.upsert(parse_usgs_feature(usgs("ci1", NOW, 4.0, updated=NOW + 1)), NOW + 62_000) is None


def test_usgs_preferred_id_change_keeps_same_event():
    c = Catalog()
    c.upsert(parse_usgs_feature(usgs("ak1", NOW, 5.0)), NOW)
    ch = c.upsert(parse_usgs_feature(usgs("us9", NOW, 5.3, updated=NOW + 5, ids=",ak1,us9,")), NOW + 10)
    assert len(c.events) == 1 and ch.kind == "revised"


def test_emsc_first_then_usgs_associates():
    c = Catalog()
    a, s = parse_emsc_message(emsc("2025A", iso(NOW + 3000), 4.4))
    ch = c.upsert(s, NOW + 60_000)
    assert ch.kind == "new" and ch.event.pref.source == "EMSC"
    assert ch.event.place == "Southern California"
    ch = c.upsert(parse_usgs_feature(usgs("ci2", NOW, 4.2)), NOW + 120_000)
    assert len(c.events) == 1
    assert ch.event.pref.source == "USGS"
    assert any(r.kind == "source" for r in ch.revisions)
    # later EMSC update goes to same event
    a, s = parse_emsc_message(emsc("2025A", iso(NOW + 3000), 4.5, lastupdate=iso(NOW + 200_000),
                                   action="update"))
    c.upsert(s, NOW + 200_000)
    assert len(c.events) == 1


def test_far_events_do_not_associate():
    c = Catalog()
    c.upsert(parse_usgs_feature(usgs("us1", NOW, 5.0, lat=35, lon=-118)), NOW)
    _, s = parse_emsc_message(emsc("X", iso(NOW + 2000), 5.0, lat=-20, lon=170))
    c.upsert(s, NOW)
    assert len(c.events) == 2


def test_reconcile_deletes_after_two_misses():
    c = Catalog()
    t = NOW - 6 * HOUR
    c.upsert(parse_usgs_feature(usgs("us1", t, 3.0)), t + MINUTE)
    assert c.reconcile_usgs(set(), NOW - DAY, NOW, NOW) == []
    out = c.reconcile_usgs(set(), NOW - DAY, NOW + MINUTE, NOW + MINUTE)
    assert len(out) == 1 and out[0].kind == "deleted" and out[0].event.deleted
    # comes back -> reinstated
    ch = c.upsert(parse_usgs_feature(usgs("us1", t, 3.0, updated=t + HOUR)), NOW + 2 * MINUTE)
    assert not ch.event.deleted


def test_usgs_delete_status_with_other_source_keeps_event():
    c = Catalog()
    _, s = parse_emsc_message(emsc("E1", iso(NOW), 4.0))
    c.upsert(s, NOW)
    c.upsert(parse_usgs_feature(usgs("us1", NOW, 4.1)), NOW)
    ch = c.upsert(parse_usgs_feature(usgs("us1", NOW, 4.1, status="deleted", updated=NOW + 9)), NOW + 9)
    assert ch.kind == "revised" and not ch.event.deleted and ch.event.pref.source == "EMSC"
    # second delete for the same id must not wipe the EMSC event
    assert c.upsert(parse_usgs_feature(usgs("us1", NOW, 4.1, status="deleted", updated=NOW + 99)),
                    NOW + 99) is None
    assert not ch.event.deleted


def test_persistence_roundtrip():
    c = Catalog()
    c.upsert(parse_usgs_feature(usgs("us1", NOW, 5.0)), NOW)
    d = json.loads(json.dumps(c.to_dict()))
    c2 = Catalog()
    c2.load_dict(d)
    assert c2.upsert(parse_usgs_feature(usgs("us1", NOW, 5.0)), NOW) is None


def test_prune():
    c = Catalog(retention_ms=DAY)
    c.upsert(parse_usgs_feature(usgs("old", NOW - 2 * DAY, 3.0)), NOW)
    c.upsert(parse_usgs_feature(usgs("new", NOW, 3.0, lat=0, lon=0)), NOW)
    assert c.prune(NOW) == ["USGS:old"]
    assert len(c.events) == 1


def test_alerts_global_local_and_revisions():
    rules = AlertRules(global_min=5.0, local_enabled=True, home_lat=35.6, home_lon=-117.7,
                       local_radius_km=200, local_min=2.5)
    eng = AlertEngine(rules)
    c = Catalog()
    ch = [c.upsert(parse_usgs_feature(usgs("ci1", NOW, 3.0)), NOW)]
    al = eng.evaluate(ch, NOW + 30_000, 600)
    assert len(al) == 1 and "within" in al[0].reason
    # small revision -> no re-alert
    ch = [c.upsert(parse_usgs_feature(usgs("ci1", NOW, 3.1, updated=NOW + 9)), NOW + 9)]
    assert eng.evaluate(ch, NOW + 60_000, 600) == []
    # big revision -> re-alert
    ch = [c.upsert(parse_usgs_feature(usgs("ci1", NOW, 3.6, updated=NOW + 19)), NOW + 19)]
    al = eng.evaluate(ch, NOW + 60_000, 600)
    assert len(al) == 1 and al[0].is_revision and "Revised" in al[0].title
    # far small quake: ignored; far big quake: alert
    ch = [c.upsert(parse_usgs_feature(usgs("us2", NOW, 4.0, lat=-20, lon=170)), NOW)]
    assert eng.evaluate(ch, NOW, 600) == []
    ch = [c.upsert(parse_usgs_feature(usgs("us3", NOW + 5, 6.1, lat=10, lon=10)), NOW)]
    al = eng.evaluate(ch, NOW, 600)
    assert len(al) == 1 and al[0].tier == "strong"


def test_alerts_old_events_and_tsunami():
    eng = AlertEngine(AlertRules(global_min=5.0, max_age_min=30))
    c = Catalog()
    ch = [c.upsert(parse_usgs_feature(usgs("old", NOW - HOUR, 6.0)), NOW)]
    assert eng.evaluate(ch, NOW, 0) == []
    ch = [c.upsert(parse_usgs_feature(usgs("t1", NOW, 4.5, tsunami=1, lat=0, lon=0)), NOW)]
    al = eng.evaluate(ch, NOW, 0)
    assert len(al) == 1 and "tsunami" in al[0].speak.lower()


def test_quiet_hours():
    r = AlertRules(quiet_enabled=True, quiet_start="22:00", quiet_end="07:00")
    assert in_quiet_hours(r, 23 * 60) and in_quiet_hours(r, 3 * 60)
    assert not in_quiet_hours(r, 12 * 60)
    eng = AlertEngine(r)
    c = Catalog()
    ch = [c.upsert(parse_usgs_feature(usgs("q1", NOW, 5.2)), NOW)]
    assert eng.evaluate(ch, NOW, 23 * 60)[0].quiet
    ch = [c.upsert(parse_usgs_feature(usgs("q2", NOW, 6.5, lat=0, lon=0)), NOW)]
    assert not eng.evaluate(ch, NOW, 23 * 60)[0].quiet


def test_spoken_place():
    assert spoken_place("10 km SSW of Ridgecrest, CA") == "10 kilometers south-southwest of Ridgecrest, CA"
    assert spoken_place("Fiji region") == "Fiji region"


def test_disabled_alerts_do_not_backlog():
    r = AlertRules(enabled=False)
    eng = AlertEngine(r)
    c = Catalog()
    ch = [c.upsert(parse_usgs_feature(usgs("b1", NOW, 6.0)), NOW)]
    assert eng.evaluate(ch, NOW, 0) == []
    r.enabled = True
    ch2 = [c.upsert(parse_usgs_feature(usgs("b1", NOW, 6.05, updated=NOW + 1)), NOW + 1)]
    assert eng.evaluate(ch2, NOW, 0) == []


def test_bulk_week_load_is_fast():
    import random
    import time
    random.seed(1)
    feats = [usgs(f"us{i}", NOW - random.randint(0, 7 * DAY), round(random.uniform(0, 6), 1),
                  lat=random.uniform(-60, 60), lon=random.uniform(-180, 180)) for i in range(3000)]
    sols, _ = parse_usgs_collection({"features": feats})
    c = Catalog()
    t0 = time.perf_counter()
    c.upsert_many(sols, NOW)
    assert time.perf_counter() - t0 < 2.0
    assert len(c.events) == 3000


def test_track():
    from quakeforge.core.track import TrackRules, pick_track_target
    r = TrackRules(min_mag=4.5)
    c = Catalog()
    small = c.upsert(parse_usgs_feature(usgs("s1", NOW, 3.0)), NOW)
    big = c.upsert(parse_usgs_feature(usgs("b1", NOW, 5.0, lat=0, lon=0)), NOW)
    bigger = c.upsert(parse_usgs_feature(usgs("b2", NOW, 6.0, lat=10, lon=10)), NOW)
    old = c.upsert(parse_usgs_feature(usgs("o1", NOW - HOUR, 7.0, lat=20, lon=20)), NOW)
    t = pick_track_target([small, big, bigger, old], r, NOW, set())
    assert t.event.key == "USGS:b2"
    # already tracked -> ignored; small revision -> ignored; big revision -> re-track
    already = {"USGS:b2", "USGS:b1"}
    assert pick_track_target([bigger], r, NOW, already) is None
    rv = c.upsert(parse_usgs_feature(usgs("b2", NOW, 6.1, lat=10, lon=10, updated=NOW + 5)), NOW + 5)
    assert pick_track_target([rv], r, NOW, already) is None
    rv = c.upsert(parse_usgs_feature(usgs("b2", NOW, 6.6, lat=10, lon=10, updated=NOW + 9)), NOW + 9)
    assert pick_track_target([rv], r, NOW, already).event.key == "USGS:b2"
    # revised up across the minimum -> tracked
    up = c.upsert(parse_usgs_feature(usgs("s1", NOW, 4.8, updated=NOW + 7)), NOW + 7)
    assert pick_track_target([up], r, NOW, already).event.key == "USGS:s1"
    # near-home only
    rn = TrackRules(min_mag=4.5, near_only=True, home_lat=35.0, home_lon=-118.0, radius_km=100)
    assert pick_track_target([big, bigger], rn, NOW, set()) is None
    assert pick_track_target([up], rn, NOW, set()).event.key == "USGS:s1"
    assert pick_track_target([big], TrackRules(enabled=False), NOW, set()) is None
