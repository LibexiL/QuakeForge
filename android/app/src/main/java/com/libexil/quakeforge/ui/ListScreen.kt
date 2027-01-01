@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.libexil.quakeforge.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.libexil.quakeforge.BuildConfig
import com.libexil.quakeforge.data.Updater
import kotlinx.coroutines.launch
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.libexil.quakeforge.core.Alert
import com.libexil.quakeforge.core.Geo
import com.libexil.quakeforge.core.Tier
import com.libexil.quakeforge.core.fmtMag
import com.libexil.quakeforge.data.AppSettings
import com.libexil.quakeforge.data.QuakeUi
import com.libexil.quakeforge.data.Repo
import com.libexil.quakeforge.data.SourceStatus
import kotlinx.coroutines.delay

val MAG_FILTERS = listOf(-1.0, 1.0, 2.5, 4.0, 4.5, 5.0, 6.0)

@Composable
fun rememberNow(periodMs: Long = 1000): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(periodMs) {
        while (true) { delay(periodMs); now = System.currentTimeMillis() }
    }
    return now
}

@Composable
fun StatusDot(name: String, st: SourceStatus, now: Long, live: Boolean) {
    val color = when (st.ok) { null -> Color(0xFF8E8E93); true -> Color(0xFF30D158); false -> Color(0xFFFF453A) }
    val text = when {
        st.ok == null -> st.msg
        live && st.ok == true -> "live"
        st.lastOk > 0 && st.ok == true -> "${((now - st.lastOk) / 1000).coerceAtLeast(0)}s ago"
        else -> st.msg
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Spacer(Modifier.width(4.dp))
        Text("$name $text", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
fun ListScreen(onOpen: (String) -> Unit, onSettings: () -> Unit) {
    val events by Repo.events.collectAsStateWithLifecycle()
    val s by Repo.prefs.state.collectAsStateWithLifecycle()
    val usgs by Repo.usgs.collectAsStateWithLifecycle()
    val emsc by Repo.emsc.collectAsStateWithLifecycle()
    val refreshing by Repo.refreshing.collectAsStateWithLifecycle()
    val lastAlert by Repo.lastAlert.collectAsStateWithLifecycle()
    val now = rememberNow()
    val bucket = now / 20_000
    val filtered = remember(events, s, bucket) { events.filter { s.accepts(it, System.currentTimeMillis()) } }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("TremorTracker", fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            StatusDot("USGS", usgs, now, false)
                            StatusDot("EMSC", emsc, now, true)
                        }
                    }
                },
                actions = { IconButton(onClick = { Repo.refreshNow() }) { Icon(Icons.Filled.Refresh, "Refresh") } },
            )
        },
    ) { pad ->
        PullToRefreshBox(isRefreshing = refreshing, onRefresh = { Repo.refreshNow() }, modifier = Modifier.padding(pad).fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize()) {
                item(key = "update") { UpdateBanner() }
                item(key = "battery") { BackgroundHint() }
                item { FilterBar(s) }
                lastAlert?.let { a -> item(key = "alert") { AlertBanner(a, onOpen) } }
                if (s.rules.homeLat == null) item(key = "hint") { HomeHint(onSettings) }
                item(key = "stats") { Stats(events, filtered.size, now) }
                items(filtered, key = { it.key }) { q -> QuakeRow(q, s, now) { onOpen(q.key) } }
                if (filtered.isEmpty()) item {
                    Text(
                        if (events.isEmpty()) "Loading earthquakes…" else "No earthquakes match these filters.",
                        Modifier.fillMaxWidth().padding(32.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun FilterBar(s: AppSettings) {
    var magMenu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        for ((k, label) in listOf("hour" to "Hour", "day" to "Day", "week" to "Week")) {
            FilterChip(selected = s.listWindow == k, onClick = { Repo.prefs.update { it.copy(listWindow = k) } }, label = { Text(label) })
        }
        Box {
            FilterChip(selected = true, onClick = { magMenu = true },
                label = { Text(if (s.listMinMag < 0) "All mags" else "M${fmtMag(s.listMinMag)}+") })
            DropdownMenu(expanded = magMenu, onDismissRequest = { magMenu = false }) {
                for (m in MAG_FILTERS) {
                    DropdownMenuItem(text = { Text(if (m < 0) "All magnitudes" else "M${fmtMag(m)}+") }, onClick = {
                        Repo.prefs.update { it.copy(listMinMag = m) }
                        magMenu = false
                    })
                }
            }
        }
        FilterChip(selected = s.nearOnly, onClick = { Repo.prefs.update { it.copy(nearOnly = !it.nearOnly) } },
            label = { Text("Near home") }, enabled = s.rules.homeLat != null)
    }
}

@Composable
private fun AlertBanner(a: Alert, onOpen: (String) -> Unit) {
    val bg = when (a.tier) {
        Tier.MINOR -> Color(0xFF3A6EA5); Tier.LIGHT -> Color(0xFF8A7300); Tier.MODERATE -> Color(0xFFC35A00)
        Tier.STRONG -> Color(0xFFC0392B); Tier.MAJOR -> Color(0xFF7B1FA2)
    }
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).clickable { onOpen(a.key) },
        colors = CardDefaults.cardColors(containerColor = bg),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("⚠ ${a.title}", color = Color.White, fontWeight = FontWeight.Bold)
                Text(a.body, color = Color.White.copy(alpha = 0.9f), fontSize = 13.sp)
            }
            IconButton(onClick = { Repo.clearLastAlert() }) { Icon(Icons.Filled.Close, "Dismiss", tint = Color.White) }
        }
    }
}

