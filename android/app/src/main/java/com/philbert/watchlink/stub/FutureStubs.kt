package com.philbert.watchlink.stub

import com.philbert.watchlink.protocol.WatchNotification

/**
 * Hooks for later phases. These methods are called from the live path so the
 * next change has an obvious place to land. They intentionally do nothing.
 */
object FutureStubs {
    /**
     * TODO(call-audio): a category "call" notification is a banner only.
     * Do not open HFP, SCO, A2DP, or any microphone path.
     */
    @Suppress("UNUSED_PARAMETER")
    fun callIsDisplayOnly(notification: WatchNotification) = Unit

    /**
     * TODO(sms): some notifications carry a RemoteInput reply action.
     * Do not fire that action, do not use SmsManager, and do not send SMS.
     */
    @Suppress("UNUSED_PARAMETER")
    fun ignoredInlineReply(packageName: String) = Unit

    /**
     * TODO(health-connect): health JSON is specified in PROTOCOL.md.
     * Do not request health permissions and do not write Health Connect records.
     */
    @Suppress("UNUSED_PARAMETER")
    fun onHealthPayload(json: ByteArray) = Unit

    /**
     * TODO(health-sync): a phone may later write {"t":"health.sync"} on the
     * command characteristic. This phase does not send that request.
     */
    fun healthSyncRequestNotSent() = Unit
}
