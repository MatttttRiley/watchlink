package com.philbert.watchlink.protocol

import java.util.UUID

/**
 * Constants shared with PROTOCOL.md. Changing a UUID here without changing
 * the watch firmware breaks the link.
 */
object WatchLinkProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("8f3a1c10-6b21-4d5e-9c01-77617463686c")
    val NOTIFICATION_UUID: UUID = UUID.fromString("8f3a1c11-6b21-4d5e-9c01-77617463686c")
    val ACK_UUID: UUID = UUID.fromString("8f3a1c12-6b21-4d5e-9c01-77617463686c")
    val COMMAND_UUID: UUID = UUID.fromString("8f3a1c13-6b21-4d5e-9c01-77617463686c")
    val HEALTH_UUID: UUID = UUID.fromString("8f3a1c14-6b21-4d5e-9c01-77617463686c")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val VERSION: Int = 1
    const val PREFERRED_MTU: Int = 247
    const val FRAME_HEADER_SIZE: Int = 8
    const val MIN_WRITE_CAP: Int = 16
    const val MAX_JSON_BYTES: Int = 4096
    const val MAX_BODY_BYTES: Int = 2048
    const val MAX_QUEUE: Int = 32
    const val LINK_SKEW_SEC: Long = 120
    const val ADV_VERSION: Int = 1
    const val ADV_FLAG_LINK_WINDOW: Int = 0x01
    const val ADV_PAYLOAD_SIZE: Int = 10

    val CATEGORIES: Set<String> = setOf("msg", "email", "call", "social", "reminder", "other")

    const val HKDF_INFO: String = "watchlink-link-v1"
    const val FP_INFO: String = "watchlink-fp-v1"
    const val HELLO_PHONE_INFO: String = "watchlink-hello-phone-v1"
    const val HELLO_WATCH_INFO: String = "watchlink-hello-watch-v1"
}
