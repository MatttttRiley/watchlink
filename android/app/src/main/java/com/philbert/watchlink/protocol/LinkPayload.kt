package com.philbert.watchlink.protocol

data class LinkOffer(
    val watchId: String,
    val name: String,
    val sessionId: String,
    val publicKey: ByteArray,
    val confirm: String,
    val expEpochSec: Long,
)

data class ManualCode(
    val sessionPrefixHex: String,
    val confirm: String,
)

object LinkPayload {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val manual = Regex("^WL1-([0-9A-Fa-f]{8})-([0-9A-Za-z]{4})$")

    fun parseQr(raw: String): LinkOffer {
        val text = raw.trim()
        val fields = if (text.startsWith("watchlink://")) parseUri(text) else MiniJson.parseObject(text)
        val version = fields.int("v") ?: throw ProtocolException("QR is missing v")
        if (version != WatchLinkProtocol.VERSION) {
            throw ProtocolException("Unsupported link version $version")
        }
        val watchId = hexId(fields.str("wid"), "watch id")
        val sessionId = hexId(fields.str("sid"), "session id")
        val name = fields.str("name")?.trim().orEmpty()
        if (name.isEmpty() || name.length > 32) {
            throw ProtocolException("Watch name must be 1 to 32 characters")
        }
        val pkText = fields.str("pk") ?: throw ProtocolException("QR is missing pk")
        val publicKey = CryptoBox.b64Decode(pkText)
        CryptoBox.decodePublic(publicKey)
        val confirm = normalizeConfirm(fields.str("confirm") ?: throw ProtocolException("QR is missing confirm"))
        val exp = fields.long("exp") ?: throw ProtocolException("QR is missing exp")
        return LinkOffer(watchId, name, sessionId, publicKey, confirm, exp)
    }

    fun parseManual(raw: String): ManualCode {
        val match = manual.matchEntire(raw.trim().uppercase())
            ?: throw ProtocolException("Enter the code as WL1-XXXXXXXX-YYYY")
        return ManualCode(
            sessionPrefixHex = match.groupValues[1].uppercase(),
            confirm = normalizeConfirm(match.groupValues[2]),
        )
    }

    fun normalizeConfirm(raw: String): String {
        val mapped = raw.trim().uppercase().map { ch ->
            when (ch) {
                'I', 'L' -> '1'
                'O' -> '0'
                'U' -> 'V'
                else -> ch
            }
        }.joinToString("")
        if (mapped.length != 4 || mapped.any { it !in ALPHABET }) {
            throw ProtocolException("Confirmation code must be 4 characters")
        }
        return mapped
    }

    private fun parseUri(text: String): Map<String, JsonValue> {
        val query = text.substringAfter('?', missingDelimiterValue = "")
        if (!text.startsWith("watchlink://link")) {
            throw ProtocolException("QR is not a WatchLink code")
        }
        if (query.isEmpty()) throw ProtocolException("QR link is missing its fields")
        val map = linkedMapOf<String, JsonValue>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val key = urlDecode(part.substringBefore('='))
            val value = urlDecode(part.substringAfter('=', ""))
            map[key] = if (key == "v" || key == "exp") JsonValue.Num(value) else JsonValue.Str(value)
        }
        return map
    }

    private fun hexId(value: String?, label: String): String {
        val text = value?.trim()?.uppercase() ?: throw ProtocolException("QR is missing $label")
        if (text.length != 16 || text.any { it.digitToIntOrNull(16) == null }) {
            throw ProtocolException("Bad $label")
        }
        return text
    }

    private fun urlDecode(value: String): String {
        val bytes = ArrayList<Byte>()
        var i = 0
        while (i < value.length) {
            when (val ch = value[i]) {
                '+' -> {
                    bytes += ' '.code.toByte()
                    i++
                }
                '%' -> {
                    if (i + 2 >= value.length) throw ProtocolException("Bad QR escape")
                    val code = value.substring(i + 1, i + 3).toIntOrNull(16)
                        ?: throw ProtocolException("Bad QR escape")
                    bytes += code.toByte()
                    i += 3
                }
                else -> {
                    ch.toString().toByteArray(Charsets.UTF_8).forEach { bytes += it }
                    i++
                }
            }
        }
        return bytes.toByteArray().toString(Charsets.UTF_8)
    }
}
