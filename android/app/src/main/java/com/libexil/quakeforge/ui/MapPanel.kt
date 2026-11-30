package com.libexil.quakeforge.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import com.libexil.quakeforge.data.AppSettings
import com.libexil.quakeforge.data.QuakeUi
import com.libexil.quakeforge.data.TrackRequest
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "QF.Map"

/** Where the interactive map was looking, so it can reopen at the same spot. */
data class MapCamera(val lat: Double, val lon: Double, val zoom: Double, val bearing: Double, val pitch: Double)

/** A one-shot request for the Map tab to fly to a quake (seq makes repeats distinct). */
data class FocusRequest(val key: String, val lat: Double, val lon: Double, val seq: Long)

/** State shared by every visit to the Map tab (survives the screen being rebuilt). */
object MapUi {
    @Volatile var camera: MapCamera? = null
    @Volatile var handledTrackSeq = 0L   // each auto-track request is acted on exactly once
    val focus = kotlinx.coroutines.flow.MutableStateFlow<FocusRequest?>(null)
    private var seq = 0L
    fun requestFocus(q: QuakeUi) { focus.value = FocusRequest(q.key, q.lat, q.lon, ++seq) }
}

/** Called from JavaScript (the shared MapLibre globe page). */
class MapBridge(
    private val onSelect: State<(String?) -> Unit>,
    private val ready: MutableState<Boolean>,
    private val saveCamera: Boolean,
) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun select(key: String?) {
        main.post { onSelect.value(key?.takeIf { it.isNotEmpty() }) }
    }

    @JavascriptInterface
    fun camera(lat: Double, lon: Double, zoom: Double, bearing: Double, pitch: Double) {
        if (saveCamera) MapUi.camera = MapCamera(lat, lon, zoom, bearing, pitch)
    }

    @JavascriptInterface
    fun ready() {
        main.post { ready.value = true }
    }
}

private fun eventsJson(events: List<QuakeUi>): String {
    val arr = JSONArray()
    for (e in events) {
        arr.put(JSONObject().apply {
            put("k", e.key); put("la", e.lat); put("lo", e.lon); put("m", e.mag ?: JSONObject.NULL)
            put("t", e.time); put("d", e.depth ?: JSONObject.NULL); put("p", e.place); put("dl", e.deleted)
        })
    }
    return arr.toString()
}

private fun optionsJson(s: AppSettings): String {
    val r = s.rules
    val o = JSONObject().apply {
        put("style", s.mapStyle); put("colorBy", s.colorBy); put("plates", s.showPlates)
        put("units", s.units); put("globe", s.globe); put("key", s.mapKey.trim())
        val la = r.homeLat
        val lo = r.homeLon
        if (la != null && lo != null) {
            put("home", JSONArray().apply {
                put(la); put(lo); put(if (r.localEnabled || s.nearOnly) r.localRadiusKm else 0.0)
            })
        } else put("home", JSONObject.NULL)
    }
    return o.toString()
}

