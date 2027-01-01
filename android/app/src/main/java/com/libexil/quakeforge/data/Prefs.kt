package com.libexil.quakeforge.data

import android.content.Context
import com.libexil.quakeforge.core.AlertRules
import com.libexil.quakeforge.core.Tier
import com.libexil.quakeforge.core.dbl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

data class AppSettings(
    val rules: AlertRules = AlertRules(),
    val homeName: String = "",
    // sound & voice
    val soundsEnabled: Boolean = true,
    val soundMinTier: Tier = Tier.MINOR,
    val ttsEnabled: Boolean = true,
    val ttsMinTier: Tier = Tier.LIGHT,
    val ttsWhenSilent: Boolean = false,
    val ttsRate: Float = 1.0f,
    // monitoring
    val monitorBackground: Boolean = true,
    val fgIntervalS: Int = 5,
    val bgIntervalS: Int = 15,
    val emscEnabled: Boolean = true,
    val wakeLock: Boolean = true,      // without it Android pauses checks while the screen is off
    val startOnBoot: Boolean = true,
    // display
    val theme: String = "system",          // system | dark | light
    val dynamicColor: Boolean = false,
    val units: String = "km",
    val timeUtc: Boolean = false,
    val clock24: Boolean = false,
    val mapStyle: String = "dark",          // dark | light | streets | satellite | terrain
    val colorBy: String = "age",            // age | magnitude
    val showPlates: Boolean = true,
    val globe: Boolean = true,
    val mapKey: String = "",                // optional MapTiler API key
    // list
    val listWindow: String = "day",         // hour | day | week
    val listMinMag: Double = 2.5,
    val nearOnly: Boolean = false,
    val showDeleted: Boolean = false,
    val retentionDays: Int = 7,
    val onboarded: Boolean = false,
    val autoCheckUpdates: Boolean = true,
    // auto-track
    val trackEnabled: Boolean = true,
    val trackMinMag: Double = 4.5,
    val trackNearOnly: Boolean = false,
    val trackOnRevision: Boolean = true,
    val trackZoom: Int = 5,
    val trackReturnS: Int = 60,
    val trackRespectUser: Boolean = true,
    val trackOpenMap: Boolean = false,
)

