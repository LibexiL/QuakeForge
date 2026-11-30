package com.libexil.quakeforge.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

const val MINUTE = 60_000L
const val HOUR = 60 * MINUTE
const val DAY = 24 * HOUR

data class Change(val event: Event, val kind: String, val revisions: List<Revision>, val prevMag: Double?)

fun diffSolutions(old: Solution, new: Solution, now: Long): List<Revision> {
    val out = ArrayList<Revision>()
    fun rev(kind: String, text: String) = out.add(Revision(now, new.source, kind, text, old.mag, new.mag))
    if (old.source != new.source) rev("source", "Switched to ${new.source} solution")
    val magChanged = (old.mag == null) != (new.mag == null) ||
        (old.mag != null && new.mag != null && abs(old.mag - new.mag) >= 0.05)
    if (magChanged) {
        val mt = if (new.magType.isNotEmpty()) " ${new.magType}" else ""
        rev("mag", "M${fmtMag(old.mag)} → M${fmtMag(new.mag)}$mt")
    }
    val moved = Geo.distanceKm(old.lat, old.lon, new.lat, new.lon)
    if (moved >= 3.0) rev("location", String.format(Locale.US, "Epicenter moved %.0f km", moved))
    if (old.depth != null && new.depth != null && abs(old.depth - new.depth) >= 3.0)
        rev("depth", String.format(Locale.US, "Depth %.0f → %.0f km", old.depth, new.depth))
    if (!old.status.equals(new.status, ignoreCase = true) && old.status != "deleted" && new.status != "deleted")
        rev("status", "Status ${old.status} → ${new.status}")
    if (old.source == "USGS" && new.source == "USGS") {
        if (old.alert != new.alert) rev("alert", "PAGER alert ${old.alert ?: "none"} → ${new.alert ?: "none"}")
        if (old.tsunami != new.tsunami) rev("alert", "Tsunami flag " + if (new.tsunami) "SET" else "cleared")
    }
    return out
}

/**
 * Merges solutions from all sources into events and records revisions.
 * Not thread-safe: callers must serialize access (the repository does).
 */
