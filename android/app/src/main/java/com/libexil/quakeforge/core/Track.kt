package com.libexil.quakeforge.core

import kotlin.math.abs

/** Auto-track rules (same behaviour as the desktop app's core/track.py). */
data class TrackRules(
    val enabled: Boolean = true,
    val minMag: Double = 4.5,
    val nearOnly: Boolean = false,
    val homeLat: Double? = null,
    val homeLon: Double? = null,
    val radiusKm: Double = 300.0,
    val onRevision: Boolean = true,
    val earthquakesOnly: Boolean = true,
)

private const val MAX_AGE_MS = 15 * MINUTE

/**
 * Picks the most significant change worth flying the map to, or null. A quake qualifies when it is
 * fresh, big enough and inside the chosen area, and either newly reported or revised up across the
 * minimum. Already-tracked quakes are re-focused only on a magnitude revision of 0.3 or more.
 */
fun pickTrackTarget(changes: List<Change>, r: TrackRules, now: Long, already: Set<String>): Change? {
    if (!r.enabled) return null
    var best: Change? = null
    for (c in changes) {
        val ev = c.event
        if (ev.deleted || c.kind == "deleted") continue
        if (r.earthquakesOnly && ev.pref.eventType != "earthquake") continue
        val m = ev.mag ?: continue
        if (m < r.minMag) continue
        if (now - ev.time > MAX_AGE_MS || ev.time - now > 10 * MINUTE) continue
        if (r.nearOnly) {
            val la = r.homeLat ?: continue
            val lo = r.homeLon ?: continue
            if (Geo.distanceKm(la, lo, ev.lat, ev.lon) > r.radiusKm) continue
        }
        when (c.kind) {
            "new" -> if (ev.key in already) continue
            "revised" -> {
                val prev = c.prevMag
                val crossed = prev == null || prev < r.minMag
                if (ev.key !in already) {
                    if (!crossed) continue
                } else {
                    val bigChange = prev != null && abs(m - prev) >= 0.3
                    if (!(r.onRevision && bigChange)) continue
                }
            }
            else -> continue
        }
        val b = best
        if (b == null || m > (b.event.mag ?: -9.0)) best = c
    }
    return best
}
