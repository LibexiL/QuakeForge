@file:OptIn(ExperimentalMaterial3Api::class)

package com.libexil.quakeforge.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.libexil.quakeforge.BuildConfig
import com.libexil.quakeforge.core.Tier
import com.libexil.quakeforge.core.fmtMag
import com.libexil.quakeforge.data.AppSettings
import com.libexil.quakeforge.data.Repo
import com.libexil.quakeforge.data.Updater
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import com.libexil.quakeforge.notify.Notifier
import com.libexil.quakeforge.service.MonitorService
import java.util.Locale
import kotlin.math.roundToInt

private fun upd(f: (AppSettings) -> AppSettings) = Repo.prefs.update(f)

@Composable
fun SettingsScreen() {
    val s by Repo.prefs.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val r = s.rules
    // re-check permission states whenever we come back to the screen
    var tick by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { tick++ } }

    Scaffold(contentWindowInsets = WindowInsets(0, 0, 0, 0), topBar = { TopAppBar(title = { Text("Settings") }) }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            item { PermissionCard(ctx, tick) }

            item { SectionTitle("Alerts") }
            item { SwitchRow("Earthquake notifications", "Master switch for all alerts", r.enabled) { v -> upd { it.copy(rules = it.rules.copy(enabled = v)) } } }
            item { MagSlider("Worldwide: alert for magnitude", r.globalMin, 2.0, 8.0) { v -> upd { it.copy(rules = it.rules.copy(globalMin = v)) } } }
            item {
                SwitchRow("Near-home alerts", if (r.homeLat == null) "Set your home location below first" else "Also alert for smaller quakes near home",
                    r.localEnabled, enabled = r.homeLat != null) { v -> upd { it.copy(rules = it.rules.copy(localEnabled = v)) } }
            }
            if (r.localEnabled) {
                item { MagSlider("Near home: alert for magnitude", r.localMin, 0.0, 6.0) { v -> upd { it.copy(rules = it.rules.copy(localMin = v)) } } }
                item {
                    ChoiceRow("Near-home radius", listOf(50, 100, 200, 300, 500, 800, 1000, 1500, 2000).map { it.toString() to "$it km" },
                        r.localRadiusKm.roundToInt().toString()) { v -> upd { it.copy(rules = it.rules.copy(localRadiusKm = v.toDouble())) } }
                }
            }
            item { SwitchRow("Tsunami flag", "Always alert when USGS flags a possible tsunami", r.tsunamiAlways) { v -> upd { it.copy(rules = it.rules.copy(tsunamiAlways = v)) } } }
            item {
                ChoiceRow("USGS PAGER impact alert", listOf("off" to "Off", "green" to "Green or higher", "yellow" to "Yellow or higher",
                    "orange" to "Orange or higher", "red" to "Red only"), r.pagerMin) { v -> upd { it.copy(rules = it.rules.copy(pagerMin = v)) } }
            }
            item { SwitchRow("Re-alert on magnitude revisions", "Notify again when an alerted quake is revised", r.notifyRevisions) { v -> upd { it.copy(rules = it.rules.copy(notifyRevisions = v)) } } }
            if (r.notifyRevisions) item {
                ChoiceRow("Revision must change magnitude by", listOf("0.1", "0.2", "0.3", "0.5", "0.8", "1.0").map { it to "± $it" },
                    fmtMag(r.revisionDelta)) { v -> upd { it.copy(rules = it.rules.copy(revisionDelta = v.toDouble())) } }
            }
            item {
                ChoiceRow("Ignore quakes older than", listOf(10, 20, 30, 60, 120, 360).map { it.toString() to "$it minutes" },
                    r.maxAgeMin.toString()) { v -> upd { it.copy(rules = it.rules.copy(maxAgeMin = v.toInt())) } }
            }
            item { SwitchRow("Earthquakes only", "Hide quarry blasts, explosions and other events", r.earthquakesOnly) { v -> upd { it.copy(rules = it.rules.copy(earthquakesOnly = v)) } } }
            item { Row(Modifier.padding(16.dp, 4.dp)) { Text("Send a test alert:", fontSize = 14.sp) } }
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (t in Tier.entries) {
                        OutlinedButton(onClick = { Notifier.testAlert(ctx, t, s) }, Modifier.weight(1f),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(2.dp)) {
                            Text(t.name.lowercase().replaceFirstChar { it.uppercaseChar() }, fontSize = 11.sp, maxLines = 1)
                        }
                    }
                }
            }

            item { SectionTitle("Auto-track") }
            item {
                SwitchRow("Auto-track new earthquakes", "The map flies to new quakes, highlights them and shows their details",
                    s.trackEnabled) { v -> upd { it.copy(trackEnabled = v) } }
            }
            if (s.trackEnabled) {
                item { MagSlider("Track quakes of magnitude", s.trackMinMag, 1.0, 8.0) { v -> upd { it.copy(trackMinMag = v) } } }
                item {
                    ChoiceRow("Track quakes", listOf("false" to "Anywhere in the world", "true" to "Only near home (alert radius)"),
                        s.trackNearOnly.toString()) { v -> upd { it.copy(trackNearOnly = v == "true") } }
                }
                item { SwitchRow("Re-track big revisions", "When a tracked quake's magnitude changes by 0.3 or more", s.trackOnRevision) { v -> upd { it.copy(trackOnRevision = v) } } }
                item {
                    ChoiceRow("Zoom in to", listOf("3" to "Region (wide)", "4" to "Area", "5" to "Close (recommended)", "6" to "Very close", "8" to "Street level"),
                        s.trackZoom.toString()) { v -> upd { it.copy(trackZoom = v.toInt()) } }
                }
                item {
                    ChoiceRow("Zoom back out", listOf("0" to "Stay on the quake", "30" to "After 30 seconds", "60" to "After 1 minute",
                        "120" to "After 2 minutes", "300" to "After 5 minutes"), s.trackReturnS.toString()) { v -> upd { it.copy(trackReturnS = v.toInt()) } }
                }
                item { SwitchRow("Don't move the map while I'm using it", "Waits 20 seconds after you pan or zoom", s.trackRespectUser) { v -> upd { it.copy(trackRespectUser = v) } } }
                item { SwitchRow("Jump to the Map tab", "When the app is open and a quake is tracked", s.trackOpenMap) { v -> upd { it.copy(trackOpenMap = v) } } }
            }

            item { SectionTitle("Quiet hours") }
            item { SwitchRow("Quiet hours", "Alerts still appear, but silently", r.quietEnabled) { v -> upd { it.copy(rules = it.rules.copy(quietEnabled = v)) } } }
            if (r.quietEnabled) {
                item { TimeRow(ctx, "Starts", r.quietStart) { v -> upd { it.copy(rules = it.rules.copy(quietStart = v)) } } }
                item { TimeRow(ctx, "Ends", r.quietEnd) { v -> upd { it.copy(rules = it.rules.copy(quietEnd = v)) } } }
                item { MagSlider("Still make sound for magnitude", r.quietOverrideMag, 3.0, 8.0) { v -> upd { it.copy(rules = it.rules.copy(quietOverrideMag = v)) } } }
            }

            item { SectionTitle("Sound & voice") }
            item { SwitchRow("Alert sounds", "Each magnitude tier has its own tone", s.soundsEnabled) { v -> upd { it.copy(soundsEnabled = v) } } }
            item { ChoiceRow("Play sound for", Tier.entries.map { it.name to "${it.label} and up" }, s.soundMinTier.name) { v -> upd { it.copy(soundMinTier = Tier.parse(v)) } } }
            item {
                ActionRow("Customize tones & vibration", "Pick any ringtone per magnitude tier in Android's notification settings") {
                    openChannelPicker(ctx)
                }
            }
            item { SwitchRow("Spoken announcements", "Read alerts aloud, e.g. “Magnitude 5.4 earthquake, 12 kilometers north of…”", s.ttsEnabled) { v -> upd { it.copy(ttsEnabled = v) } } }
            if (s.ttsEnabled) {
                item { ChoiceRow("Speak for", Tier.entries.map { it.name to "${it.label} and up" }, s.ttsMinTier.name) { v -> upd { it.copy(ttsMinTier = Tier.parse(v)) } } }
                item { SwitchRow("Speak even when phone is on silent", "Uses the alarm volume", s.ttsWhenSilent) { v -> upd { it.copy(ttsWhenSilent = v) } } }
                item {
                    ChoiceRow("Speaking rate", listOf("0.75" to "Slow", "1.0" to "Normal", "1.25" to "Fast", "1.5" to "Very fast"),
                        s.ttsRate.toString()) { v -> upd { it.copy(ttsRate = v.toFloat()) } }
                }
            }

            item { SectionTitle("Home location") }
            item { LocationEditor(ctx, s) }

            item { SectionTitle("Monitoring") }
            item {
                SwitchRow("Background monitoring", "Keeps live feeds running with a small ongoing notification, so alerts arrive within seconds",
                    s.monitorBackground) { v ->
                    upd { it.copy(monitorBackground = v) }
                    MonitorService.sync(ctx)
                }
            }
            item {
                ChoiceRow("Check USGS while app is open", listOf(5, 10, 15, 30, 60).map { it.toString() to "Every $it seconds" + if (it == 5) " (fastest)" else "" },
                    s.fgIntervalS.toString()) { v -> upd { it.copy(fgIntervalS = v.toInt()) } }
            }
            item {
                ChoiceRow("Check USGS in background", listOf(10, 15, 20, 30, 60, 120, 300).map { it.toString() to if (it < 60) "Every $it seconds" else "Every ${it / 60} min" },
                    s.bgIntervalS.toString()) { v -> upd { it.copy(bgIntervalS = v.toInt()) } }
            }
            item { SwitchRow("EMSC real-time push", "Instant worldwide detections over a live connection, merged with USGS", s.emscEnabled) { v -> upd { it.copy(emscEnabled = v) } } }
            item { SwitchRow("Instant alerts with the screen off", "Keeps checking every few seconds while the phone sleeps (recommended). Uses a little more battery.", s.wakeLock) { v -> upd { it.copy(wakeLock = v) } } }
            item { SwitchRow("Start on boot", "Resume monitoring after the phone restarts", s.startOnBoot) { v -> upd { it.copy(startOnBoot = v) } } }

            item { SectionTitle("Display") }
            item { ChoiceRow("Theme", listOf("system" to "System", "dark" to "Dark", "light" to "Light"), s.theme) { v -> upd { it.copy(theme = v) } } }
            if (Build.VERSION.SDK_INT >= 31) item { SwitchRow("Material You colors", "Use your wallpaper colors", s.dynamicColor) { v -> upd { it.copy(dynamicColor = v) } } }
            item { ChoiceRow("Distance units", listOf("km" to "Kilometers", "mi" to "Miles"), s.units) { v -> upd { it.copy(units = v) } } }
            item { SwitchRow("Show times in UTC", null, s.timeUtc) { v -> upd { it.copy(timeUtc = v) } } }
            item { SwitchRow("24-hour clock", null, s.clock24) { v -> upd { it.copy(clock24 = v) } } }
            item {
                ChoiceRow("Map style", listOf("dark" to "Dark", "light" to "Light", "streets" to "Streets", "satellite" to "Satellite", "terrain" to "Terrain"),
                    s.mapStyle) { v -> upd { it.copy(mapStyle = v) } }
            }
            item { ChoiceRow("Color map dots by", listOf("age" to "Age (hour / day / week)", "magnitude" to "Magnitude"), s.colorBy) { v -> upd { it.copy(colorBy = v) } } }
            item { SwitchRow("3D globe", "Turn off for a flat map", s.globe) { v -> upd { it.copy(globe = v) } } }
            item { SwitchRow("Tectonic plate boundaries", null, s.showPlates) { v -> upd { it.copy(showPlates = v) } } }
            item { MapKeyEditor(s.mapKey) }
            item { SwitchRow("Show deleted events", "Events the source retracted as false detections", s.showDeleted) { v -> upd { it.copy(showDeleted = v) } } }

            item { SectionTitle("App updates") }
            item {
                SwitchRow("Check for updates automatically", "Looks for new TremorTracker releases on GitHub a few times a day",
                    s.autoCheckUpdates) { v -> upd { it.copy(autoCheckUpdates = v) } }
            }
            item { UpdateCheckRow(ctx) }
            item { UpdateBanner(showUpToDate = true) }

            item { SectionTitle("Data") }
            item {
                ChoiceRow("Keep history for", listOf(1, 3, 7, 14, 30).map { it.toString() to "$it days" }, s.retentionDays.toString()) { v ->
                    upd { it.copy(retentionDays = v.toInt()) }
                }
            }
            item { SettingsBackupRow(ctx) }
            item { ActionRow("Clear cached earthquakes", "Reloads everything from the sources") { Repo.clearCache() } }
            item {
                Text(
                    "TremorTracker ${BuildConfig.VERSION_NAME}\nData: U.S. Geological Survey and EMSC Seismic Portal. " +
                        "Plate boundaries: Bird (2003). TremorTracker is not an official warning system — follow local authorities.",
                    Modifier.padding(16.dp), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

private fun openChannelPicker(ctx: Context) {
    val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try { ctx.startActivity(i) } catch (_: Exception) {}
}

@Composable
private fun PermissionCard(ctx: Context, tick: Int) {
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val notifOk = remember(tick) {
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
    val pm = ctx.getSystemService(PowerManager::class.java)
    val batteryOk = remember(tick) { pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true }
    if (notifOk && batteryOk) return
    Column(Modifier.fillMaxWidth().padding(12.dp)) {
        if (!notifOk) {
            Text("Notifications are off — you won't get alerts.", color = Color(0xFFFF453A), fontWeight = FontWeight.Bold)
            Button(onClick = { if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Allow notifications") }
            Spacer(Modifier.height(8.dp))
        }
        if (!batteryOk) {
            Text("For alerts within seconds, let TremorTracker run unrestricted in the background (Samsung puts apps to sleep otherwise).",
                fontSize = 13.sp)
            Button(onClick = {
                @SuppressLint("BatteryLife")
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                try { ctx.startActivity(i) } catch (_: Exception) {
                    try { ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
                }
            }) { Text("Allow background activity") }
        }
    }
}

@Composable
private fun SettingsBackupRow(ctx: Context) {
    var msg by remember { mutableStateOf<String?>(null) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) msg = try {
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(Repo.prefs.exportJson().toByteArray()) }
            "Settings exported."
        } catch (e: Exception) { "Couldn't export: ${e.message}" }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) msg = try {
            val text = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() } ?: error("empty file")
            Repo.prefs.importJson(text)
            MonitorService.sync(ctx)
            "Settings imported and applied."
        } catch (e: Exception) { "Couldn't import: ${e.message}" }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("Your settings", fontSize = 16.sp)
        Text("Kept across updates automatically. Export a copy to move to a new phone or before reinstalling.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
            OutlinedButton(onClick = { exporter.launch("QuakeForge-settings.json") }) { Text("Export") }
            OutlinedButton(onClick = { importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }) { Text("Import") }
        }
        msg?.let { Text(it, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary) }
    }
}

@Composable
private fun UpdateCheckRow(ctx: Context) {
    val scope = rememberCoroutineScope()
    ActionRow("Check for updates now", "Installed version ${BuildConfig.VERSION_NAME}") {
        scope.launch { Updater.check(ctx.applicationContext, notify = false) }
    }
}

@Composable
private fun MapKeyEditor(current: String) {
    var key by remember(current) { mutableStateOf(current) }
    val ctx = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("MapTiler API key (optional)", fontSize = 16.sp)
        Text("Without a key the free Esri map is used. A free MapTiler key unlocks MapTiler's map styles.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Paste key") })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { upd { it.copy(mapKey = key.trim()) } }, enabled = key.trim() != current) { Text("Save key") }
            TextButton(onClick = {
                try {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://cloud.maptiler.com/account/keys/"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {}
            }) { Text("Get a free key") }
            if (current.isNotEmpty()) TextButton(onClick = { key = ""; upd { it.copy(mapKey = "") } }) { Text("Remove") }
        }
    }
}

