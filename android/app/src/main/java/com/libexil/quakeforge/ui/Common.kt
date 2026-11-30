package com.libexil.quakeforge.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.libexil.quakeforge.core.Geo
import com.libexil.quakeforge.core.fmtMag
import com.libexil.quakeforge.data.AppSettings
import com.libexil.quakeforge.data.QuakeUi
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

fun magColorInt(m: Double?): Int = when {
    m == null -> 0xFF8E8E93.toInt()
    m < 2 -> 0xFF7AA6C2.toInt()
    m < 3 -> 0xFF4CAF50.toInt()
    m < 4 -> 0xFFCDDC39.toInt()
    m < 5 -> 0xFFFFC107.toInt()
    m < 6 -> 0xFFFF9800.toInt()
    m < 7 -> 0xFFF44336.toInt()
    else -> 0xFFB040E0.toInt()
}

fun ageColorInt(t: Long, now: Long = System.currentTimeMillis()): Int = when {
    now - t < 3_600_000 -> 0xFFFF3B30.toInt()
    now - t < 86_400_000 -> 0xFFFF9500.toInt()
    else -> 0xFFFFD60A.toInt()
}

fun magColor(m: Double?) = Color(magColorInt(m))
fun magTextColor(m: Double?) = if (m != null && m >= 3 && m < 6) Color(0xFF111111) else Color.White

val PagerColors = mapOf("green" to Color(0xFF30D158), "yellow" to Color(0xFFFFD60A),
    "orange" to Color(0xFFFF9F0A), "red" to Color(0xFFFF453A))

@Composable
fun MagBadge(m: Double?, size: Dp = 48.dp, deleted: Boolean = false) {
    Box(
        Modifier.size(size).background(if (deleted) Color(0xFF555555) else magColor(m), RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(fmtMag(m), color = magTextColor(m), fontWeight = FontWeight.Bold,
            fontSize = (size.value * 0.36f).sp)
    }
}

@Composable
fun Chip(text: String, color: Color, fg: Color = Color.White) {
    Box(Modifier.background(color, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp)) {
        Text(text, color = fg, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

object Fmt {
    fun time(ms: Long, s: AppSettings, withDate: Boolean = true): String {
        val zone: ZoneId = if (s.timeUtc) ZoneOffset.UTC else ZoneId.systemDefault()
        val dt = Instant.ofEpochMilli(ms).atZone(zone)
        val pat = if (s.clock24) "HH:mm:ss" else "h:mm:ss a"
        var out = dt.format(DateTimeFormatter.ofPattern(pat, Locale.getDefault()))
        if (withDate && dt.toLocalDate() != LocalDate.now(zone)) {
            out = dt.format(DateTimeFormatter.ofPattern("MMM d ", Locale.getDefault())) + out
        }
        return if (s.timeUtc) "$out UTC" else out
    }

    fun full(ms: Long, s: AppSettings): Pair<String, String> {
        val pat = if (s.clock24) "EEE MMM d yyyy, HH:mm:ss z" else "EEE MMM d yyyy, h:mm:ss a z"
        val loc = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern(pat, Locale.getDefault()))
        val utc = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US))
        return loc to utc
    }

    fun ago(ms: Long, now: Long = System.currentTimeMillis()): String {
        val s = ((now - ms) / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "${s}s ago"
            s < 3600 -> "${s / 60}m ago"
            s < 86400 -> "${s / 3600}h ${s % 3600 / 60}m ago"
            else -> "${s / 86400}d ago"
        }
    }

    fun distanceFromHome(q: QuakeUi, s: AppSettings): Double? {
        val r = s.rules
        if (r.homeLat == null || r.homeLon == null) return null
        return Geo.distanceKm(r.homeLat, r.homeLon, q.lat, q.lon)
    }
}

val WINDOWS = mapOf("hour" to 3_600_000L, "day" to 86_400_000L, "week" to 7 * 86_400_000L)

fun AppSettings.accepts(q: QuakeUi, now: Long): Boolean {
    if (q.deleted && !showDeleted) return false
    if (rules.earthquakesOnly && q.eventType != "earthquake") return false
    if ((q.mag ?: -9.0) < listMinMag) return false
    if (now - q.time > (WINDOWS[listWindow] ?: 86_400_000L)) return false
    if (nearOnly) {
        val d = Fmt.distanceFromHome(q, this) ?: return false
        if (d > rules.localRadiusKm) return false
    }
    return true
}
