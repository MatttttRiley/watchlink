package com.philbert.watchlink.protocol

import java.security.MessageDigest

data class WatchNotification(
    val id: String,
    val appPackage: String,
    val appName: String,
    val title: String,
    val body: String,
    val timestampMillis: Long,
    val category: String,
) {
    fun normalized(): WatchNotification {
        val safeId = when {
            id.isBlank() -> "missing"
            id.length <= 64 && id.all { it.code in 32..126 } -> id
            else -> sha256Hex(id.toByteArray(Charsets.UTF_8)).take(32)
        }
        val safeCategory = if (category in WatchLinkProtocol.CATEGORIES) category else "other"
        val safePackage = appPackage.ifBlank { "unknown" }.take(128)
        return copy(
            id = safeId,
            appPackage = safePackage,
            appName = appName.trim().take(64).ifBlank { safePackage.take(64) },
            title = title.take(128),
            body = truncateUtf8(body, WatchLinkProtocol.MAX_BODY_BYTES),
            category = safeCategory,
        )
    }
}

data class Ack(
    val id: String,
    val seq: Int,
    val status: String,
    val err: String?,
)

object Messages {
    fun notificationJson(notification: WatchNotification): String {
        val n = notification.normalized()
        return MiniJson.obj(
            "t" to "ntfy",
            "v" to WatchLinkProtocol.VERSION,
            "id" to n.id,
            "app" to n.appPackage,
            "name" to n.appName,
            "title" to n.title,
            "body" to n.body,
            "ts" to n.timestampMillis,
            "cat" to n.category,
        )
    }

    fun ackJson(id: String, status: String, seq: Int = 0, err: String? = null): String {
        return MiniJson.obj(
            "t" to "ack",
            "v" to WatchLinkProtocol.VERSION,
            "id" to id,
            "seq" to seq,
            "status" to status,
            "err" to err,
        )
    }

    fun linkStartJson(publicKey: ByteArray, confirm: String, phone: String, sessionId: String): String {
        return MiniJson.obj(
            "t" to "link.start",
            "v" to WatchLinkProtocol.VERSION,
            "pk" to CryptoBox.b64(publicKey),
            "confirm" to confirm,
            "phone" to phone.take(32),
            "sid" to sessionId,
        )
    }

    fun helloJson(nonce: ByteArray, proof: ByteArray): String {
        return MiniJson.obj(
            "t" to "hello",
            "v" to WatchLinkProtocol.VERSION,
            "nonce" to CryptoBox.b64(nonce),
            "proof" to CryptoBox.b64(proof),
        )
    }

    fun findJson(direction: String, action: String, id: String, durationSec: Int? = null): String {
        return if (durationSec == null) {
            MiniJson.obj(
                "t" to "find",
                "v" to WatchLinkProtocol.VERSION,
                "dir" to direction,
                "act" to action,
                "id" to id,
            )
        } else {
            MiniJson.obj(
                "t" to "find",
                "v" to WatchLinkProtocol.VERSION,
                "dir" to direction,
                "act" to action,
                "dur" to durationSec.coerceIn(1, 60),
                "id" to id,
            )
        }
    }

    fun unlinkJson(): String = MiniJson.obj("t" to "unlink", "v" to WatchLinkProtocol.VERSION)

    fun typeOf(json: String): String? = try {
        MiniJson.parseObject(json).str("t")
    } catch (_: ProtocolException) {
        null
    }

    fun parseAck(json: String): Ack {
        val fields = MiniJson.parseObject(json)
        if (fields.str("t") != "ack") throw ProtocolException("Not an ack")
        return Ack(
            id = fields.str("id") ?: "",
            seq = fields.int("seq") ?: 0,
            status = fields.str("status") ?: "rejected",
            err = fields.str("err"),
        )
    }
}

fun truncateUtf8(value: String, maxBytes: Int): String {
    val bytes = value.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return value
    val ellipsis = "…"
    val budget = maxBytes - ellipsis.toByteArray(Charsets.UTF_8).size
    if (budget <= 0) return ""
    var end = 0
    var used = 0
    for (ch in value) {
        val size = ch.toString().toByteArray(Charsets.UTF_8).size
        if (used + size > budget) break
        used += size
        end += 1
    }
    return value.take(end) + ellipsis
}

fun sha256Hex(data: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(data)
    return CryptoBox.hex(digest)
}

object AdvPayload {
    data class Parsed(val linkWindow: Boolean, val id: ByteArray)

    fun parse(bytes: ByteArray): Parsed? {
        if (bytes.size != WatchLinkProtocol.ADV_PAYLOAD_SIZE) return null
        if ((bytes[0].toInt() and 0xFF) != WatchLinkProtocol.ADV_VERSION) return null
        val flags = bytes[1].toInt() and 0xFF
        return Parsed(linkWindow = flags and WatchLinkProtocol.ADV_FLAG_LINK_WINDOW != 0, id = bytes.copyOfRange(2, 10))
    }
}
