package com.libexil.quakeforge.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.libexil.quakeforge.MainActivity
import com.libexil.quakeforge.R
import com.libexil.quakeforge.core.Alert
import com.libexil.quakeforge.core.Tier
import com.libexil.quakeforge.data.AppSettings

object Notifier {
    private const val TAG = "QF.Notifier"
    const val CH_MONITOR = "monitor_v1"
    const val CH_SILENT = "alert_silent_v1"
    const val EXTRA_KEY = "event_key"
    const val MONITOR_ID = 1
    private const val GROUP = "quakeforge_alerts"

    fun channelId(t: Tier) = "alert_${t.name.lowercase()}_v2"

    private fun soundUri(ctx: Context, t: Tier): Uri {
        val res = when (t) {
            Tier.MINOR -> R.raw.qf_minor
            Tier.LIGHT -> R.raw.qf_light
            Tier.MODERATE -> R.raw.qf_moderate
            Tier.STRONG -> R.raw.qf_strong
            Tier.MAJOR -> R.raw.qf_major
        }
        return Uri.parse("${ContentResolver.SCHEME_ANDROID_RESOURCE}://${ctx.packageName}/$res")
    }

    private val VIBES = mapOf(
        Tier.MINOR to longArrayOf(0, 120),
        Tier.LIGHT to longArrayOf(0, 150, 120, 150),
        Tier.MODERATE to longArrayOf(0, 250, 150, 250, 150, 250),
        Tier.STRONG to longArrayOf(0, 500, 200, 500, 200, 500, 200, 500),
        Tier.MAJOR to longArrayOf(0, 1000, 300, 1000, 300, 1000, 300, 1000, 300, 1000),
    )
    private val LIGHTS = mapOf(
        Tier.MINOR to 0xFF4CAF50.toInt(), Tier.LIGHT to 0xFFFFC107.toInt(), Tier.MODERATE to 0xFFFF9800.toInt(),
        Tier.STRONG to 0xFFF44336.toInt(), Tier.MAJOR to 0xFFB040E0.toInt(),
    )

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannelGroup(NotificationChannelGroup("alerts", "Earthquake alerts"))
        // 1.0.x channels: minor quakes didn't pop up on screen. Replace them (importance can't be raised in place).
        for (t in Tier.entries) nm.deleteNotificationChannel("alert_${t.name.lowercase()}_v1")
        for (t in Tier.entries) {
            val importance = NotificationManager.IMPORTANCE_HIGH   // every alert pops up immediately
            val ch = NotificationChannel(channelId(t), t.label, importance).apply {
                group = "alerts"
                description = "Alerts for ${t.label.lowercase()} earthquakes. Change the sound or vibration here."
                val usage = if (t == Tier.MAJOR) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_NOTIFICATION_EVENT
                setSound(soundUri(ctx, t), AudioAttributes.Builder()
                    .setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                enableVibration(true)
                vibrationPattern = VIBES[t]
                enableLights(true)
                lightColor = LIGHTS[t] ?: Color.RED
                if (t == Tier.MAJOR || t == Tier.STRONG) setBypassDnd(true)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)
        }
        nm.createNotificationChannel(NotificationChannel(CH_SILENT, "Silent alerts (quiet hours / muted)", NotificationManager.IMPORTANCE_LOW).apply {
            group = "alerts"
            description = "Alerts delivered without sound during quiet hours or when sounds are off."
            setSound(null, null)
            enableVibration(false)
        })
        nm.createNotificationChannel(NotificationChannel(CH_MONITOR, "Background monitoring", NotificationManager.IMPORTANCE_MIN).apply {
            description = "The ongoing notification that keeps live monitoring running."
            setShowBadge(false)
            setSound(null, null)
        })
    }

    fun openIntent(ctx: Context, key: String?): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (key != null) putExtra(EXTRA_KEY, key)
        }
        return PendingIntent.getActivity(ctx, key?.hashCode() ?: 0, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun canPost(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @android.annotation.SuppressLint("MissingPermission")
    fun postAlerts(ctx: Context, alerts: List<Alert>, s: AppSettings) {
        val sorted = alerts.sortedByDescending { it.mag ?: -9.0 }
        val top = sorted.first()
        val muted = !s.soundsEnabled || top.quiet || top.tier.ordinal < s.soundMinTier.ordinal
        try {
            if (canPost(ctx)) {
                val nm = NotificationManagerCompat.from(ctx)
                for (a in sorted.take(6)) {
                    val silent = muted || a !== top
                    val n = NotificationCompat.Builder(ctx, if (silent) CH_SILENT else channelId(a.tier))
                        .setSmallIcon(R.drawable.ic_stat_quake)
                        .setContentTitle(a.title)
                        .setContentText(a.body)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(a.body + "\n" + a.reason))
                        .setColor(LIGHTS[a.tier] ?: Color.RED)
                        .setCategory(if (a.tier >= Tier.STRONG) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_EVENT)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                        .setAutoCancel(true)
                        .setWhen(System.currentTimeMillis())
                        .setGroup(GROUP)
                        .setOnlyAlertOnce(false)
                        .setContentIntent(openIntent(ctx, a.key))
                        .build()
                    nm.notify(a.key.hashCode(), n)
                }
                if (sorted.size > 1) {
                    val summary = NotificationCompat.Builder(ctx, CH_SILENT)
                        .setSmallIcon(R.drawable.ic_stat_quake)
                        .setContentTitle("${sorted.size} earthquakes")
                        .setStyle(NotificationCompat.InboxStyle().also { st -> sorted.take(6).forEach { st.addLine(it.title) } })
                        .setGroup(GROUP).setGroupSummary(true).setAutoCancel(true)
                        .setContentIntent(openIntent(ctx, top.key))
                        .build()
                    nm.notify(GROUP.hashCode(), summary)
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Notification permission missing", e)
        } catch (e: Exception) {
            Log.e(TAG, "Posting alert failed", e)
        }
        if (!top.quiet && s.ttsEnabled && top.tier.ordinal >= s.ttsMinTier.ordinal) {
            val text = if (sorted.size > 3) "${sorted.size} earthquakes. Largest: ${top.speak}" else top.speak
            Speaker.speak(ctx, text, s, delayForTier(if (muted) null else top.tier))
        }
    }

    private fun delayForTier(t: Tier?): Long = when (t) {
        null -> 300
        Tier.MINOR -> 700
        Tier.LIGHT -> 900
        Tier.MODERATE -> 1300
        Tier.STRONG -> 2000
        Tier.MAJOR -> 3600
    }

    fun testAlert(ctx: Context, t: Tier, s: AppSettings) {
        val mag = mapOf(Tier.MINOR to 3.2, Tier.LIGHT to 4.4, Tier.MODERATE to 5.4, Tier.STRONG to 6.3, Tier.MAJOR to 7.4)[t]
        postAlerts(ctx, listOf(Alert("test-${t.name}", "TEST – M$mag earthquake — 12 km N of Testville",
            "This is a test alert from TremorTracker", "This is a test. Magnitude $mag earthquake, 12 kilometers north of Testville.",
            t, mag, "Test", false, false)), s.copy(soundsEnabled = true, soundMinTier = Tier.MINOR))
    }

    fun monitorNotification(ctx: Context, text: String) =
        NotificationCompat.Builder(ctx, CH_MONITOR)
            .setSmallIcon(R.drawable.ic_stat_quake)
            .setContentTitle("TremorTracker is monitoring")
            .setContentText(text)
            .setOngoing(true)
            .setShowWhen(false)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent(ctx, null))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
}
