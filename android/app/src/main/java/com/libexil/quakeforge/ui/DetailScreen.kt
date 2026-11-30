@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.libexil.quakeforge.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.libexil.quakeforge.core.Geo
import com.libexil.quakeforge.core.Tier
import com.libexil.quakeforge.core.fmtMag
import com.libexil.quakeforge.data.Repo
import java.util.Locale

@Composable
fun DetailScreen(key: String, onBack: () -> Unit, onShowOnMap: (String) -> Unit) {
    val events by Repo.events.collectAsStateWithLifecycle()
    val s by Repo.prefs.state.collectAsStateWithLifecycle()
    val q = events.firstOrNull { it.key == key }
    val ctx = LocalContext.current
    val now = rememberNow()

    fun open(url: String) {
        try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text(if (q == null) "Earthquake" else "M${fmtMag(q.mag)} ${q.place}", maxLines = 1) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    if (q != null) IconButton(onClick = {
                        val text = "M${fmtMag(q.mag)} earthquake — ${q.place}\n${Fmt.full(q.time, s).second}\n" +
                            (q.usgsUrl ?: q.emscUrl ?: "")
                        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, text), "Share earthquake").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }) { Icon(Icons.Filled.Share, "Share") }
                },
            )
        },
    ) { pad ->
        if (q == null) {
            Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("This event is no longer in the catalog.")
            }
            return@Scaffold
        }
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            item {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    MagBadge(q.mag, 72.dp, q.deleted)
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text(q.place, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text("${Tier.of(q.mag).label} · ${q.magType.ifEmpty { "mag" }} · ${Fmt.ago(q.time, now)}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (q.deleted) item {
                Text("Deleted by the source — most likely a false detection.", Modifier.padding(horizontal = 16.dp),
                    color = Color(0xFFFF453A), fontWeight = FontWeight.Bold)
            }
            if (q.tsunami) item {
                Text("Tsunami flag set. Check tsunami.gov for official warnings.",
                    Modifier.padding(horizontal = 16.dp).clickable { open("https://www.tsunami.gov") },
                    color = Color(0xFFFF453A), fontWeight = FontWeight.Bold)
            }
            item {
                Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().height(220.dp).clip(RoundedCornerShape(12.dp))) {
                    QuakeMap(Modifier.fillMaxSize(), listOf(q), s, q.key, {}, focus = q, initialZoom = 4.0, interactive = false)
                    Box(Modifier.fillMaxSize().clickable { onShowOnMap(q.key) })
                }
            }
            item {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    val (loc, utc) = Fmt.full(q.time, s)
                    InfoRow("Local time", loc)
                    InfoRow("UTC", utc)
                    InfoRow("Coordinates", String.format(Locale.US, "%.4f°, %.4f°", q.lat, q.lon))
                    InfoRow("Depth", q.depth?.let { Geo.fmtDistance(it, s.units) } ?: "unknown")
                    val r = s.rules
                    if (r.homeLat != null && r.homeLon != null) {
                        val d = Geo.distanceKm(r.homeLat, r.homeLon, q.lat, q.lon)
                        val b = Geo.compass(Geo.bearing(r.homeLat, r.homeLon, q.lat, q.lon))
                        InfoRow("From home", "${Geo.fmtDistance(d, s.units)} $b" + if (s.homeName.isNotBlank()) " of ${s.homeName}" else "")
                    }
                    InfoRow("Review status", if (q.status == "reviewed") "Reviewed ✓" else "${q.status} (computer-generated, may change)")
                    q.alert?.let { InfoRow("PAGER", "${it.uppercase()} estimated impact", PagerColors[it]) }
                    q.felt?.let { InfoRow("Felt reports", "%,d".format(it)) }
                    q.mmi?.let { InfoRow("Max intensity", String.format(Locale.US, "MMI %.1f", it)) }
                    if (q.eventType != "earthquake") InfoRow("Type", q.eventType)
                }
            }
            item {
                FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    q.usgsUrl?.let { u ->
                        OutlinedButton(onClick = { open(u) }) { Text("USGS page") }
                        OutlinedButton(onClick = { open("$u/shakemap") }) { Text("ShakeMap") }
                        OutlinedButton(onClick = { open("$u/tellus") }) { Text("Did you feel it?") }
                    }
                    q.emscUrl?.let { u -> OutlinedButton(onClick = { open(u) }) { Text("EMSC") } }
                    OutlinedButton(onClick = { open("geo:${q.lat},${q.lon}?q=${q.lat},${q.lon}") }) { Text("Open in Maps") }
                }
            }
            item { SectionTitle("Sources") }
            items(q.sources) { src ->
                Column(Modifier.fillMaxWidth().clickable { open(src.url) }.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text("${src.source}  M${fmtMag(src.mag)} ${src.magType}", fontWeight = FontWeight.SemiBold)
                    Text("id ${src.sid}" + if (src.net.isNotBlank()) " · ${src.net.uppercase()}" else "",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item { SectionTitle("Revision history (${q.revisionCount} change${if (q.revisionCount == 1) "" else "s"})") }
            items(q.revisions.asReversed()) { r ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text(Fmt.time(r.at, s), Modifier.width(120.dp), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.weight(1f)) {
                        Text(r.text, fontSize = 14.sp)
                        Text(r.source, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun InfoRow(k: String, v: String, color: Color? = null) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(k, Modifier.width(120.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        Text(v, Modifier.weight(1f), fontSize = 14.sp, color = color ?: MaterialTheme.colorScheme.onSurface,
            fontWeight = if (color != null) FontWeight.Bold else FontWeight.Normal)
    }
}

@Composable
fun SectionTitle(t: String) {
    Text(t, Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 6.dp),
        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, fontSize = 14.sp)
}
