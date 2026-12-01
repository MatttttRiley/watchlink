package com.philbert.watchlink.notify

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.philbert.watchlink.WatchLinkApp

class WatchNotificationListenerService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        try {
            val runtime = (application as? WatchLinkApp)?.runtime ?: return
            val captured = NotificationExtractor.extract(this, sbn) ?: return
            runtime.sender.submit(captured)
        } catch (t: Throwable) {
            Log.e(TAG, "Could not forward a notification", t)
        }
    }

    private companion object {
        const val TAG = "WatchLink"
    }
}
