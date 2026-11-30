package com.libexil.quakeforge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.view.MotionEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.libexil.quakeforge.data.AppSettings
import com.libexil.quakeforge.data.QuakeUi
import org.json.JSONArray
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.Projection
import org.osmdroid.views.overlay.CopyrightOverlay
import org.osmdroid.views.overlay.Overlay
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

private fun carto(name: String, path: String): ITileSource = XYTileSource(
    name, 1, 19, 256, ".png",
    arrayOf("a", "b", "c", "d").map { "https://$it.basemaps.cartocdn.com/$path/" }.toTypedArray(),
    "© OpenStreetMap contributors © CARTO",
)

private class EsriSource(name: String, service: String) : OnlineTileSourceBase(
    name, 1, 18, 256, "",
    arrayOf("https://server.arcgisonline.com/ArcGIS/rest/services/$service/MapServer/tile/"), "Tiles © Esri",
) {
    override fun getTileURLString(pMapTileIndex: Long): String =
        baseUrl + MapTileIndex.getZoom(pMapTileIndex) + "/" + MapTileIndex.getY(pMapTileIndex) + "/" + MapTileIndex.getX(pMapTileIndex)
}

private val SOURCES: Map<String, ITileSource> by lazy {
    mapOf(
        "dark" to carto("CartoDark", "dark_all"),
        "light" to carto("CartoLight", "light_all"),
        "streets" to carto("CartoVoyager", "rastertiles/voyager"),
        "satellite" to EsriSource("EsriImagery", "World_Imagery"),
        "terrain" to EsriSource("EsriTopo", "World_Topo_Map"),
    )
}

object PlateData {
    @Volatile private var cache: List<DoubleArray>? = null

    /** Each line is a flat array lat0, lon0, lat1, lon1, ... */
    fun get(ctx: Context): List<DoubleArray> {
        cache?.let { return it }
        val out = ArrayList<DoubleArray>()
        try {
            val arr = JSONArray(ctx.assets.open("plates.json").bufferedReader().use { it.readText() })
            for (i in 0 until arr.length()) {
                val line = arr.getJSONArray(i)
                val d = DoubleArray(line.length() * 2)
                for (j in 0 until line.length()) {
                    val p = line.getJSONArray(j)
                    d[j * 2] = p.getDouble(0); d[j * 2 + 1] = p.getDouble(1)
                }
                out.add(d)
            }
        } catch (_: Exception) {}
        cache = out
        return out
    }
}