/** Interactive MapLibre globe (shared with the desktop app), hosted in a WebView. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun QuakeMap(
    modifier: Modifier,
    events: List<QuakeUi>,
    settings: AppSettings,
    selected: String?,
    onSelect: (String?) -> Unit,
    focus: QuakeUi? = null,
    initialZoom: Double = 1.3,
    interactive: Boolean = true,
    track: TrackRequest? = null,
    resetSeq: Int = 0,
    fly: FocusRequest? = null,
    onFlyDone: () -> Unit = {},
    onTrackDone: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var generation by remember { mutableIntStateOf(0) }   // bumps when the renderer must be recreated
    val ready = remember(generation) { mutableStateOf(false) }
    val onSelectState = rememberUpdatedState(onSelect)

    val web = remember(generation) {
        WebView(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(Color.BLACK)
            val ws = this.settings      // WebView settings (not the app's AppSettings parameter)
            ws.javaScriptEnabled = true
            ws.domStorageEnabled = true
            ws.allowFileAccess = false
            ws.allowContentAccess = false
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            val loader = WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(ctx))
                .build()
            webViewClient = object : WebViewClientCompat() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    loader.shouldInterceptRequest(request.url)

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    Log.w(TAG, "Map renderer gone (crash=${detail.didCrash()}, prio=${detail.rendererPriorityAtExit()}); recreating")
                    Handler(Looper.getMainLooper()).post { generation++ }
                    return true   // never take the app down with it
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                    Log.i("QF.MapJS", "${m.messageLevel()} ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
                    return true
                }
            }
            addJavascriptInterface(MapBridge(onSelectState, ready, saveCamera = interactive), "Android")
            val q = StringBuilder("https://appassets.androidplatform.net/assets/map.html?z0=$initialZoom")
            q.append("&mobile=1")
            if (!interactive) q.append("&static=1")
            val cam = MapUi.camera
            when {
                focus != null -> q.append("&lat=${focus.lat}&lon=${focus.lon}")
                fly != null -> q.append("&lat=${fly.lat}&lon=${fly.lon}&zoom=${maxOf(cam?.zoom ?: 0.0, 4.0)}")
                interactive && cam != null ->
                    q.append("&lat=${cam.lat}&lon=${cam.lon}&zoom=${cam.zoom}&bearing=${cam.bearing}&pitch=${cam.pitch}")
            }
            loadUrl(q.toString())
        }
    }

    DisposableEffect(web, lifecycle) {
        // Only ever *resume* the WebView. Pausing it from a screen's lifecycle can leave it
        // permanently not drawing (black) while its JavaScript keeps running.
        val obs = LifecycleEventObserver { _, ev ->
            Log.i(TAG, "lifecycle $ev")
            if (ev == Lifecycle.Event.ON_RESUME) web.onResume()
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }

    // key(generation): a recreated WebView (after a renderer crash) must actually replace the old one.
    // onRelease: destroy only once the view has been detached - destroying an attached WebView can
    // leave a stuck black surface and take down the renderer other map views share.
    key(generation) {
        AndroidView(
            factory = { web },
            modifier = modifier,
            onRelease = { v ->
                try {
                    v.stopLoading()
                    v.removeJavascriptInterface("Android")
                    (v.parent as? ViewGroup)?.removeView(v)
                    v.post { try { v.destroy() } catch (_: Exception) {} }
                } catch (_: Exception) {}
            },
        )
    }

    val isReady = ready.value
    val evJson = remember(events) { eventsJson(events) }
    val optJson = remember(settings) { optionsJson(settings) }

    LaunchedEffect(web, isReady, optJson) {
        if (isReady) web.evaluateJavascript("QF.setOptions($optJson)", null)
    }
    LaunchedEffect(web, isReady, evJson) {
        if (isReady) web.evaluateJavascript("QF.setEvents($evJson)", null)
    }
    LaunchedEffect(web, isReady, selected) {
        if (isReady) web.evaluateJavascript("QF.select(${JSONObject.quote(selected ?: "")}, false)", null)
    }
    LaunchedEffect(web, isReady, track?.seq) {
        val t = track ?: return@LaunchedEffect
        if (!isReady || !interactive) return@LaunchedEffect
        delay(600)   // let the new quake reach the map first
        val respect = settings.trackRespectUser
        web.evaluateJavascript("QF.track(${JSONObject.quote(t.key)}, ${t.lat}, ${t.lon}, ${settings.trackZoom}, $respect)", null)
        if (settings.trackReturnS > 0) {
            delay(settings.trackReturnS * 1000L + 2500)
            web.evaluateJavascript("QF.overview($respect)", null)
        }
        onTrackDone()
    }
    LaunchedEffect(web, isReady, resetSeq) {
        if (isReady && resetSeq > 0) web.evaluateJavascript("QF.fitAll()", null)
    }
    LaunchedEffect(web, isReady, fly?.seq) {
        val f = fly ?: return@LaunchedEffect
        if (!isReady) return@LaunchedEffect
        web.evaluateJavascript("QF.select(${JSONObject.quote(f.key)}, true)", null)
        onFlyDone()   // one-shot: a rebuilt map must not fly here again
    }
}
