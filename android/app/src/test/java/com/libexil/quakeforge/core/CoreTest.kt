package com.libexil.quakeforge.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class CoreTest {
    private val now = 1_764_460_800_000L

    private fun usgs(
        id: String, t: Long, mag: Double, lat: Double = 35.0, lon: Double = -118.0, updated: Long? = null,
        ids: String? = null, status: String = "automatic", tsunami: Int = 0,
        place: String = "10 km SSW of Ridgecrest, CA",
    ): Solution = Parse.usgsFeature(JSONObject().apply {
        put("id", id)
        put("properties", JSONObject().apply {
            put("mag", mag); put("place", place); put("time", t); put("updated", updated ?: t)
            put("status", status); put("tsunami", tsunami); put("magType", "ml")
            put("ids", ids ?: ",$id,"); put("type", "earthquake")
        })
        put("geometry", JSONObject().put("coordinates", JSONArray(listOf(lon, lat, 8.0))))
    })!!

    private fun emsc(unid: String, t: Long, mag: Double, lat: Double = 35.05, lon: Double = -118.02, upd: Long? = null): Solution {
        val msg = JSONObject().apply {
            put("action", "create")
            put("data", JSONObject().apply {
                put("id", unid)
                put("geometry", JSONObject().put("coordinates", JSONArray(listOf(lon, lat, -10.0))))
                put("properties", JSONObject().apply {
                    put("unid", unid); put("time", Instant.ofEpochMilli(t).toString())
                    put("lastupdate", Instant.ofEpochMilli(upd ?: t).toString())
                    put("lat", lat); put("lon", lon); put("depth", 10.0); put("mag", mag)
                    put("magtype", "mb"); put("flynn_region", "SOUTHERN CALIFORNIA"); put("evtype", "ke")
                })
            })
        }
        return Parse.emscMessage(msg.toString()).second!!
    }

    @Test fun iso() {
        assertEquals(now, Parse.isoMs("2025-11-30T00:00:00Z"))
        assertEquals(now + 500, Parse.isoMs("2025-11-30T00:00:00.5Z"))
        assertEquals(now, Parse.isoMs("2025-11-30T01:00:00+01:00"))
        assertNull(Parse.isoMs("garbage"))
    }

    @Test fun newThenRevision() {
        val c = Catalog()
        assertEquals("new", c.upsert(usgs("ci1", now, 4.1), now)!!.kind)
        assertNull(c.upsert(usgs("ci1", now, 4.1), now + 1000))
        val ch = c.upsert(usgs("ci1", now, 4.6, updated = now + 60_000), now + 61_000)!!
        assertEquals("revised", ch.kind)
        assertTrue(ch.revisions.any { it.kind == "mag" })
        assertEquals(1, ch.event.revisionCount)
        assertNull(c.upsert(usgs("ci1", now, 4.0, updated = now + 1), now + 62_000))
    }

    @Test fun emscThenUsgsMerge() {
        val c = Catalog()
        val ch = c.upsert(emsc("E1", now + 3000, 4.4), now)!!
        assertEquals("Southern California", ch.event.place)
        val ch2 = c.upsert(usgs("ci2", now, 4.2), now + 1000)!!
        assertEquals(1, c.events.size)
        assertEquals("USGS", ch2.event.pref.source)
        c.upsert(emsc("E1", now + 3000, 4.5, upd = now + 200_000), now + 200_000)
        assertEquals(1, c.events.size)
    }

    @Test fun preferredIdChange() {
        val c = Catalog()
        c.upsert(usgs("ak1", now, 5.0), now)
        c.upsert(usgs("us9", now, 5.3, updated = now + 5, ids = ",ak1,us9,"), now + 10)
        assertEquals(1, c.events.size)
    }

    @Test fun reconcileDeletes() {
        val c = Catalog()
        val t = now - 6 * HOUR
        c.upsert(usgs("us1", t, 3.0), t + MINUTE)
        assertTrue(c.reconcileUsgs(emptySet(), now - DAY, now, now).isEmpty())
        val out = c.reconcileUsgs(emptySet(), now - DAY, now + MINUTE, now + MINUTE)
        assertEquals("deleted", out.single().kind)
        assertFalse(c.upsert(usgs("us1", t, 3.0, updated = t + HOUR), now)!!.event.deleted)
    }

    @Test fun deleteWithOtherSource() {
        val c = Catalog()
        c.upsert(emsc("E1", now, 4.0), now)
        c.upsert(usgs("us1", now, 4.1), now)
        val ch = c.upsert(usgs("us1", now, 4.1, status = "deleted", updated = now + 9), now + 9)!!
        assertFalse(ch.event.deleted)
        assertNull(c.upsert(usgs("us1", now, 4.1, status = "deleted", updated = now + 99), now + 99))
        assertFalse(ch.event.deleted)
    }

    @Test fun persistence() {
        val c = Catalog()
        c.upsert(usgs("us1", now, 5.0), now)
        val c2 = Catalog()
        c2.load(JSONObject(c.toJson().toString()))
        assertNull(c2.upsert(usgs("us1", now, 5.0), now))
    }

    @Test fun alerts() {
        val eng = AlertEngine(AlertRules(globalMin = 5.0, localEnabled = true, homeLat = 35.6, homeLon = -117.7,
            localRadiusKm = 200.0, localMin = 2.5))
        val c = Catalog()
        var al = eng.evaluate(listOf(c.upsert(usgs("ci1", now, 3.0), now)!!), now + 30_000, 600)
        assertEquals(1, al.size)
        assertTrue(eng.evaluate(listOf(c.upsert(usgs("ci1", now, 3.1, updated = now + 9), now)!!), now, 600).isEmpty())
        al = eng.evaluate(listOf(c.upsert(usgs("ci1", now, 3.6, updated = now + 19), now)!!), now, 600)
        assertTrue(al.single().isRevision)
        assertTrue(eng.evaluate(listOf(c.upsert(usgs("us2", now, 4.0, lat = -20.0, lon = 170.0), now)!!), now, 600).isEmpty())
        al = eng.evaluate(listOf(c.upsert(usgs("us3", now + 5, 6.1, lat = 10.0, lon = 10.0), now)!!), now, 600)
        assertEquals(Tier.STRONG, al.single().tier)
    }

    @Test fun oldAndTsunami() {
        val eng = AlertEngine(AlertRules())
        val c = Catalog()
        assertTrue(eng.evaluate(listOf(c.upsert(usgs("old", now - HOUR, 6.0), now)!!), now, 0).isEmpty())
        val al = eng.evaluate(listOf(c.upsert(usgs("t1", now, 4.5, tsunami = 1, lat = 0.0, lon = 0.0), now)!!), now, 0)
        assertTrue(al.single().speak.contains("tsunami"))
    }

    @Test fun quiet() {
        val r = AlertRules(quietEnabled = true)
        assertTrue(inQuietHours(r, 23 * 60)); assertTrue(inQuietHours(r, 180)); assertFalse(inQuietHours(r, 720))
    }

    @Test fun spoken() {
        assertEquals("10 kilometers south-southwest of Ridgecrest, CA", spokenPlace("10 km SSW of Ridgecrest, CA"))
    }

    @Test fun badRecords() {
        assertNull(Parse.usgsFeature(JSONObject().put("bad", true)))
        assertNotNull(Parse.usgsCollection("{\"features\":[{\"x\":1}]}"))
    }

    @Test fun track() {
        val r = TrackRules(minMag = 4.5)
        val c = Catalog()
        val small = c.upsert(usgs("s1", now, 3.0), now)!!
        val big = c.upsert(usgs("b1", now, 5.0, lat = 0.0, lon = 0.0), now)!!
        val bigger = c.upsert(usgs("b2", now, 6.0, lat = 10.0, lon = 10.0), now)!!
        val old = c.upsert(usgs("o1", now - HOUR, 7.0, lat = 20.0, lon = 20.0), now)!!
        assertEquals("USGS:b2", pickTrackTarget(listOf(small, big, bigger, old), r, now, emptySet())!!.event.key)
        val already = setOf("USGS:b2", "USGS:b1")
        assertNull(pickTrackTarget(listOf(bigger), r, now, already))
        val rv = c.upsert(usgs("b2", now, 6.6, lat = 10.0, lon = 10.0, updated = now + 9), now + 9)!!
        assertEquals("USGS:b2", pickTrackTarget(listOf(rv), r, now, already)!!.event.key)
        val up = c.upsert(usgs("s1", now, 4.8, updated = now + 7), now + 7)!!
        assertEquals("USGS:s1", pickTrackTarget(listOf(up), r, now, already)!!.event.key)
        assertNull(pickTrackTarget(listOf(big), TrackRules(enabled = false), now, emptySet()))
    }
}