class Catalog(
    assocSeconds: Double = 25.0,
    private val assocKm: Double = 150.0,
    var retentionMs: Long = 8 * DAY,
) {
    private val assocMs = (assocSeconds * 1000).toLong()
    val events = LinkedHashMap<String, Event>()
    private val index = HashMap<String, String>()
    private val buckets = HashMap<Long, MutableSet<String>>()
    private val bucketOf = HashMap<String, Long>()
    private val strikes = HashMap<String, Int>()

    private fun indexEvent(ev: Event) {
        for (s in ev.solutions.values) for (i in s.allIds()) index[i] = ev.key
        val b = ev.time / MINUTE
        val old = bucketOf[ev.key]
        if (old != b) {
            if (old != null) buckets[old]?.remove(ev.key)
            buckets.getOrPut(b) { HashSet() }.add(ev.key)
            bucketOf[ev.key] = b
        }
    }

    private fun rebuild() {
        index.clear(); buckets.clear(); bucketOf.clear()
        events.values.forEach { indexEvent(it) }
    }

    fun find(sol: Solution): Event? {
        for (i in sol.allIds()) {
            val k = index[i] ?: continue
            events[k]?.let { return it }
        }
        return null
    }

    private fun associate(sol: Solution): Event? {
        var best: Event? = null
        var bestScore = Double.MAX_VALUE
        val b = sol.time / MINUTE
        val span = assocMs / MINUTE + 1
        for (bb in (b - span)..(b + span)) {
            val keys = buckets[bb] ?: continue
            for (k in keys) {
                val ev = events[k] ?: continue
                if (ev.deleted || ev.solutions.containsKey(sol.source)) continue
                val p = ev.pref
                val dt = abs(p.time - sol.time)
                if (dt > assocMs) continue
                val dist = Geo.distanceKm(p.lat, p.lon, sol.lat, sol.lon)
                if (dist > assocKm) continue
                if (p.mag != null && sol.mag != null && abs(p.mag - sol.mag) > 1.2) continue
                val score = dt.toDouble() / assocMs + dist / assocKm
                if (score < bestScore) { best = ev; bestScore = score }
            }
        }
        return best
    }

    fun upsert(sol: Solution, now: Long): Change? {
        val ev = find(sol) ?: associate(sol)
        if (ev == null) {
            if (sol.status == "deleted") return null
            var key = sol.allIds().first()
            while (events.containsKey(key)) key += "+"
            val e = Event(key, now)
            e.solutions[sol.source] = sol
            val mt = if (sol.magType.isNotEmpty()) " ${sol.magType}" else ""
            e.addRevision(Revision(now, sol.source, "new", "First reported by ${sol.source}: M${fmtMag(sol.mag)}$mt", null, sol.mag))
            events[key] = e
            indexEvent(e)
            return Change(e, "new", e.revisions.toList(), null)
        }
        val existing = ev.solutions[sol.source]
        if (existing != null) {
            if (sol.updated < existing.updated) return null
            if (sol.updated == existing.updated && existing.sameValues(sol)) {
                for (i in sol.allIds()) index[i] = ev.key
                return null
            }
        }
        if (sol.status == "deleted") {
            if (existing == null) return null
            return dropSolution(ev, sol.source, now, sol)
        }
        val old = ev.pref
        val wasDeleted = ev.deleted
        ev.solutions[sol.source] = sol
        ev.deleted = false
        strikes.remove(ev.key)
        val new = ev.pref
        val revs = ArrayList(diffSolutions(old, new, now))
        if (wasDeleted) revs.add(0, Revision(now, sol.source, "status", "Event reinstated", old.mag, new.mag))
        revs.forEach { ev.addRevision(it) }
        indexEvent(ev)
        return Change(ev, if (revs.isEmpty()) "updated" else "revised", revs, old.mag)
    }

    private fun dropSolution(ev: Event, source: String, now: Long, sol: Solution?): Change? {
        val old = ev.pref
        if (ev.solutions.size > 1) {
            ev.solutions.remove(source)
            val new = ev.pref
            val revs = ArrayList<Revision>()
            revs.add(Revision(now, source, "status", "$source deleted its solution", old.mag, new.mag))
            revs.addAll(diffSolutions(old, new, now))
            revs.forEach { ev.addRevision(it) }
            indexEvent(ev)
            return Change(ev, "revised", revs, old.mag)
        }
        if (ev.deleted) return null
        ev.deleted = true
        if (sol != null) ev.solutions[source] = sol
        val r = Revision(now, source, "deleted", "Deleted by $source", old.mag, old.mag)
        ev.addRevision(r)
        return Change(ev, "deleted", listOf(r), old.mag)
    }

    fun upsertMany(sols: List<Solution>, now: Long): List<Change> =
        sols.sortedBy { it.time }.mapNotNull { upsert(it, now) }

    /** USGS feeds silently drop deleted events: two consecutive misses = deleted. */
    fun reconcileUsgs(present: Set<String>, windowStart: Long, generated: Long, now: Long): List<Change> {
        val out = ArrayList<Change>()
        for (ev in events.values.toList()) {
            val u = ev.solutions["USGS"] ?: continue
            if (ev.deleted) continue
            if (u.time < windowStart + HOUR || u.time > generated - 5 * MINUTE) continue
            if (ev.firstSeen > generated - 5 * MINUTE) continue
            if (u.allIds().any { it in present }) { strikes.remove(ev.key); continue }
            val n = (strikes[ev.key] ?: 0) + 1
            strikes[ev.key] = n
            if (n >= 2) {
                strikes.remove(ev.key)
                dropSolution(ev, "USGS", now, null)?.let { out.add(it) }
            }
        }
        return out
    }

    fun prune(now: Long): List<String> {
        val cutoff = now - retentionMs
        val gone = events.values.filter { it.time < cutoff }.map { it.key }
        gone.forEach { events.remove(it); strikes.remove(it) }
        if (gone.isNotEmpty()) rebuild()
        return gone
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("v", 1)
        put("events", JSONArray().apply { events.values.forEach { put(it.toJson()) } })
    }

    fun load(o: JSONObject?) {
        events.clear()
        val arr = o?.optJSONArray("events")
        if (arr != null) for (i in 0 until arr.length()) {
            try {
                val e = Event.fromJson(arr.getJSONObject(i))
                if (e.solutions.isNotEmpty()) events[e.key] = e
            } catch (_: Exception) { /* skip corrupt record */ }
        }
        rebuild()
    }

    fun clear() { events.clear(); strikes.clear(); rebuild() }
}

fun idsIn(sols: List<Solution>): Set<String> = sols.flatMapTo(HashSet()) { it.allIds() }