class QuakeOverlay(private val density: Float) : Overlay() {
    var events: List<QuakeUi> = emptyList()
        set(v) { field = v.sortedByDescending { it.mag ?: 0.0 } }
    var settings: AppSettings = AppSettings()
    var selected: String? = null
    var plates: List<DoubleArray> = emptyList()
    var onSelect: (String?) -> Unit = {}
    var tappable = true

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = density; color = 0x8C000000.toInt()
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.5f * density; color = 0xFFFFFFFF.toInt()
    }
    private val fresh = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f * density; color = 0xFFFF3B30.toInt()
    }
    private val plate = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.2f * density; color = 0x8CFF6B6B.toInt()
    }
    private val home = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xFF0A84FF.toInt() }
    private val homeRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.5f * density; color = 0xAA64D2FF.toInt()
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(6 * density, 6 * density), 0f)
    }
    private val pt = Point()
    private val path = Path()

    fun radiusPx(m: Double?): Float = min(42f, (2.5 + 1.25 * 1.62.pow(max(0.0, m ?: 0.0))).toFloat()) * density * 0.9f

    override fun draw(c: Canvas, pj: Projection) {
        if (plates.isNotEmpty()) {
            for (line in plates) {
                path.reset()
                var i = 0
                while (i < line.size) {
                    pj.toPixels(GeoPoint(line[i], line[i + 1]), pt)
                    if (i == 0) path.moveTo(pt.x.toFloat(), pt.y.toFloat()) else path.lineTo(pt.x.toFloat(), pt.y.toFloat())
                    i += 2
                }
                c.drawPath(path, plate)
            }
        }
        val r = settings.rules
        if (r.homeLat != null && r.homeLon != null) {
            pj.toPixels(GeoPoint(r.homeLat, r.homeLon), pt)
            if (r.localEnabled || settings.nearOnly) {
                val px = pj.metersToPixels((r.localRadiusKm * 1000).toFloat())
                c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), px, homeRing)
            }
        }
        val now = System.currentTimeMillis()
        for (e in events) {
            pj.toPixels(GeoPoint(e.lat, e.lon), pt)
            val rad = radiusPx(e.mag)
            fill.color = if (settings.colorBy == "magnitude") magColorInt(e.mag) else ageColorInt(e.time, now)
            fill.alpha = if (e.deleted) 40 else 185
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad, fill)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad, stroke)
            if (now - e.time < 15 * 60_000 && (e.mag ?: 0.0) >= 2.5 && !e.deleted) {
                c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), rad + 5 * density, fresh)
            }
        }
        val sel = selected?.let { k -> events.firstOrNull { it.key == k } }
        if (sel != null) {
            pj.toPixels(GeoPoint(sel.lat, sel.lon), pt)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), radiusPx(sel.mag) + 6 * density, ring)
        }
        if (r.homeLat != null && r.homeLon != null) {
            pj.toPixels(GeoPoint(r.homeLat, r.homeLon), pt)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 6 * density, ring)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 5 * density, home)
        }
    }

    override fun onSingleTapConfirmed(e: MotionEvent, mapView: MapView): Boolean {
        if (!tappable) return false
        val pj = mapView.projection
        var best: QuakeUi? = null
        var bestD = Float.MAX_VALUE
        for (q in events) {
            pj.toPixels(GeoPoint(q.lat, q.lon), pt)
            val dx = pt.x - e.x; val dy = pt.y - e.y
            val d = kotlin.math.sqrt(dx * dx + dy * dy)
            val lim = max(radiusPx(q.mag), 18 * density)
            if (d <= lim && d - radiusPx(q.mag) * 0.3f < bestD) { best = q; bestD = d - radiusPx(q.mag) * 0.3f }
        }
        onSelect(best?.key)
        mapView.invalidate()
        return best != null
    }
}

@Composable
fun QuakeMap(
    modifier: Modifier,
    events: List<QuakeUi>,
    settings: AppSettings,
    selected: String?,
    onSelect: (String?) -> Unit,
    focus: QuakeUi? = null,
    initialZoom: Double = 2.0,
    interactive: Boolean = true,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current.density
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val plates = remember { PlateData.get(ctx) }
    val overlay = remember { QuakeOverlay(density) }
    val mapView = remember {
        MapView(ctx).apply {
            setMultiTouchControls(interactive)
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
            isHorizontalMapRepetitionEnabled = false
            isVerticalMapRepetitionEnabled = false
            setScrollableAreaLimitLatitude(MapView.getTileSystem().maxLatitude, MapView.getTileSystem().minLatitude, 0)
            setMinZoomLevel(2.0)
            setMaxZoomLevel(16.0)
            isTilesScaledToDpi = true
            controller.setZoom(initialZoom)
            controller.setCenter(if (focus != null) GeoPoint(focus.lat, focus.lon) else GeoPoint(20.0, 0.0))
            overlays.add(overlay)
            overlays.add(CopyrightOverlay(ctx))
        }
    }
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, ev ->
            when (ev) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        mapView.onResume()
        onDispose {
            lifecycle.removeObserver(obs)
            mapView.onPause()
            mapView.onDetach()
        }
    }
    LaunchedEffect(settings.mapStyle) {
        mapView.setTileSource(SOURCES[settings.mapStyle] ?: SOURCES.getValue("dark"))
    }
    LaunchedEffect(focus?.key) {
        if (focus != null && interactive) {
            mapView.controller.animateTo(GeoPoint(focus.lat, focus.lon), max(mapView.zoomLevelDouble, 5.0), 600L)
        }
    }
    AndroidView(factory = { mapView }, modifier = modifier, update = { mv ->
        overlay.events = events
        overlay.settings = settings
        overlay.selected = selected
        overlay.plates = if (settings.showPlates) plates else emptyList()
        overlay.onSelect = onSelect
        overlay.tappable = interactive
        mv.invalidate()
    })
}
