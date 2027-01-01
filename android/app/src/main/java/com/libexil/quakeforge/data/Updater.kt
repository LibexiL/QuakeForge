package com.libexil.quakeforge.data

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.libexil.quakeforge.BuildConfig
import com.libexil.quakeforge.R
import com.libexil.quakeforge.notify.Notifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Checks GitHub releases for a newer APK, downloads it and hands it to the system installer. */
object Updater {
    private const val TAG = "QF.Updater"
    private const val API = "https://api.github.com/repos/LibexiL/QuakeForge/releases/latest"
    const val CHANNEL = "updates_v1"
    private const val NOTIF_ID = 42

    data class Info(
        val version: String, val notes: String, val pageUrl: String,
        val apkUrl: String, val apkName: String, val size: Long, val sha256: String?,
    )

    sealed class State {
        data object Idle : State()
        data object Checking : State()
        data object UpToDate : State()
        data class Available(val info: Info) : State()
        data class Downloading(val info: Info, val progress: Float) : State()
        data class NeedsPermission(val info: Info) : State()
        data class Failed(val message: String, val info: Info?) : State()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()
    @Volatile private var lastCheck = 0L

    /** Compares dotted versions numerically; "1.0.10" > "1.0.9". */
    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").split('.', '-', '+').map { it.toIntOrNull() ?: 0 }
        val a = parts(remote); val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Throttled check (used on app start and by the background watchdog). */
    suspend fun maybeCheck(ctx: Context, minIntervalMs: Long = 6 * 3_600_000L) {
        if (!Repo.prefs.value.autoCheckUpdates) return
        if (System.currentTimeMillis() - lastCheck < minIntervalMs) return
        check(ctx, notify = true)
    }

    suspend fun check(ctx: Context, notify: Boolean): Info? = withContext(Dispatchers.IO) {
        lastCheck = System.currentTimeMillis()
        val busy = _state.value is State.Downloading
        if (!busy) _state.value = State.Checking
        try {
            val req = Request.Builder().url(API).header("Accept", "application/vnd.github+json").build()
            val info = Net.client.newCall(req).await().use { resp ->
                if (!resp.isSuccessful) throw IOException("GitHub HTTP ${resp.code}")
                parse(JSONObject(resp.body?.string() ?: throw IOException("empty response")))
            }
            if (info == null || !isNewer(info.version, BuildConfig.VERSION_NAME)) {
                if (!busy) _state.value = State.UpToDate
                return@withContext null
            }
            if (!busy) _state.value = State.Available(info)
            if (notify) notifyOnce(ctx, info)
            info
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed: $e")
            if (!busy) _state.value = State.Failed("Couldn't check for updates: ${e.message}", null)
            null
        }
    }

    private fun parse(o: JSONObject): Info? {
        val tag = o.optString("tag_name").removePrefix("v")
        if (tag.isBlank() || o.optBoolean("draft") || o.optBoolean("prerelease")) return null
        val assets = o.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            if (name.endsWith(".apk", ignoreCase = true)) {
                val digest = a.optString("digest", "").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
                return Info(tag, o.optString("body", ""), o.optString("html_url"),
                    a.optString("browser_download_url"), name, a.optLong("size", 0), digest)
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun notifyOnce(ctx: Context, info: Info) {
        val prefs = ctx.getSharedPreferences("quakeforge_updates", Context.MODE_PRIVATE)
        if (prefs.getString("notified", null) == info.version) return
        prefs.edit().putString("notified", info.version).apply()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_quake)
            .setContentTitle("TremorTracker ${info.version} is available")
            .setContentText("Tap to open TremorTracker and install the update.")
            .setAutoCancel(true)
            .setContentIntent(Notifier.openIntent(ctx, null))
            .build()
        try { NotificationManagerCompat.from(ctx).notify(NOTIF_ID, n) } catch (_: Exception) {}
    }

    /** Downloads (verifying size and SHA-256) and opens the system installer. Call from the UI. */
    suspend fun downloadAndInstall(ctx: Context, info: Info) {
        val app = ctx.applicationContext
        if (Build.VERSION.SDK_INT >= 26 && !app.packageManager.canRequestPackageInstalls()) {
            _state.value = State.NeedsPermission(info)
            try {
                ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {}
            return
        }
        try {
            val file = withContext(Dispatchers.IO) { download(app, info) }
            _state.value = State.Available(info)
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
            ctx.startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: kotlinx.coroutines.CancellationException) {
            _state.value = State.Available(info)
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Update download failed", e)
            _state.value = State.Failed("Download failed: ${e.message}", info)
        }
    }

    private suspend fun download(ctx: Context, info: Info): File {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { if (it.name != info.apkName) it.delete() }   // clean old downloads
        val out = File(dir, info.apkName)
        if (out.exists() && out.length() == info.size && (info.sha256 == null || sha256(out) == info.sha256)) return out
        val tmp = File(dir, info.apkName + ".part")
        _state.value = State.Downloading(info, 0f)
        Net.client.newBuilder().callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS).build()
            .newCall(Request.Builder().url(info.apkUrl).build()).await().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val body = resp.body ?: throw IOException("empty body")
                val total = if (body.contentLength() > 0) body.contentLength() else info.size
                body.byteStream().use { input ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var lastEmit = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            done += n
                            if (total > 0 && done - lastEmit > 128 * 1024) {
                                lastEmit = done
                                _state.value = State.Downloading(info, (done.toFloat() / total).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }
        if (info.size > 0 && tmp.length() != info.size) throw IOException("incomplete download")
        if (info.sha256 != null && sha256(tmp) != info.sha256) throw IOException("checksum mismatch")
        if (!tmp.renameTo(out)) throw IOException("could not save the update")
        return out
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
