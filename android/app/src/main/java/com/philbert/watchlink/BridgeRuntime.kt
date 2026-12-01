package com.philbert.watchlink

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.philbert.watchlink.ble.WatchBleCentral
import com.philbert.watchlink.ble.WatchLinkConnectionService
import com.philbert.watchlink.link.LinkStore
import com.philbert.watchlink.notify.BridgeController
import com.philbert.watchlink.notify.NotificationSender

class BridgeRuntime(private val app: Application) {
    val store = LinkStore(app)
    val controller: BridgeController = WatchBleCentral(app, store)
    val sender: NotificationSender = controller

    fun ensureService() {
        val intent = Intent(app, WatchLinkConnectionService::class.java)
        try {
            ContextCompat.startForegroundService(app, intent)
        } catch (t: Exception) {
            Log.w(TAG, "Could not start the connection service", t)
        }
    }

    private companion object {
        const val TAG = "WatchLink"
    }
}
