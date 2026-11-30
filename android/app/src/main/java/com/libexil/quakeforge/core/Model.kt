package com.libexil.quakeforge.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** One data source's solution for an earthquake. */
data class Solution(
    val source: String,          // "USGS" | "EMSC"
    val sid: String,
    val time: Long,              // origin time, epoch ms UTC
    val updated: Long,
    val lat: Double,
    val lon: Double,
    val depth: Double?,          // km
    val mag: Double?,
    val magType: String = "",
    val place: String = "",
    val status: String = "automatic",
    val url: String = "",
    val ids: List<String> = emptyList(),
    val tsunami: Boolean = false,
    val alert: String? = null,   // PAGER: green/yellow/orange/red
    val felt: Int? = null,
    val mmi: Double? = null,
    val sig: Int? = null,
    val net: String = "",
    val eventType: String = "earthquake",
) {
    fun allIds(): List<String> {
        val out = mutableListOf("$source:$sid")
        for (i in ids) {
            val k = "$source:$i"
            if (k !in out) out.add(k)
        }
        return out
    }

    /** Values that matter for change detection. */
    fun sameValues(o: Solution): Boolean =
        time == o.time && lat == o.lat && lon == o.lon && depth == o.depth && mag == o.mag &&
            magType == o.magType && status == o.status && tsunami == o.tsunami &&
            alert == o.alert && felt == o.felt && place == o.place && sid == o.sid

    fun toJson(): JSONObject = JSONObject().apply {
        put("source", source); put("sid", sid); put("time", time); put("updated", updated)
        put("lat", lat); put("lon", lon); put("depth", depth ?: JSONObject.NULL)
        put("mag", mag ?: JSONObject.NULL); put("magType", magType); put("place", place)
        put("status", status); put("url", url); put("ids", JSONArray(ids))
        put("tsunami", tsunami); put("alert", alert ?: JSONObject.NULL)
        put("felt", felt ?: JSONObject.NULL); put("mmi", mmi ?: JSONObject.NULL)
        put("sig", sig ?: JSONObject.NULL); put("net", net); put("eventType", eventType)
    }

    companion object {
        fun fromJson(o: JSONObject): Solution {
            val idsArr = o.optJSONArray("ids")
            val ids = if (idsArr == null) emptyList() else List(idsArr.length()) { idsArr.getString(it) }
            return Solution(
                source = o.getString("source"), sid = o.getString("sid"),
                time = o.getLong("time"), updated = o.optLong("updated", o.getLong("time")),
                lat = o.getDouble("lat"), lon = o.getDouble("lon"),
                depth = o.dbl("depth"), mag = o.dbl("mag"),
                magType = o.optString("magType", ""), place = o.optString("place", ""),
                status = o.optString("status", "automatic"), url = o.optString("url", ""),
                ids = ids, tsunami = o.optBoolean("tsunami", false), alert = o.str("alert"),
                felt = o.int("felt"), mmi = o.dbl("mmi"), sig = o.int("sig"),
                net = o.optString("net", ""), eventType = o.optString("eventType", "earthquake"),
            )
        }
    }
}

data class Revision(
    val at: Long,
    val source: String,
    val kind: String,      // new | mag | location | depth | status | source | alert | deleted
    val text: String,
    val oldMag: Double? = null,
    val newMag: Double? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("at", at); put("source", source); put("kind", kind); put("text", text)
        put("oldMag", oldMag ?: JSONObject.NULL); put("newMag", newMag ?: JSONObject.NULL)
    }

    companion object {
        fun fromJson(o: JSONObject) = Revision(
            o.getLong("at"), o.optString("source"), o.optString("kind"), o.optString("text"),
            o.dbl("oldMag"), o.dbl("newMag"),
        )
    }
}

private val SOURCE_PRIORITY = mapOf("USGS" to 0, "EMSC" to 1)
const val MAX_REVISIONS = 50

/** One physical earthquake, merged from every source that reported it. */
class Event(val key: String, val firstSeen: Long) {
    val solutions = LinkedHashMap<String, Solution>()
    val revisions = ArrayList<Revision>()
    var deleted = false

    val pref: Solution get() = solutions.values.minBy { SOURCE_PRIORITY[it.source] ?: 9 }
    val mag: Double? get() = pref.mag
    val time: Long get() = pref.time
    val lat: Double get() = pref.lat
    val lon: Double get() = pref.lon
    val depth: Double? get() = pref.depth
    val place: String
        get() = solutions.values.sortedBy { SOURCE_PRIORITY[it.source] ?: 9 }
            .firstOrNull { it.place.isNotBlank() }?.place ?: "Unknown location"
    val tier: Tier get() = Tier.of(mag)
    val revisionCount: Int get() = revisions.count { it.kind != "new" }
    val lastChange: Long get() = revisions.lastOrNull()?.at ?: firstSeen
    val tsunami: Boolean get() = solutions.values.any { it.tsunami }
    val alert: String? get() = solutions["USGS"]?.alert

    fun addRevision(r: Revision) {
        revisions.add(r)
        if (revisions.size > MAX_REVISIONS) {
            val keep = ArrayList<Revision>()
            keep.add(revisions.first())
            keep.addAll(revisions.takeLast(MAX_REVISIONS - 1))
            revisions.clear(); revisions.addAll(keep)
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key); put("firstSeen", firstSeen); put("deleted", deleted)
        put("solutions", JSONObject().apply { solutions.forEach { (k, v) -> put(k, v.toJson()) } })
        put("revisions", JSONArray().apply { revisions.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): Event {
            val e = Event(o.getString("key"), o.optLong("firstSeen", 0))
            e.deleted = o.optBoolean("deleted", false)
            val sols = o.optJSONObject("solutions")
            sols?.keys()?.forEach { k -> e.solutions[k] = Solution.fromJson(sols.getJSONObject(k)) }
            val revs = o.optJSONArray("revisions")
            if (revs != null) for (i in 0 until revs.length()) e.revisions.add(Revision.fromJson(revs.getJSONObject(i)))
            return e
        }
    }
}

enum class Tier(val label: String) {
    MINOR("Minor (< 4.0)"), LIGHT("Light (4.0 – 4.9)"), MODERATE("Moderate (5.0 – 5.9)"),
    STRONG("Strong (6.0 – 6.9)"), MAJOR("Major (7.0+)");

    companion object {
        fun of(m: Double?): Tier = when {
            m == null || m < 4.0 -> MINOR
            m < 5.0 -> LIGHT
            m < 6.0 -> MODERATE
            m < 7.0 -> STRONG
            else -> MAJOR
        }

        fun parse(s: String?): Tier = entries.firstOrNull { it.name.equals(s, true) } ?: MINOR
    }
}

fun fmtMag(m: Double?): String = if (m == null) "?" else String.format(java.util.Locale.US, "%.1f", m)

internal fun JSONObject.dbl(k: String): Double? =
    if (!has(k) || isNull(k)) null else optDouble(k).takeIf { !it.isNaN() }

internal fun JSONObject.int(k: String): Int? = dbl(k)?.toInt()

internal fun JSONObject.str(k: String): String? =
    if (!has(k) || isNull(k)) null else optString(k).takeIf { it.isNotEmpty() && it != "null" }

internal fun near(a: Double, b: Double, eps: Double) = abs(a - b) < eps
