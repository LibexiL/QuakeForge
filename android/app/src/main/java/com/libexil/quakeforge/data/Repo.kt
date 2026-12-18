package com.libexil.quakeforge.data

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import com.libexil.quakeforge.core.Alert
import com.libexil.quakeforge.core.AlertEngine
import com.libexil.quakeforge.core.Catalog
import com.libexil.quakeforge.core.Change
import com.libexil.quakeforge.core.DAY
import com.libexil.quakeforge.core.Event
import com.libexil.quakeforge.core.Parse
import com.libexil.quakeforge.core.Revision
import com.libexil.quakeforge.core.Solution
import com.libexil.quakeforge.core.TrackRules
import com.libexil.quakeforge.core.idsIn
import com.libexil.quakeforge.core.pickTrackTarget
import com.libexil.quakeforge.notify.Notifier
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.time.LocalTime

/** Immutable snapshot of an event, safe to hand to the UI thread. */
data class SourceUi(val source: String, val sid: String, val mag: Double?, val magType: String, val url: String, val net: String)

data class QuakeUi(
    val key: String,
    val mag: Double?,
    val magType: String,
    val place: String,
    val time: Long,
    val lat: Double,
    val lon: Double,
    val depth: Double?,
    val source: String,
    val status: String,
    val sources: List<SourceUi>,
    val revisions: List<Revision>,
    val revisionCount: Int,
    val deleted: Boolean,
    val tsunami: Boolean,
    val alert: String?,
    val felt: Int?,
    val mmi: Double?,
    val eventType: String,
    val firstSeen: Long,
    val lastChange: Long,
    val usgsUrl: String?,
    val emscUrl: String?,
)

private fun Event.toUi(): QuakeUi {
    val p = pref
    val u = solutions["USGS"]
    return QuakeUi(
        key = key, mag = mag, magType = p.magType, place = place, time = time, lat = p.lat, lon = p.lon,
        depth = p.depth, source = p.source, status = p.status,
        sources = solutions.values.map { SourceUi(it.source, it.sid, it.mag, it.magType, it.url, it.net) },
        revisions = revisions.toList(), revisionCount = revisionCount, deleted = deleted, tsunami = tsunami,
        alert = alert, felt = u?.felt, mmi = u?.mmi, eventType = p.eventType, firstSeen = firstSeen,
        lastChange = lastChange, usgsUrl = u?.url, emscUrl = solutions["EMSC"]?.url,
    )
}

/** A request for the map to fly to a quake (seq makes repeated requests distinct). */
data class TrackRequest(val key: String, val lat: Double, val lon: Double, val mag: Double?, val place: String,
                        val at: Long, val seq: Long)

data class SourceStatus(val ok: Boolean? = null, val msg: String = "connecting…", val lastOk: Long = 0)

@SuppressLint("StaticFieldLeak") // holds the application context only
object Repo {
    private const val TAG = "QF.Repo"
    private lateinit var app: Context
    lateinit var prefs: Prefs
        private set

    private val handler = CoroutineExceptionHandler { _, e -> Log.e(TAG, "Uncaught", e) }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val serial = Dispatchers.IO.limitedParallelism(1)   // all catalog access is serialized here

    private val catalog = Catalog()
    private val alertEngine = AlertEngine(com.libexil.quakeforge.core.AlertRules())

    private val _events = MutableStateFlow<List<QuakeUi>>(emptyList())
    val events: StateFlow<List<QuakeUi>> = _events.asStateFlow()
    private val _usgs = MutableStateFlow(SourceStatus())
    val usgs: StateFlow<SourceStatus> = _usgs.asStateFlow()
    private val _emsc = MutableStateFlow(SourceStatus())
    val emsc: StateFlow<SourceStatus> = _emsc.asStateFlow()
    private val _lastAlert = MutableStateFlow<Alert?>(null)
    val lastAlert: StateFlow<Alert?> = _lastAlert.asStateFlow()
    private val _track = MutableStateFlow<TrackRequest?>(null)
    val track: StateFlow<TrackRequest?> = _track.asStateFlow()
    private val tracked = LinkedHashSet<String>()
    private var trackSeq = 0L
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    @Volatile private var dirty = false
    private var snapshotJob: Job? = null
    private var sourcesJob: Job? = null
    private var poller: UsgsPoller? = null
    private val users = HashSet<String>()
    private var initialized = false
    @Volatile var pausedUntil = 0L