/** Settings persisted as one JSON blob in SharedPreferences, exposed as a StateFlow. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("quakeforge", Context.MODE_PRIVATE)
    // Settings survive app updates (same signing key). A second copy guards against a damaged prefs file.
    private val backup = java.io.File(context.filesDir, "settings.backup.json")
    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val value: AppSettings get() = _state.value

    @Synchronized
    fun update(f: (AppSettings) -> AppSettings) {
        val n = f(_state.value)
        val fixed = n.copy(rules = n.rules.copy(units = n.units))
        _state.value = fixed
        val json = toJson(fixed).toString()
        sp.edit().putString("settings", json).apply()
        try {
            val tmp = java.io.File(backup.parentFile, backup.name + ".tmp")
            tmp.writeText(json)
            if (!tmp.renameTo(backup)) { backup.delete(); tmp.renameTo(backup) }
        } catch (_: Exception) {}
    }

    private fun load(): AppSettings {
        val raw = sp.getString("settings", null)
        if (raw != null) {
            try { return fromJson(JSONObject(raw)) } catch (_: Exception) {}
        }
        return try {
            if (backup.exists()) fromJson(JSONObject(backup.readText())) else AppSettings()
        } catch (_: Exception) { AppSettings() }
    }

    fun exportJson(): String = toJson(value).put("_app", "QuakeForge").toString(2)

    /** Replaces all settings with an exported file's contents. Throws if it isn't a TremorTracker file. */
    fun importJson(text: String) {
        val o = JSONObject(text)
        require(o.has("rules") || o.has("theme") || o.has("units")) { "not a TremorTracker settings file" }
        val imported = fromJson(o).copy(onboarded = true)
        update { imported }
    }

    companion object {
        fun toJson(s: AppSettings): JSONObject = JSONObject().apply {
            val r = s.rules
            put("rules", JSONObject().apply {
                put("enabled", r.enabled); put("globalMin", r.globalMin); put("localEnabled", r.localEnabled)
                put("homeLat", r.homeLat ?: JSONObject.NULL); put("homeLon", r.homeLon ?: JSONObject.NULL)
                put("localRadiusKm", r.localRadiusKm); put("localMin", r.localMin); put("maxAgeMin", r.maxAgeMin)
                put("notifyRevisions", r.notifyRevisions); put("revisionDelta", r.revisionDelta)
                put("tsunamiAlways", r.tsunamiAlways); put("pagerMin", r.pagerMin)
                put("quietEnabled", r.quietEnabled); put("quietStart", r.quietStart); put("quietEnd", r.quietEnd)
                put("quietOverrideMag", r.quietOverrideMag); put("earthquakesOnly", r.earthquakesOnly)
            })
            put("homeName", s.homeName)
            put("soundsEnabled", s.soundsEnabled); put("soundMinTier", s.soundMinTier.name)
            put("ttsEnabled", s.ttsEnabled); put("ttsMinTier", s.ttsMinTier.name)
            put("ttsWhenSilent", s.ttsWhenSilent); put("ttsRate", s.ttsRate.toDouble())
            put("monitorBackground", s.monitorBackground); put("fgIntervalS", s.fgIntervalS)
            put("bgIntervalS", s.bgIntervalS); put("emscEnabled", s.emscEnabled); put("wakeLock", s.wakeLock)
            put("settingsVersion", 3); put("startOnBoot", s.startOnBoot); put("theme", s.theme); put("dynamicColor", s.dynamicColor)
            put("units", s.units); put("timeUtc", s.timeUtc); put("clock24", s.clock24)
            put("mapStyle", s.mapStyle); put("colorBy", s.colorBy); put("showPlates", s.showPlates)
            put("globe", s.globe); put("mapKey", s.mapKey)
            put("listWindow", s.listWindow); put("listMinMag", s.listMinMag); put("nearOnly", s.nearOnly)
            put("showDeleted", s.showDeleted); put("retentionDays", s.retentionDays); put("onboarded", s.onboarded)
            put("autoCheckUpdates", s.autoCheckUpdates)
            put("trackEnabled", s.trackEnabled); put("trackMinMag", s.trackMinMag); put("trackNearOnly", s.trackNearOnly)
            put("trackOnRevision", s.trackOnRevision); put("trackZoom", s.trackZoom); put("trackReturnS", s.trackReturnS)
            put("trackRespectUser", s.trackRespectUser); put("trackOpenMap", s.trackOpenMap)
        }

        fun fromJson(o: JSONObject): AppSettings {
            val d = AppSettings()
            val dr = d.rules
            val r = o.optJSONObject("rules") ?: JSONObject()
            val units = o.optString("units", d.units)
            val rules = AlertRules(
                enabled = r.optBoolean("enabled", dr.enabled),
                globalMin = r.optDouble("globalMin", dr.globalMin),
                localEnabled = r.optBoolean("localEnabled", dr.localEnabled),
                homeLat = r.dbl("homeLat"), homeLon = r.dbl("homeLon"),
                localRadiusKm = r.optDouble("localRadiusKm", dr.localRadiusKm),
                localMin = r.optDouble("localMin", dr.localMin),
                maxAgeMin = r.optInt("maxAgeMin", dr.maxAgeMin),
                notifyRevisions = r.optBoolean("notifyRevisions", dr.notifyRevisions),
                revisionDelta = r.optDouble("revisionDelta", dr.revisionDelta),
                tsunamiAlways = r.optBoolean("tsunamiAlways", dr.tsunamiAlways),
                pagerMin = r.optString("pagerMin", dr.pagerMin),
                quietEnabled = r.optBoolean("quietEnabled", dr.quietEnabled),
                quietStart = r.optInt("quietStart", dr.quietStart),
                quietEnd = r.optInt("quietEnd", dr.quietEnd),
                quietOverrideMag = r.optDouble("quietOverrideMag", dr.quietOverrideMag),
                earthquakesOnly = r.optBoolean("earthquakesOnly", dr.earthquakesOnly),
                units = units,
            )
            // 1.0.x defaults were 15 s / 30 s; the USGS live lane makes faster checks worthwhile
            val ver = o.optInt("settingsVersion", 1)
            var fg = o.optInt("fgIntervalS", d.fgIntervalS)
            var bg = o.optInt("bgIntervalS", d.bgIntervalS)
            if (ver < 2 && fg == 15) fg = d.fgIntervalS
            if (ver < 2 && bg == 30) bg = d.bgIntervalS
            // v3 (faster alerts): old defaults move to the new ones; screen-off checks stay awake
            if (ver < 3 && fg == 10) fg = d.fgIntervalS
            if (ver < 3 && bg == 20) bg = d.bgIntervalS
            val wake = if (ver < 3) true else o.optBoolean("wakeLock", d.wakeLock)
            return AppSettings(
                rules = rules,
                homeName = o.optString("homeName", d.homeName),
                soundsEnabled = o.optBoolean("soundsEnabled", d.soundsEnabled),
                soundMinTier = Tier.parse(o.optString("soundMinTier", d.soundMinTier.name)),
                ttsEnabled = o.optBoolean("ttsEnabled", d.ttsEnabled),
                ttsMinTier = Tier.parse(o.optString("ttsMinTier", d.ttsMinTier.name)),
                ttsWhenSilent = o.optBoolean("ttsWhenSilent", d.ttsWhenSilent),
                ttsRate = o.optDouble("ttsRate", d.ttsRate.toDouble()).toFloat(),
                monitorBackground = o.optBoolean("monitorBackground", d.monitorBackground),
                fgIntervalS = fg.coerceAtLeast(5),
                bgIntervalS = bg.coerceAtLeast(10),
                emscEnabled = o.optBoolean("emscEnabled", d.emscEnabled),
                wakeLock = wake,
                startOnBoot = o.optBoolean("startOnBoot", d.startOnBoot),
                theme = o.optString("theme", d.theme),
                dynamicColor = o.optBoolean("dynamicColor", d.dynamicColor),
                units = units,
                timeUtc = o.optBoolean("timeUtc", d.timeUtc),
                clock24 = o.optBoolean("clock24", d.clock24),
                mapStyle = o.optString("mapStyle", d.mapStyle),
                colorBy = o.optString("colorBy", d.colorBy),
                showPlates = o.optBoolean("showPlates", d.showPlates),
                globe = o.optBoolean("globe", d.globe),
                mapKey = o.optString("mapKey", d.mapKey),
                listWindow = o.optString("listWindow", d.listWindow),
                listMinMag = o.optDouble("listMinMag", d.listMinMag),
                nearOnly = o.optBoolean("nearOnly", d.nearOnly),
                showDeleted = o.optBoolean("showDeleted", d.showDeleted),
                retentionDays = o.optInt("retentionDays", d.retentionDays).coerceIn(1, 30),
                onboarded = o.optBoolean("onboarded", d.onboarded),
                autoCheckUpdates = o.optBoolean("autoCheckUpdates", d.autoCheckUpdates),
                trackEnabled = o.optBoolean("trackEnabled", d.trackEnabled),
                trackMinMag = o.optDouble("trackMinMag", d.trackMinMag),
                trackNearOnly = o.optBoolean("trackNearOnly", d.trackNearOnly),
                trackOnRevision = o.optBoolean("trackOnRevision", d.trackOnRevision),
                trackZoom = o.optInt("trackZoom", d.trackZoom),
                trackReturnS = o.optInt("trackReturnS", d.trackReturnS),
                trackRespectUser = o.optBoolean("trackRespectUser", d.trackRespectUser),
                trackOpenMap = o.optBoolean("trackOpenMap", d.trackOpenMap),
            )
        }
    }
}
