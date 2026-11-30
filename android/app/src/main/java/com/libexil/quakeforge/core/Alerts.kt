package com.libexil.quakeforge.core

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

val PAGER_LEVELS = listOf("green", "yellow", "orange", "red")

data class AlertRules(
    val enabled: Boolean = true,
    val globalMin: Double = 5.0,
    val localEnabled: Boolean = false,
    val homeLat: Double? = null,
    val homeLon: Double? = null,
    val localRadiusKm: Double = 300.0,
    val localMin: Double = 2.5,
    val maxAgeMin: Int = 30,
    val notifyRevisions: Boolean = true,
    val revisionDelta: Double = 0.3,
    val tsunamiAlways: Boolean = true,
    val pagerMin: String = "yellow",
    val quietEnabled: Boolean = false,
    val quietStart: Int = 22 * 60,     // minute of day
    val quietEnd: Int = 7 * 60,
    val quietOverrideMag: Double = 6.0,
    val earthquakesOnly: Boolean = true,
    val units: String = "km",
) {
    val hasHome: Boolean get() = homeLat != null && homeLon != null
}

data class Alert(
    val key: String,
    val title: String,
    val body: String,
    val speak: String,
    val tier: Tier,
    val mag: Double?,
    val reason: String,
    val isRevision: Boolean,
    val quiet: Boolean,
)

fun inQuietHours(r: AlertRules, minuteOfDay: Int): Boolean {
    if (!r.quietEnabled || r.quietStart == r.quietEnd) return false
    return if (r.quietStart < r.quietEnd) minuteOfDay >= r.quietStart && minuteOfDay < r.quietEnd
    else minuteOfDay >= r.quietStart || minuteOfDay < r.quietEnd
}

private val DIR_WORDS = mapOf(
    "N" to "north", "S" to "south", "E" to "east", "W" to "west",
    "NE" to "northeast", "NW" to "northwest", "SE" to "southeast", "SW" to "southwest",
    "NNE" to "north-northeast", "ENE" to "east-northeast", "ESE" to "east-southeast",
    "SSE" to "south-southeast", "SSW" to "south-southwest", "WSW" to "west-southwest",
    "WNW" to "west-northwest", "NNW" to "north-northwest",
)
private val PLACE_RE = Regex("^(\\d+(?:\\.\\d+)?)\\s*km\\s+([NSEW]{1,3})\\s+of\\s+(.*)$")

fun spokenPlace(place: String, units: String = "km"): String {
    val m = PLACE_RE.matchEntire(place.trim()) ?: return place
    val (dist, dir, rest) = m.destructured
    var v = dist.toDouble()
    var unit = "kilometers"
    if (units == "mi") { v /= Geo.KM_PER_MI; unit = "miles" }
    val n = v.roundToInt()
    if (n == 1) unit = unit.dropLast(1)
    return "$n $unit ${DIR_WORDS[dir] ?: dir} of $rest"
}

fun agoText(ms: Long): String {
    val s = maxOf(0L, ms / 1000)
    return when {
        s < 60 -> "${s}s ago"
        s < 3600 -> "${s / 60} min ago"
        s < 86400 -> "${s / 3600} h ${s % 3600 / 60} min ago"
        else -> "${s / 86400} d ago"
    }
}

class AlertEngine(var rules: AlertRules) {
    data class Seen(val mag: Double?, val tsunami: Boolean, val pager: String?)

    val notified = HashMap<String, Seen>()

    fun stateJson(): JSONObject = JSONObject().apply {
        notified.forEach { (k, v) ->
            put(k, JSONObject().apply {
                put("mag", v.mag ?: JSONObject.NULL); put("tsunami", v.tsunami); put("pager", v.pager ?: JSONObject.NULL)
            })
        }
    }

    fun loadState(o: JSONObject?) {
        notified.clear()
        o?.keys()?.forEach { k ->
            try {
                val v = o.getJSONObject(k)
                notified[k] = Seen(v.dbl("mag"), v.optBoolean("tsunami"), v.str("pager"))
            } catch (_: Exception) {}
        }
    }

    fun forgetMissing(keys: Set<String>) { notified.keys.retainAll(keys) }

    fun distanceKm(ev: Event): Double? {
        val r = rules
        if (r.homeLat == null || r.homeLon == null) return null
        return Geo.distanceKm(r.homeLat, r.homeLon, ev.lat, ev.lon)
    }