    private val cacheFile by lazy { File(app.filesDir, "events.json") }
    private val stateFile by lazy { File(app.filesDir, "alert_state.json") }

    @Synchronized
    fun init(ctx: Context) {
        if (initialized) return
        initialized = true
        app = ctx.applicationContext
        prefs = Prefs(app)
        alertEngine.rules = prefs.value.rules
        catalog.retentionMs = (prefs.value.retentionDays + 1) * DAY
        scope.launch(serial) {
            try {
                if (cacheFile.exists()) catalog.load(JSONObject(cacheFile.readText()))
                if (stateFile.exists()) alertEngine.loadState(JSONObject(stateFile.readText()))
                catalog.prune(System.currentTimeMillis())
            } catch (e: Exception) {
                Log.e(TAG, "Cache load failed; starting fresh", e)
                catalog.clear()
            }
            publishSnapshot()
        }
        // settings that affect the engine
        scope.launch {
            prefs.state.map { Triple(it.rules, it.retentionDays, it.emscEnabled) }.distinctUntilChanged().drop(1).collect { (rules, ret, _) ->
                withContext(serial) {
                    alertEngine.rules = rules
                    catalog.retentionMs = (ret + 1) * DAY
                }
                restartSourcesIfRunning()
            }
        }
        scope.launch {
            while (true) {
                delay(20_000)
                saveIfDirty()
            }
        }
        scope.launch {
            while (true) {
                delay(30 * 60_000L)
                withContext(serial) {
                    if (catalog.prune(System.currentTimeMillis()).isNotEmpty()) {
                        alertEngine.forgetMissing(catalog.events.keys.toSet())
                        dirty = true
                        publishSnapshot()
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ sources
    /** Sources run while at least one user (UI, service, worker) holds them. */
    @Synchronized
    fun acquire(user: String) {
        val wasUi = "ui" in users
        users.add(user)
        if (sourcesJob == null) startSources()
        else if (!wasUi && user == "ui") poller?.refresh?.tryEmit(Unit)
    }

    @Synchronized
    fun release(user: String) {
        users.remove(user)
        if (users.isEmpty()) stopSources()
    }

    @Synchronized
    private fun restartSourcesIfRunning() {
        if (sourcesJob != null) { stopSources(); startSources() }
    }

    private fun hourInterval(): Int {
        val s = prefs.value
        val ui = synchronized(this) { "ui" in users }
        return if (ui) s.fgIntervalS else s.bgIntervalS
    }

    private fun startSources() {
        val job = SupervisorJob()
        val sc = CoroutineScope(scope.coroutineContext + job)
        val p = UsgsPoller(
            onDoc = { feed, doc, window -> applyUsgs(feed, doc, window) },
            onStatus = { ok, msg ->
                val now = System.currentTimeMillis()
                _usgs.value = SourceStatus(ok, msg, if (ok) now else _usgs.value.lastOk)
                if (ok) _refreshing.value = false
            },
            hourInterval = ::hourInterval,
        )
        poller = p
        p.start(sc)
        if (prefs.value.emscEnabled) {
            EmscStream(
                onSolution = { applyEmsc(it) },
                onBackfill = { applyBatch(it) },
                onStatus = { ok, msg ->
                    _emsc.value = SourceStatus(ok, msg, if (ok) System.currentTimeMillis() else _emsc.value.lastOk)
                },
                launcher = sc,
            ).start(sc)
        } else {
            _emsc.value = SourceStatus(null, "off")
        }
        sourcesJob = job
    }

    private fun stopSources() {
        sourcesJob?.cancel()
        sourcesJob = null
        poller = null
        scope.launch { saveIfDirty() }
    }

    fun refreshNow() {
        _refreshing.value = true
        val p = poller
        if (p != null) p.refresh.tryEmit(Unit) else scope.launch { pollOnce() }
        scope.launch { delay(15_000); _refreshing.value = false }
    }

    /** One-shot fetch used by the background watchdog when the service can't run. */
    suspend fun pollOnce() {
        val p = UsgsPoller({ f, d, w -> applyUsgs(f, d, w) }, { ok, m -> _usgs.value = SourceStatus(ok, m, if (ok) System.currentTimeMillis() else _usgs.value.lastOk) }, { 60 })
        p.fetchOnce("live")
        p.fetchOnce("hour")
        _refreshing.value = false
        saveIfDirty()
    }

    // --------------------------------------------------------------- input
    private suspend fun applyUsgs(feed: String, doc: Parse.UsgsDoc, windowMs: Long) = withContext(serial) {
        val now = System.currentTimeMillis()
        val changes = ArrayList(catalog.upsertMany(doc.solutions, now))
        val gen = doc.generated
        if (feed == "day" && gen != null) {
            changes.addAll(catalog.reconcileUsgs(idsIn(doc.solutions), gen - windowMs, gen, now))
        }
        publish(changes, now)
    }

    @Volatile private var lastKick = 0L

    /** EMSC pushed something: USGS often has its own solution moments later, so check right away. */
    private fun kickUsgs() {
        val now = System.currentTimeMillis()
        if (now - lastKick < 5000) return
        lastKick = now
        poller?.kickLive?.tryEmit(Unit)
    }

    private suspend fun applyEmsc(sol: Solution) = withContext(serial) {
        kickUsgs()
        val now = System.currentTimeMillis()
        catalog.upsert(sol, now)?.let { publish(listOf(it), now) }
    }

    private suspend fun applyBatch(sols: List<Solution>) = withContext(serial) {
        val now = System.currentTimeMillis()
        publish(catalog.upsertMany(sols, now), now)
    }

    /** Must run on [serial]. */
    private fun publish(changes: List<Change>, now: Long) {
        if (changes.isEmpty()) return
        dirty = true
        val urgent = changes.any { (it.kind == "new" || it.kind == "revised") && now - it.event.time < 6 * 3_600_000L }
        scheduleSnapshot(if (urgent) 0 else 100)
        try {
            val s = prefs.value
            val r = s.rules
            val tr = TrackRules(s.trackEnabled, s.trackMinMag, s.trackNearOnly, r.homeLat, r.homeLon,
                r.localRadiusKm, s.trackOnRevision, r.earthquakesOnly)
            pickTrackTarget(changes, tr, now, tracked)?.let { c ->
                val ev = c.event
                tracked.add(ev.key)
                if (tracked.size > 500) tracked.iterator().let { repeat(300) { _ -> it.next(); it.remove() } }
                _track.value = TrackRequest(ev.key, ev.lat, ev.lon, ev.mag, ev.place, now, ++trackSeq)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Auto-track failed", e)
        }
        try {
            val t = LocalTime.now()
            var alerts = alertEngine.evaluate(changes, now, t.hour * 60 + t.minute)
            if (alerts.isNotEmpty() && now < pausedUntil) alerts = emptyList()
            if (alerts.isNotEmpty()) {
                _lastAlert.value = alerts.maxByOrNull { it.mag ?: -9.0 }
                Notifier.postAlerts(app, alerts, prefs.value)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Alert evaluation failed", e)
        }
    }

    private fun scheduleSnapshot(delayMs: Long) {
        if (snapshotJob?.isActive == true && delayMs > 0) return
        snapshotJob?.cancel()
        snapshotJob = scope.launch(serial) {
            if (delayMs > 0) delay(delayMs)
            publishSnapshot()
        }
    }

    private fun publishSnapshot() {
        _events.value = catalog.events.values.map { it.toUi() }.sortedByDescending { it.time }
    }

    fun clearCache() = scope.launch(serial) {
        catalog.clear()
        alertEngine.notified.clear()
        dirty = true
        publishSnapshot()
        saveIfDirtyLocked()
        restartSourcesIfRunning()
    }

    suspend fun saveIfDirty() = withContext(serial) { saveIfDirtyLocked() }

    private fun saveIfDirtyLocked() {
        if (!dirty) return
        try {
            atomicWrite(cacheFile, catalog.toJson().toString())
            atomicWrite(stateFile, alertEngine.stateJson().toString())
            dirty = false
        } catch (e: Exception) {
            Log.e(TAG, "Save failed", e)
        }
    }

    private fun atomicWrite(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    fun clearLastAlert() { _lastAlert.value = null }

    fun isRunning(): Boolean = synchronized(this) { sourcesJob != null }
    fun hasUser(u: String): Boolean = synchronized(this) { u in users }
}
