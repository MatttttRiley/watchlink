package com.philbert.watchlink.notify

import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.StatusBarNotification
import com.philbert.watchlink.protocol.WatchNotification
import com.philbert.watchlink.stub.FutureStubs

object NotificationExtractor {
    fun extract(context: Context, sbn: StatusBarNotification): WatchNotification? {
        if (sbn.packageName == context.packageName) return null
        if (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val body = big?.takeIf { it.isNotBlank() } ?: text
        if (title.isBlank() && body.isBlank()) return null
        val actions = sbn.notification.actions
        if (actions != null && actions.any { it.remoteInputs?.isNotEmpty() == true }) {
            FutureStubs.ignoredInlineReply(sbn.packageName)
        }
        val captured = WatchNotification(
            id = sbn.key,
            appPackage = sbn.packageName,
            appName = appLabel(context, sbn.packageName),
            title = title,
            body = body,
            timestampMillis = sbn.postTime,
            category = mapCategory(sbn.notification.category),
        ).normalized()
        if (captured.category == "call") FutureStubs.callIsDisplayOnly(captured)
        return captured
    }

    private fun appLabel(context: Context, packageName: String): String {
        return try {
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            context.packageManager.getApplicationLabel(info).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        }
    }

    private fun mapCategory(category: String?): String = when (category) {
        Notification.CATEGORY_CALL -> "call"
        Notification.CATEGORY_MESSAGE -> "msg"
        Notification.CATEGORY_EMAIL -> "email"
        Notification.CATEGORY_SOCIAL -> "social"
        Notification.CATEGORY_REMINDER,
        Notification.CATEGORY_EVENT,
        Notification.CATEGORY_ALARM,
        -> "reminder"
        else -> "other"
    }
}