@Composable
fun SwitchRow(title: String, subtitle: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!checked) }.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            if (subtitle != null) Text(subtitle, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
fun ActionRow(title: String, subtitle: String?, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(title, fontSize = 16.sp)
        if (subtitle != null) Text(subtitle, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun MagSlider(title: String, value: Double, min: Double, max: Double, onChange: (Double) -> Unit) {
    var v by remember(value) { mutableFloatStateOf(value.toFloat()) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row {
            Text(title, Modifier.weight(1f), fontSize = 16.sp)
            Text("M${fmtMag(v.toDouble())}+", fontWeight = FontWeight.Bold, color = magColor(v.toDouble()))
        }
        val steps = (((max - min) / 0.5).roundToInt() - 1).coerceAtLeast(0)
        Slider(
            value = v, onValueChange = { v = ((it * 2).roundToInt() / 2f) },
            onValueChangeFinished = { onChange(v.toDouble()) },
            valueRange = min.toFloat()..max.toFloat(), steps = steps,
        )
    }
}

@Composable
fun ChoiceRow(title: String, options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = options.firstOrNull { it.first == current }?.second ?: current
    Column(Modifier.fillMaxWidth().clickable { open = true }.padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(title, fontSize = 16.sp)
        Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = {
                Column {
                    for ((k, l) in options) {
                        Row(Modifier.fillMaxWidth().clickable { onPick(k); open = false }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = k == current, onClick = { onPick(k); open = false })
                            Text(l)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } },
        )
    }
}

@Composable
private fun TimeRow(ctx: Context, title: String, minuteOfDay: Int, onPick: (Int) -> Unit) {
    val label = String.format(Locale.US, "%02d:%02d", minuteOfDay / 60, minuteOfDay % 60)
    ActionRow(title, label) {
        TimePickerDialog(ctx, { _, h, m -> onPick(h * 60 + m) }, minuteOfDay / 60, minuteOfDay % 60, true).show()
    }
}

@Composable
private fun LocationEditor(ctx: Context, s: AppSettings) {
    val r = s.rules
    var lat by remember(r.homeLat) { mutableStateOf(r.homeLat?.let { String.format(Locale.US, "%.5f", it) } ?: "") }
    var lon by remember(r.homeLon) { mutableStateOf(r.homeLon?.let { String.format(Locale.US, "%.5f", it) } ?: "") }
    var name by remember(s.homeName) { mutableStateOf(s.homeName) }
    var msg by remember { mutableStateOf<String?>(null) }

    fun save(la: Double?, lo: Double?) {
        upd { it.copy(homeName = name.trim(), rules = it.rules.copy(homeLat = la, homeLon = lo)) }
    }

    val locLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            locate(ctx) { loc ->
                if (loc == null) msg = "Couldn't get a location fix. Make sure Location is on, or enter coordinates."
                else {
                    lat = String.format(Locale.US, "%.5f", loc.latitude); lon = String.format(Locale.US, "%.5f", loc.longitude)
                    save(loc.latitude, loc.longitude)
                    msg = "Home set to your current location."
                }
            }
        } else msg = "Location permission denied. You can still type coordinates."
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text("Used for distances, “Near home” filtering and local alerts. It never leaves your phone.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name (optional)") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(lat, { lat = it }, Modifier.weight(1f), label = { Text("Latitude") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text))
            OutlinedTextField(lon, { lon = it }, Modifier.weight(1f), label = { Text("Longitude") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
            Button(onClick = { locLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION) }) { Text("Use my location") }
            OutlinedButton(onClick = {
                val la = lat.trim().toDoubleOrNull(); val lo = lon.trim().toDoubleOrNull()
                msg = if (la == null || lo == null || la !in -90.0..90.0 || lo !in -180.0..180.0) {
                    "Latitude must be −90…90 and longitude −180…180."
                } else { save(la, lo); "Saved." }
            }) { Text("Save") }
            TextButton(onClick = { lat = ""; lon = ""; save(null, null); msg = "Home cleared." }) { Text("Clear") }
        }
        msg?.let { Text(it, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary) }
    }
}

@SuppressLint("MissingPermission")
private fun locate(ctx: Context, cb: (Location?) -> Unit) {
    val lm = ctx.getSystemService(LocationManager::class.java) ?: return cb(null)
    try {
        val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        if (Build.VERSION.SDK_INT >= 30 && providers.isNotEmpty()) {
            lm.getCurrentLocation(providers.first(), null, ContextCompat.getMainExecutor(ctx)) { loc ->
                cb(loc ?: providers.firstNotNullOfOrNull { lm.getLastKnownLocation(it) })
            }
        } else {
            cb(providers.firstNotNullOfOrNull { lm.getLastKnownLocation(it) })
        }
    } catch (_: Exception) {
        cb(null)
    }
}
