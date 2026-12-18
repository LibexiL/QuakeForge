package com.libexil.quakeforge.data

import android.util.Log
import com.libexil.quakeforge.BuildConfig
import com.libexil.quakeforge.core.DAY
import com.libexil.quakeforge.core.HOUR
import com.libexil.quakeforge.core.MINUTE
import com.libexil.quakeforge.core.Parse
import com.libexil.quakeforge.core.Solution
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min

private const val TAG = "QF.Sources"
private val UA = "QuakeForge-Android/${BuildConfig.VERSION_NAME} (+https://github.com/LibexiL/QuakeForge)"

object Net {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("User-Agent", UA).build())
            }
            .build()
    }

    val wsClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(25, TimeUnit.SECONDS)   // dead connections are detected and reconnected
            .build()
    }
}

suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) { cont.resume(response) }
        override fun onFailure(call: Call, e: IOException) { if (!cont.isCancelled) cont.resumeWithException(e) }
    })
    cont.invokeOnCancellation { try { cancel() } catch (_: Throwable) {} }
}

/** Polls the USGS GeoJSON summary feeds with conditional requests and backoff. */
class UsgsPoller(
    private val onDoc: suspend (feed: String, doc: Parse.UsgsDoc, windowMs: Long) -> Unit,
    private val onStatus: (ok: Boolean, msg: String) -> Unit,
    private val hourInterval: () -> Int,
) {
    private class Feed(val name: String, val file: String, val windowMs: Long, val interval: () -> Int) {
        var etag: String? = null
        var lastModified: String? = null
        var fails = 0
    }

    val refresh = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Wakes only the live-catalog check (e.g. EMSC just pushed a quake). */
    val kickLive = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    // "live" asks USGS's live catalog what changed since the last check: summary feeds are only
    // rebuilt about once a minute (and cached), so this gets new quakes and revisions up to a minute sooner.
    private val feeds = listOf(
        Feed("week", "all_week.geojson", 7 * DAY) { 1800 },
        Feed("day", "all_day.geojson", DAY) { 120 },
        Feed("hour", "all_hour.geojson", HOUR) { 60 },
        Feed("live", "", HOUR, hourInterval),
    )
    @Volatile private var liveSince = 0L

    fun start(scope: CoroutineScope): Job = scope.launch {
        for ((i, f) in feeds.withIndex()) {
            launch {
                delay(i * 1200L)
                while (isActive) {
                    fetch(f)
                    val base = f.interval().coerceAtLeast(5)
                    val wait = if (f.fails == 0) base else min(300, base * (1 shl min(f.fails, 6)))
                    if (f.name == "week") delay(wait * 1000L)
                    else if (f.name == "live") withTimeoutOrNull(wait * 1000L) {
                        kotlinx.coroutines.flow.merge(refresh, kickLive).first()
                    }
                    else withTimeoutOrNull(wait * 1000L) { refresh.first() }
                }
            }
        }
    }

    suspend fun fetchOnce(name: String) { feeds.firstOrNull { it.name == name }?.let { fetch(it) } }

    private fun liveUrl(): String {
        val since = (if (liveSince > 0) liveSince else System.currentTimeMillis() - 20 * MINUTE) - 2 * MINUTE
        val iso = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(since))
        return "https://earthquake.usgs.gov/fdsnws/event/1/query?format=geojson&orderby=time&limit=1000&updatedafter=$iso"
    }

    private suspend fun fetch(f: Feed) {
        try {
            val url = if (f.name == "live") liveUrl() else "https://earthquake.usgs.gov/earthquakes/feed/v1.0/summary/${f.file}"
            val rb = Request.Builder().url(url)
            f.etag?.let { rb.header("If-None-Match", it) }
            f.lastModified?.let { rb.header("If-Modified-Since", it) }
            Net.client.newCall(rb.build()).await().use { resp ->
                if (resp.code == 304 || (resp.code == 204 && f.name == "live")) {
                    if (f.name == "live") liveSince = System.currentTimeMillis() - 30_000
                    f.fails = 0
                    onStatus(true, "up to date")
                    return
                }
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val body = resp.body?.string() ?: throw IOException("empty body")
                val doc = Parse.usgsCollection(body)
                if (f.name == "live") {
                    liveSince = (doc.generated ?: System.currentTimeMillis()) - 30_000
                    f.fails = 0
                    onStatus(true, "live")
                    if (doc.solutions.isNotEmpty()) onDoc(f.name, doc, f.windowMs)
                    return
                }
                f.etag = resp.header("ETag")
                f.lastModified = resp.header("Last-Modified")
                f.fails = 0
                onStatus(true, "${f.name}: ${doc.solutions.size}")
                onDoc(f.name, doc, f.windowMs)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            f.fails++
            Log.w(TAG, "USGS ${f.name} failed (${f.fails}): $e")
            onStatus(false, e.message ?: e.javaClass.simpleName)
        }
    }
}

/** EMSC Seismic Portal real-time websocket with automatic reconnect + FDSN backfill. */
class EmscStream(
    private val onSolution: suspend (Solution) -> Unit,
    private val onBackfill: suspend (List<Solution>) -> Unit,
    private val onStatus: (ok: Boolean, msg: String) -> Unit,
    private val launcher: CoroutineScope,
) {
    @Volatile var lastMessage = 0L
        private set

    fun start(scope: CoroutineScope): Job = scope.launch {
        launch {
            backfill(System.currentTimeMillis() - DAY)
            while (isActive) {
                delay(10 * MINUTE)
                backfill(System.currentTimeMillis() - 2 * HOUR)
            }
        }
        launch {
            var fails = 0
            var disconnectedAt = 0L
            while (isActive) {
                val closed = CompletableDeferred<Unit>()
                var opened = false
                val ws = Net.wsClient.newWebSocket(
                    Request.Builder().url("wss://www.seismicportal.eu/standing_order/websocket").build(),
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            opened = true
                            onStatus(true, "live")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            lastMessage = System.currentTimeMillis()
                            val (_, sol) = Parse.emscMessage(text)
                            if (sol != null) launcher.launch { onSolution(sol) }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.complete(Unit) }
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            Log.w(TAG, "EMSC websocket failure: $t")
                            closed.complete(Unit)
                        }
                    },
                )
                try {
                    closed.await()
                } finally {
                    ws.cancel()
                }
                if (opened) {
                    fails = 0
                    disconnectedAt = System.currentTimeMillis()
                } else fails++
                val wait = min(60, 1 shl min(fails, 6)).toLong()
                onStatus(false, "reconnecting in ${wait}s")
                delay(wait * 1000)
                if (disconnectedAt > 0) {
                    val since = disconnectedAt - 10 * MINUTE
                    disconnectedAt = 0
                    launch { backfill(since) }
                }
            }
        }
    }

    private suspend fun backfill(sinceMs: Long) {
        try {
            val start = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(sinceMs))
            val url = "https://www.seismicportal.eu/fdsnws/event/1/query?format=json&limit=2500&orderby=time&start=$start"
            Net.client.newCall(Request.Builder().url(url).build()).await().use { resp ->
                if (resp.code == 204) return
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val sols = Parse.emscCollection(resp.body?.string() ?: return)
                if (sols.isNotEmpty()) onBackfill(sols)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "EMSC backfill failed: $e")
        }
    }
}
