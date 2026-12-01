package com.philbert.watchlink.notify

import com.philbert.watchlink.protocol.WatchNotification
import kotlinx.coroutines.flow.StateFlow

enum class Phase {
    UNLINKED,
    SCANNING,
    CONNECTING,
    DISCOVERING,
    HANDSHAKING,
    BONDING,
    READY,
    RECONNECTING,
    AUTH_FAILED,
}

data class BridgeUiState(
    val phase: Phase = Phase.UNLINKED,
    val watchName: String? = null,
    val watchId: String? = null,
    val fingerprint: String? = null,
    val detail: String = "No watch linked",
    val queued: Int = 0,
    val lastSend: String? = null,
    val notificationAccess: Boolean = false,
)

/**
 * The notification listener depends only on this. The BLE central is the
 * implementation, and the test button uses the same method.
 */
interface NotificationSender {
    fun submit(notification: WatchNotification)
}

interface BridgeController : NotificationSender {
    val state: StateFlow<BridgeUiState>
    fun start()
    fun linkFromQr(payload: String): String?
    fun linkFromManual(code: String): String?
    fun unlink()
    fun sendFindWatch()
    fun retryConnection()
    fun refreshNotificationAccess()
}
