package com.libexil.quakeforge.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.libexil.quakeforge.core.Geo
import com.libexil.quakeforge.core.fmtMag
import androidx.compose.runtime.LaunchedEffect
import com.libexil.quakeforge.data.Repo

@Composable
fun MapScreen(initialKey: String?, onOpen: (String) -> Unit) {
    val events by Repo.events.collectAsStateWithLifecycle()
    val s by Repo.prefs.state.collectAsStateWithLifecycle()
    val now = rememberNow(15_000)
    var selected by rememberSaveable { mutableStateOf(initialKey) }
    val bucket = now / 15_000
    val shown = remember(events, s, bucket) { events.filter { s.accepts(it, System.currentTimeMillis()) } }
    val sel = selected?.let { k -> events.firstOrNull { it.key == k } }
    val focus = remember(initialKey) { initialKey?.let { k -> events.firstOrNull { it.key == k } } }
    val track by Repo.track.collectAsStateWithLifecycle()
    val activeTrack = if (s.trackEnabled && initialKey == null) track else null
    LaunchedEffect(activeTrack?.seq) {
        val t = activeTrack ?: return@LaunchedEffect
        if (System.currentTimeMillis() - t.at < 3 * 60_000) selected = t.key
    }

    Box(Modifier.fillMaxSize()) {
        QuakeMap(Modifier.fillMaxSize(), shown, s, selected, { selected = it }, focus = focus,
            initialZoom = if (focus != null) 4.0 else 1.3, track = activeTrack)
        if (s.trackEnabled) {
            Text(
                "🎯 Auto-track M${fmtMag(s.trackMinMag)}+",
                Modifier.align(Alignment.BottomStart).padding(start = 10.dp, bottom = if (sel != null) 100.dp else 10.dp)
                    .background(Color(0xCC14181F), RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
                color = Color.White, fontSize = 12.sp,
            )
        }
        Legend(s.colorBy, Modifier.align(Alignment.TopStart).statusBarsPadding().padding(10.dp))
        Text(
            "${shown.size} quakes · ${when (s.listWindow) { "hour" -> "past hour"; "week" -> "past week"; else -> "past day" }}" +
                if (s.listMinMag >= 0) " · M${s.listMinMag}+" else "",
            Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(10.dp)
                .background(Color(0xCC14181F), RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
            color = Color.White, fontSize = 12.sp,
        )
        if (sel != null) {
            Card(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(10.dp).clickable { onOpen(sel.key) }) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    MagBadge(sel.mag, 52.dp, sel.deleted)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(sel.place, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${Fmt.time(sel.time, s)} · ${Fmt.ago(sel.time)}", fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val d = Fmt.distanceFromHome(sel, s)
                        Text(listOfNotNull(sel.depth?.let { "${Geo.fmtDistance(it, s.units)} deep" },
                            d?.let { "${Geo.fmtDistance(it, s.units)} from home" }).joinToString(" · "),
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { onOpen(sel.key) }) { Text("Details") }
                }
            }
        }
    }
}

@Composable
private fun Legend(colorBy: String, modifier: Modifier) {
    val items = if (colorBy == "magnitude") listOf(
        "M<2" to 1.0, "M2" to 2.5, "M3" to 3.5, "M4" to 4.5, "M5" to 5.5, "M6" to 6.5, "M7+" to 7.5,
    ).map { it.first to Color(magColorInt(it.second)) }
    else listOf("Past hour" to Color(0xFFFF3B30), "Past day" to Color(0xFFFF9500), "Past week" to Color(0xFFFFD60A))
    Column(modifier.background(Color(0xCC14181F), RoundedCornerShape(8.dp)).padding(8.dp)) {
        for ((label, c) in items) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(c, CircleShape))
                Spacer(Modifier.width(6.dp))
                Text(label, color = Color.White, fontSize = 11.sp)
            }
        }
    }
}
