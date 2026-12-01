package com.philbert.watchlink.ble

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.philbert.watchlink.WatchLinkApp
import com.philbert.watchlink.notify.Phase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class WatchLinkConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        WatchNotifications.ensureChannels(this)
        val runtime = (application as WatchLinkApp).runtime
        val initial = runtime.controller.state.value.detail
        val notification = WatchNotifications.linkNotification(this, initial)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                WatchNotifications.ID_LINK,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(WatchNotifications.ID_LINK, notification)
        }
        if (!observing) {
            observing = true
            scope.launch {
                var sawActive = false
                runtime.controller.state.collect { state ->
                    val manager = getSystemService(android.app.NotificationManager::class.java)
                    manager?.notify(
                        WatchNotifications.ID_LINK,
                        WatchNotifications.linkNotification(this@WatchLinkConnectionService, state.detail),
                    )
                    if (state.phase != Phase.UNLINKED) sawActive = true
                    if (sawActive && state.phase == Phase.UNLINKED) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
        runtime.controller.start()
        return START_STICKY
    }

    override fun onDestroy() {
        observing = false
        scope.cancel()
        super.onDestroy()
    }
}
