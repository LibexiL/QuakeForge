package com.libexil.quakeforge

import android.app.Application
import com.libexil.quakeforge.data.Repo
import com.libexil.quakeforge.notify.Notifier
import org.osmdroid.config.Configuration
import java.io.File

class QuakeForgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifier.createChannels(this)
        Repo.init(this)
        Configuration.getInstance().apply {
            userAgentValue = "QuakeForge-Android/${BuildConfig.VERSION_NAME}"
            osmdroidBasePath = File(cacheDir, "osmdroid")
            osmdroidTileCache = File(cacheDir, "osmdroid/tiles")
            tileFileSystemCacheMaxBytes = 200L * 1024 * 1024
            tileFileSystemCacheTrimBytes = 150L * 1024 * 1024
        }
    }
}