    fun matchReason(ev: Event): String? {
        val r = rules
        if (r.tsunamiAlways && ev.tsunami) return "Tsunami flag"
        val a: String? = ev.alert
        if (a != null && PAGER_LEVELS.contains(r.pagerMin) && PAGER_LEVELS.contains(a) &&
            PAGER_LEVELS.indexOf(a) >= PAGER_LEVELS.indexOf(r.pagerMin)) return "PAGER $a alert"
        val m = ev.mag ?: return null
        if (m >= r.globalMin) return "M${trim(r.globalMin)}+ anywhere"
        if (r.localEnabled && r.hasHome && m >= r.localMin) {
            val d = distanceKm(ev)
            if (d != null && d <= r.localRadiusKm) return "M${trim(r.localMin)}+ within ${Geo.fmtDistance(r.localRadiusKm, r.units)}"
        }
        return null
    }

    private fun trim(d: Double) = if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString()

    private fun remember(ev: Event) { notified[ev.key] = Seen(ev.mag, ev.tsunami, ev.alert) }

    fun evaluate(changes: List<Change>, now: Long, minuteOfDay: Int): List<Alert> {
        val r = rules
        if (!r.enabled) {
            changes.forEach { if (it.kind != "deleted" && matchReason(it.event) != null) remember(it.event) }
            return emptyList()
        }
        val out = ArrayList<Alert>()
        val quietNow = inQuietHours(r, minuteOfDay)
        for (c in changes) {
            val ev = c.event
            if (c.kind == "deleted" || ev.deleted) continue
            if (r.earthquakesOnly && ev.pref.eventType != "earthquake") continue
            val age = now - ev.time
            val reason = matchReason(ev)
            val seen = notified[ev.key]
            if (seen == null) {
                if (reason == null || age > r.maxAgeMin * MINUTE || age < -10 * MINUTE) continue
                remember(ev)
                out.add(build(ev, reason, now, quietNow, null))
                continue
            }
            if (!r.notifyRevisions || age > 12 * HOUR) { remember(ev); continue }
            val m = ev.mag
            val bigMag = m != null && seen.mag != null && abs(m - seen.mag) >= r.revisionDelta - 1e-9
            val newTsu = ev.tsunami && !seen.tsunami
            val a: String? = ev.alert
            val sp: String? = seen.pager
            val pagerUp = a != null && PAGER_LEVELS.contains(a) &&
                (sp == null || !PAGER_LEVELS.contains(sp) || PAGER_LEVELS.indexOf(a) > PAGER_LEVELS.indexOf(sp))
            if (bigMag || newTsu || pagerUp) {
                val why = when { newTsu -> "Tsunami flag"; pagerUp -> "PAGER $a alert"; else -> "Magnitude revised" }
                val prev = seen.mag
                remember(ev)
                out.add(build(ev, why, now, quietNow, prev))
            } else if (m != null && seen.mag != null && reason == null) {
                remember(ev)
            }
        }
        return out
    }

    private fun build(ev: Event, reason: String, now: Long, quietNow: Boolean, prevMag: Double?): Alert {
        val r = rules
        val p = ev.pref
        val m = ev.mag
        val revisedMag = prevMag != null && m != null && abs(prevMag - m) >= 0.05
        val title = when {
            revisedMag -> "Revised: M${fmtMag(prevMag)} → M${fmtMag(m)} — ${ev.place}"
            prevMag != null -> "Update: M${fmtMag(m)} — ${ev.place} ($reason)"
            else -> "M${fmtMag(m)} earthquake — ${ev.place}"
        }
        val bits = ArrayList<String>()
        p.depth?.let { bits.add("Depth ${Geo.fmtDistance(it, r.units)}") }
        bits.add(agoText(now - ev.time))
        distanceKm(ev)?.let { bits.add("${Geo.fmtDistance(it, r.units)} from home") }
        bits.add("${p.source} (${p.status})")
        if (ev.tsunami) bits.add("TSUNAMI FLAG")
        ev.alert?.let { bits.add("PAGER ${it.uppercase(Locale.US)}") }
        val place = spokenPlace(ev.place, r.units)
        val magWord = if (m == null) "unknown magnitude" else String.format(Locale.US, "magnitude %.1f", m)
        var speak = if (revisedMag) "Earthquake revised to $magWord, $place."
        else "${magWord.replaceFirstChar { it.uppercaseChar() }} earthquake, $place."
        if (ev.tsunami) speak += " A tsunami flag has been issued."
        val quiet = quietNow && !ev.tsunami && (m == null || m < r.quietOverrideMag)
        return Alert(ev.key, title, bits.joinToString(" · "), speak, Tier.of(m), m, reason, prevMag != null, quiet)
    }
}
