package com.libexil.quakeforge.core

import java.util.Locale
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

object Geo {
    private const val R = 6371.0088
    const val KM_PER_MI = 1.609344
    private val COMPASS = arrayOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
        "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")

    fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
        val dp = p2 - p1; val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * R * asin(min(1.0, sqrt(a)))
    }

    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val x = sin(dl) * cos(p2)
        val y = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(x, y)) + 360.0) % 360.0
    }

    fun compass(deg: Double): String = COMPASS[(((deg % 360) / 22.5 + 0.5).toInt()) % 16]

    fun fmtDistance(km: Double?, units: String): String {
        if (km == null) return ""
        return if (units == "mi") {
            val v = km / KM_PER_MI
            if (v >= 10) String.format(Locale.US, "%,.0f mi", v) else String.format(Locale.US, "%.1f mi", v)
        } else {
            if (km >= 10) String.format(Locale.US, "%,.0f km", km) else String.format(Locale.US, "%.1f km", km)
        }
    }
}