@Composable
private fun HomeHint(onSettings: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Set your home location to see distances and get alerts for smaller quakes nearby.",
                Modifier.weight(1f), fontSize = 13.sp)
            TextButton(onClick = onSettings) { Text("Set up") }
        }
    }
}

@Composable
private fun Stats(all: List<QuakeUi>, shown: Int, now: Long) {
    val live = all.filter { !it.deleted }
    val hour = live.count { now - it.time < 3_600_000 }
    val day = live.filter { now - it.time < 86_400_000 }
    val big = day.maxByOrNull { it.mag ?: -9.0 }
    Text(
        "Showing $shown · Past hour $hour · Past day ${day.size}" + (big?.let { " · Max M${fmtMag(it.mag)}" } ?: ""),
        Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontSize = 12.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
fun QuakeRow(q: QuakeUi, s: AppSettings, now: Long, onClick: () -> Unit) {
    val isNew = !q.deleted && now - q.time < 10 * 60_000
    val recentlyRevised = !q.deleted && q.revisionCount > 0 && now - q.lastChange < 3 * 60_000
    val bg = when {
        isNew -> Color(0x2EFF453A)
        recentlyRevised -> Color(0x260A84FF)
        else -> Color.Transparent
    }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).background(bg).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MagBadge(q.mag, 48.dp, q.deleted)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                (if (q.deleted) "✖ " else "") + q.place, maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontWeight = if ((q.mag ?: 0.0) >= 5) FontWeight.Bold else FontWeight.Medium,
                color = if (q.deleted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
            Text("${Fmt.time(q.time, s)} · ${Fmt.ago(q.time, now)}", fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            val bits = buildList {
                q.depth?.let { add("${Geo.fmtDistance(it, s.units)} deep") }
                Fmt.distanceFromHome(q, s)?.let { add("${Geo.fmtDistance(it, s.units)} away") }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (bits.isNotEmpty()) Text(bits.joinToString(" · "), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Chip(q.sources.joinToString("+") { it.source } + if (q.status == "reviewed") " ✓" else "",
                    MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
                if (q.revisionCount > 0) Chip("rev ${q.revisionCount}", Color(0xFF0A84FF))
                if (q.tsunami) Chip("TSUNAMI", Color(0xFFFF453A))
                q.alert?.let { Chip(it.uppercase(), PagerColors[it] ?: Color.Gray, Color.Black) }
            }
        }
    }
}

/** Without battery-optimization exemption Android delays background checks (and alerts) while the phone sleeps. */
@Composable
private fun BackgroundHint() {
    val ctx = LocalContext.current
    val s by Repo.prefs.state.collectAsStateWithLifecycle()
    var tick by remember { mutableStateOf(0) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) { lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) { tick++ } }
    val pm = ctx.getSystemService(android.os.PowerManager::class.java)
    val exempt = remember(tick) { pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true }
    if (exempt || !s.monitorBackground) return
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF5A3A00))) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Alerts can be minutes late while your phone sleeps. Let TremorTracker run in the background for instant alerts.",
                Modifier.weight(1f), fontSize = 13.sp, color = Color.White)
            TextButton(onClick = {
                @android.annotation.SuppressLint("BatteryLife")
                val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                try { ctx.startActivity(i) } catch (_: Exception) {
                    try { ctx.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
                }
            }) { Text("Fix", color = Color(0xFFFFD60A)) }
        }
    }
}

@Composable
fun UpdateBanner(showUpToDate: Boolean = false) {
    val st by Updater.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val info = when (val x = st) {
        is Updater.State.Available -> x.info
        is Updater.State.Downloading -> x.info
        is Updater.State.NeedsPermission -> x.info
        is Updater.State.Failed -> x.info
        else -> null
    }
    if (info == null) {
        if (showUpToDate) {
            val text = when (val x = st) {
                is Updater.State.Checking -> "Checking for updates…"
                is Updater.State.UpToDate -> "You're on the latest version (${BuildConfig.VERSION_NAME})."
                is Updater.State.Failed -> x.message
                else -> null
            }
            if (text != null) Text(text, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.padding(12.dp)) {
            Text("Update available: ${BuildConfig.VERSION_NAME} → ${info.version}", fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer)
            when (val x = st) {
                is Updater.State.Downloading -> {
                    Text("Downloading… ${(x.progress * 100).toInt()}%", fontSize = 13.sp, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    LinearProgressIndicator(progress = { x.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                }
                else -> {
                    val msg = when (x) {
                        is Updater.State.NeedsPermission -> "Allow “Install unknown apps” for TremorTracker, then tap Install again."
                        is Updater.State.Failed -> x.message
                        else -> "Tap Install to download it. Android will ask you to confirm."
                    }
                    Text(msg, fontSize = 13.sp, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                        Button(onClick = { scope.launch { Updater.downloadAndInstall(ctx, info) } }) { Text("Install") }
                        TextButton(onClick = {
                            try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.pageUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                        }) { Text("What's new") }
                    }
                }
            }
        }
    }
}
