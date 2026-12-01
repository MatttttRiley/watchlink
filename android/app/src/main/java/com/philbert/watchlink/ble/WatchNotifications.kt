package com.philbert.watchlink.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.philbert.watchlink.R

object WatchNotifications {
    const val CHANNEL_LINK = "watchlink_link"
    const val CHANNEL_FIND = "watchlink_find"
    const val ID_LINK = 1001
    const val ID_FIND = 1002

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val link = NotificationChannel(
            CHANNEL_LINK,
            "Watch connection",
            NotificationManager.IMPORTANCE_LOW,
        )
        link.description = "Keeps the WatchLink Bluetooth session running"
        val find = NotificationChannel(
            CHANNEL_FIND,
            "Find this phone",
            NotificationManager.IMPORTANCE_HIGH,
        )
        find.description = "Rings when the watch asks to find this phone"
        manager.createNotificationChannel(link)
        manager.createNotificationChannel(find)
    }

    fun linkNotification(context: Context, text: String): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, CHANNEL_LINK)
            .setSmallIcon(R.drawable.ic_stat_watch)
            .setContentTitle("WatchLink")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    fun findNotification(context: Context): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, CHANNEL_FIND)
            .setSmallIcon(R.drawable.ic_stat_watch)
            .setContentTitle("Find this phone")
            .setContentText("Your watch is ringing this phone")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .build()
    }
}
