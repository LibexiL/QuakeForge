package com.libexil.quakeforge.core

import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime

/** Defensive parsers: a malformed record yields null, never an exception. */
object Parse {
    fun isoMs(s: String?): Long? {
        if (s.isNullOrBlank()) return null
        val t = s.trim().replace(' ', 'T')
        return try {
            Instant.parse(t).toEpochMilli()
        } catch (_: Exception) {
            try {
                OffsetDateTime.parse(t).toInstant().toEpochMilli()
            } catch (_: Exception) {
                try {
                    Instant.parse(t + "Z").toEpochMilli()
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    // ---------------------------------------------------------------- USGS
    fun usgsFeature(f: JSONObject): Solution? = try {
        val p = f.optJSONObject("properties") ?: JSONObject()
        val c = f.optJSONObject("geometry")?.optJSONArray("coordinates")
        val sid = f.optString("id", "")
        val time = p.dbl("time")?.toLong()
        if (c == null || c.length() < 2 || sid.isEmpty() || time == null) null
        else {
            val lon = c.optDouble(0); val lat = c.optDouble(1)
            if (lon.isNaN() || lat.isNaN()) null else {
                val depth = if (c.length() > 2) c.optDouble(2).takeIf { !it.isNaN() } else null
                val ids = (p.str("ids") ?: "").split(',').filter { it.isNotBlank() }.toMutableList()
                if (sid !in ids) ids.add(0, sid)
                Solution(
                    source = "USGS", sid = sid, time = time,
                    updated = p.dbl("updated")?.toLong() ?: time,
                    lat = lat, lon = lon, depth = depth, mag = p.dbl("mag"),
                    magType = p.str("magType") ?: "", place = p.str("place") ?: "",
                    status = (p.str("status") ?: "automatic").lowercase(),
                    url = p.str("url") ?: "https://earthquake.usgs.gov/earthquakes/eventpage/$sid",
                    ids = ids, tsunami = (p.int("tsunami") ?: 0) != 0, alert = p.str("alert"),
                    felt = p.int("felt"), mmi = p.dbl("mmi"), sig = p.int("sig"),
                    net = p.str("net") ?: "", eventType = p.str("type") ?: "earthquake",
                )
            }
        }
    } catch (_: Exception) {
        null
    }

    data class UsgsDoc(val solutions: List<Solution>, val generated: Long?)

    fun usgsCollection(text: String): UsgsDoc {
        val doc = JSONObject(text)
        val feats = doc.optJSONArray("features")
        val out = ArrayList<Solution>(feats?.length() ?: 0)
        if (feats != null) for (i in 0 until feats.length()) {
            feats.optJSONObject(i)?.let { usgsFeature(it) }?.let { out.add(it) }
        }
        return UsgsDoc(out, doc.optJSONObject("metadata")?.dbl("generated")?.toLong())
    }

    // ---------------------------------------------------------------- EMSC
    private val QUAKE_TYPES = setOf("ke", "se", "fe", "")
    private val SMALL = setOf("of", "and", "the", "near", "off", "in")

    fun titleRegion(s: String): String = s.lowercase().split(' ').filter { it.isNotEmpty() }
        .mapIndexed { i, w ->
            if (i > 0 && w in SMALL) w
            else w.split('-').joinToString("-") { it.replaceFirstChar { c -> c.uppercaseChar() } }
        }.joinToString(" ")

    fun emscFeature(f: JSONObject): Solution? = try {
        val p = f.optJSONObject("properties") ?: JSONObject()
        val unid = p.str("unid") ?: f.optString("id", "")
        var lat = p.dbl("lat"); var lon = p.dbl("lon")
        val c = f.optJSONObject("geometry")?.optJSONArray("coordinates")
        if ((lat == null || lon == null) && c != null && c.length() >= 2) {
            lon = c.optDouble(0).takeIf { !it.isNaN() }; lat = c.optDouble(1).takeIf { !it.isNaN() }
        }
        val t = isoMs(p.str("time"))
        if (unid.isEmpty() || lat == null || lon == null || t == null) null
        else {
            var depth = p.dbl("depth")
            if (depth == null && c != null && c.length() > 2) depth = c.optDouble(2).takeIf { !it.isNaN() }?.let { kotlin.math.abs(it) }
            val ev = p.str("evtype") ?: ""
            Solution(
                source = "EMSC", sid = unid, time = t, updated = isoMs(p.str("lastupdate")) ?: t,
                lat = lat, lon = lon, depth = depth, mag = p.dbl("mag"),
                magType = p.str("magtype") ?: "", place = titleRegion(p.str("flynn_region") ?: ""),
                status = "automatic", url = "https://www.seismicportal.eu/eventdetails.html?unid=$unid",
                ids = listOf(unid), net = p.str("auth") ?: "",
                eventType = if (ev in QUAKE_TYPES) "earthquake" else ev,
            )
        }
    } catch (_: Exception) {
        null
    }

    fun emscMessage(text: String): Pair<String, Solution?> = try {
        val o = JSONObject(text)
        (o.optString("action", "update")) to (o.optJSONObject("data")?.let { emscFeature(it) })
    } catch (_: Exception) {
        "invalid" to null
    }

    fun emscCollection(text: String): List<Solution> {
        val feats = JSONObject(text).optJSONArray("features") ?: return emptyList()
        val out = ArrayList<Solution>()
        for (i in 0 until feats.length()) feats.optJSONObject(i)?.let { emscFeature(it) }?.let { out.add(it) }
        return out
    }
}
