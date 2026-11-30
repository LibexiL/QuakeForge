package com.libexil.quakeforge

import android.app.Application
import com.libexil.quakeforge.data.Repo
import com.libexil.quakeforge.notify.Notifier

class QuakeForgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifier.createChannels(this)
        Repo.init(this)
    }
}
