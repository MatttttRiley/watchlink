package com.philbert.watchlink

import android.app.Application
import com.philbert.watchlink.ble.WatchNotifications

class WatchLinkApp : Application() {
    lateinit var runtime: BridgeRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        WatchNotifications.ensureChannels(this)
        runtime = BridgeRuntime(this)
        if (runtime.store.load() != null) runtime.ensureService()
    }
}
