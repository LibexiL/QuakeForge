package com.libexil.quakeforge.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.libexil.quakeforge.core.fmtMag
import com.libexil.quakeforge.data.Repo
import com.libexil.quakeforge.data.Updater
import com.libexil.quakeforge.notify.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** Foreground service that keeps the live feeds running in the background. */
class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wakeLock: PowerManager.WakeLock? = null
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Repo.init(this)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val n = Notifier.monitorNotification(this, statusText())
            val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            ServiceCompat.startForeground(this, Notifier.MONITOR_ID, n, type)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!started) {
            started = true
            Repo.acquire("service")
            // turning the screen on = you're about to look: catch up immediately
            ContextCompat.registerReceiver(this, screenOn, android.content.IntentFilter(Intent.ACTION_SCREEN_ON),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            updateWakeLock()
            scope.launch {
                while (isActive) {
                    delay(30_000)
                    refreshNotification()
                    updateWakeLock()
                }
            }
        }
        return START_STICKY
    }

    private fun statusText(): String {
        val ev = Repo.events.value
        val now = System.currentTimeMillis()
        val day = ev.filter { !it.deleted && now - it.time < 86_400_000 }
        val latest = day.firstOrNull { (it.mag ?: 0.0) >= 2.5 }
        val big = day.maxByOrNull { it.mag ?: -9.0 }
        val usgs = Repo.usgs.value
        val live = if (usgs.ok == false) "USGS offline – retrying" else "Live"
        val parts = mutableListOf(live)
        latest?.let { parts.add("Latest M${fmtMag(it.mag)} ${it.place}") }
        big?.let { parts.add("24 h max M${fmtMag(it.mag)}") }
        return parts.joinToString(" · ")
    }

    @SuppressLint("MissingPermission")
    private fun refreshNotification() {
        try {
            NotificationManagerCompat.from(this).notify(Notifier.MONITOR_ID, Notifier.monitorNotification(this, statusText()))
        } catch (_: Exception) {}
    }

    private fun updateWakeLock() {
        val want = Repo.prefs.value.wakeLock
        val wl = wakeLock
        if (want && wl == null) {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "QuakeForge:monitor")?.apply {
                setReferenceCounted(false)
                acquire(10 * 60_000L)
            }
        } else if (want && wl != null) {
            wl.acquire(10 * 60_000L)   // renew
        } else if (!want && wl != null) {
            if (wl.isHeld) wl.release()
            wakeLock = null
        }
    }

    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { Repo.refreshNow() }
    }

    override fun onDestroy() {
        if (started) try { unregisterReceiver(screenOn) } catch (_: Exception) {}
        scope.cancel()
        if (started) Repo.release("service")
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "QF.Service"
        const val ACTION_STOP = "com.libexil.quakeforge.STOP"

        fun start(ctx: Context): Boolean = try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, MonitorService::class.java))
            true
        } catch (e: Exception) {
            // Android 12+ blocks background starts unless battery optimization is off
            Log.w(TAG, "Could not start monitor service: $e")
            false
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, MonitorService::class.java))
        }

        fun sync(ctx: Context) {
            Repo.init(ctx)
            if (Repo.prefs.value.monitorBackground) start(ctx) else stop(ctx)
            Watchdog.schedule(ctx)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Repo.init(context)
        val s = Repo.prefs.value
        if (s.monitorBackground && (s.startOnBoot || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED)) {
            MonitorService.start(context)
        }
        Watchdog.schedule(context)
    }
}

/** Every 15 min: make sure monitoring is alive; if the service can't run, poll once. */
class Watchdog(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Repo.init(applicationContext)
        try { Updater.maybeCheck(applicationContext) } catch (_: Exception) {}
        if (!Repo.prefs.value.monitorBackground) return Result.success()
        if (!Repo.isRunning()) {
            if (!MonitorService.start(applicationContext)) {
                Repo.pollOnce()
            }
        }
        return Result.success()
    }

    companion object {
        fun schedule(ctx: Context) {
            val wm = WorkManager.getInstance(ctx)
            if (Repo.prefs.value.monitorBackground) {
                wm.enqueueUniquePeriodicWork("qf-watchdog", ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<Watchdog>(15, TimeUnit.MINUTES).build())
            } else {
                wm.cancelUniqueWork("qf-watchdog")
            }
        }
    }
}
