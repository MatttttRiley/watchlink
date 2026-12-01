package com.philbert.watchlink.protocol

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object CryptoBox {
    private val random = SecureRandom()
    private val ecParams by lazy {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        (generator.generateKeyPair().public as ECPublicKey).params
    }

    fun newKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        return generator.generateKeyPair()
    }

    fun encodePublic(key: PublicKey): ByteArray {
        val point = (key as ECPublicKey).w
        return byteArrayOf(0x04) + unsigned(point.affineX, 32) + unsigned(point.affineY, 32)
    }

    fun decodePublic(uncompressed: ByteArray): PublicKey {
        if (uncompressed.size != 65 || uncompressed[0] != 0x04.toByte()) {
            throw ProtocolException("Watch public key must be a 65-byte uncompressed P-256 point")
        }
        val x = BigInteger(1, uncompressed.copyOfRange(1, 33))
        val y = BigInteger(1, uncompressed.copyOfRange(33, 65))
        val spec = ECPublicKeySpec(ECPoint(x, y), ecParams)
        return KeyFactory.getInstance("EC").generatePublic(spec)
    }

    /**
     * P-256 x coordinate as 32 unsigned big-endian bytes.
     * Platform APIs sometimes drop a leading zero or add a sign byte.
     */
    fun sharedSecret(ourPrivate: PrivateKey, theirPublic: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(ourPrivate)
        agreement.doPhase(theirPublic, true)
        return fit32(agreement.generateSecret())
    }

    fun linkKey(sharedSecret: ByteArray, sessionId: ByteArray): ByteArray {
        require(sessionId.size == 8) { "session id is 8 bytes" }
        return hkdfSha256(
            ikm = sharedSecret,
            salt = sessionId,
            info = WatchLinkProtocol.HKDF_INFO.toByteArray(Charsets.UTF_8),
            length = 32,
        )
    }

    fun fingerprint(linkKey: ByteArray): String {
        val mac = hmac(linkKey, WatchLinkProtocol.FP_INFO.toByteArray(Charsets.UTF_8))
        val n = ((mac[0].toInt() and 0xFF) shl 16) or
            ((mac[1].toInt() and 0xFF) shl 8) or
            (mac[2].toInt() and 0xFF)
        return (n % 1_000_000).toString().padStart(6, '0')
    }

    fun phoneHelloProof(linkKey: ByteArray, nonce: ByteArray, watchId: ByteArray): ByteArray {
        return hmac(linkKey, labeled(WatchLinkProtocol.HELLO_PHONE_INFO, nonce, watchId))
    }

    fun watchHelloProof(
        linkKey: ByteArray,
        watchNonce: ByteArray,
        phoneNonce: ByteArray,
        watchId: ByteArray,
    ): ByteArray {
        return hmac(
            linkKey,
            labeled(WatchLinkProtocol.HELLO_WATCH_INFO, watchNonce, phoneNonce, watchId),
        )
    }

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val extract = Mac.getInstance("HmacSHA256")
        val saltKey = if (salt.isEmpty()) ByteArray(32) else salt
        extract.init(SecretKeySpec(saltKey, "HmacSHA256"))
        val prk = extract.doFinal(ikm)
        val okm = ByteArray(length)
        var previous = ByteArray(0)
        var written = 0
        var counter = 1
        while (written < length) {
            val expand = Mac.getInstance("HmacSHA256")
            expand.init(SecretKeySpec(prk, "HmacSHA256"))
            expand.update(previous)
            expand.update(info)
            expand.update(counter.toByte())
            previous = expand.doFinal()
            val take = minOf(previous.size, length - written)
            previous.copyInto(okm, written, 0, take)
            written += take
            counter += 1
        }
        return okm
    }

    fun b64(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    fun b64Decode(text: String): ByteArray = try {
        Base64.getUrlDecoder().decode(text)
    } catch (e: IllegalArgumentException) {
        throw ProtocolException("Bad base64url")
    }

    fun hex(data: ByteArray): String = data.joinToString("") { "%02X".format(it) }

    fun hexDecode(text: String): ByteArray {
        val clean = text.trim()
        if (clean.length % 2 != 0 || clean.any { it.digitToIntOrNull(16) == null }) {
            throw ProtocolException("Bad hex")
        }
        return ByteArray(clean.length / 2) { index ->
            clean.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    private fun hmac(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    private fun labeled(label: String, vararg parts: ByteArray): ByteArray {
        val head = label.toByteArray(Charsets.UTF_8)
        val out = ByteArray(head.size + parts.sumOf { it.size })
        head.copyInto(out)
        var pos = head.size
        for (part in parts) {
            part.copyInto(out, pos)
            pos += part.size
        }
        return out
    }

    private fun unsigned(value: BigInteger, len: Int): ByteArray = fit(value.toByteArray(), len)

    private fun fit32(raw: ByteArray): ByteArray = fit(raw, 32)

    private fun fit(raw: ByteArray, len: Int): ByteArray {
        val stripped = if (raw.size > len && raw[0] == 0.toByte()) {
            raw.copyOfRange(raw.size - len, raw.size)
        } else {
            raw
        }
        if (stripped.size > len) {
            throw ProtocolException("ECDH secret is longer than $len bytes")
        }
        val out = ByteArray(len)
        stripped.copyInto(out, len - stripped.size)
        return out
    }
}
