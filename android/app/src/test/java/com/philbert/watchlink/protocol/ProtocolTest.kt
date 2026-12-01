package com.philbert.watchlink.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    @Test
    fun hkdfMatchesRfc5869Case1() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c)
        val info = byteArrayOf(
            0xf0.toByte(), 0xf1.toByte(), 0xf2.toByte(), 0xf3.toByte(), 0xf4.toByte(),
            0xf5.toByte(), 0xf6.toByte(), 0xf7.toByte(), 0xf8.toByte(), 0xf9.toByte(),
        )
        val expected = hex(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
        )
        val okm = CryptoBox.hkdfSha256(ikm, salt, info, 42)
        assertArrayEquals(expected, okm)
    }

    @Test
    fun bothSidesDeriveTheSameLinkKey() {
        val watch = CryptoBox.newKeyPair()
        val phone = CryptoBox.newKeyPair()
        val watchSecret = CryptoBox.sharedSecret(watch.private, phone.public)
        val phoneSecret = CryptoBox.sharedSecret(phone.private, watch.public)
        assertArrayEquals(watchSecret, phoneSecret)
        val session = CryptoBox.randomBytes(8)
        val watchKey = CryptoBox.linkKey(watchSecret, session)
        val phoneKey = CryptoBox.linkKey(phoneSecret, session)
        assertArrayEquals(watchKey, phoneKey)
        assertEquals(6, CryptoBox.fingerprint(watchKey).length)
        val encoded = CryptoBox.encodePublic(watch.public)
        val decoded = CryptoBox.decodePublic(encoded)
        val again = CryptoBox.sharedSecret(phone.private, decoded)
        assertArrayEquals(phoneSecret, again)
    }

    @Test
    fun framesRoundTripAtMinimumAndPreferredMtu() {
        val payload = ByteArray(100) { it.toByte() }
        for (writeCap in listOf(20, 244)) {
            val frames = FrameCodec.encode(FrameType.NOTIFICATION, payload, writeCap)
            val assembler = Reassembler()
            var done: ByteArray? = null
            frames.forEachIndexed { index, frame ->
                val decoded = FrameCodec.decode(frame)
                assertEquals(index, decoded.seq)
                done = assembler.push(decoded, 0)
            }
            assertNotNull(done)
            assertArrayEquals(payload, done)
        }
    }

    @Test
    fun notificationJsonKeepsTheContractFields() {
        val json = Messages.notificationJson(
            WatchNotification(
                id = "abc",
                appPackage = "com.example.chat",
                appName = "Messages",
                title = "Ada",
                body = "On my way",
                timestampMillis = 1732660000000,
                category = "msg",
            ),
        )
        val fields = MiniJson.parseObject(json)
        assertEquals("ntfy", fields.str("t"))
        assertEquals(1, fields.int("v"))
        assertEquals("abc", fields.str("id"))
        assertEquals("com.example.chat", fields.str("app"))
        assertEquals("Messages", fields.str("name"))
        assertEquals("Ada", fields.str("title"))
        assertEquals("On my way", fields.str("body"))
        assertEquals(1732660000000L, fields.long("ts"))
        assertEquals("msg", fields.str("cat"))
    }

    @Test
    fun bodyTruncatesOnACodePointBoundary() {
        val body = "é".repeat(3000)
        val cut = truncateUtf8(body, WatchLinkProtocol.MAX_BODY_BYTES)
        assertTrue(cut.toByteArray(Charsets.UTF_8).size <= WatchLinkProtocol.MAX_BODY_BYTES)
        assertTrue(cut.endsWith("…"))
    }

    @Test
    fun qrAndManualCodesParse() {
        val pair = CryptoBox.newKeyPair()
        val pk = CryptoBox.b64(CryptoBox.encodePublic(pair.public))
        val json = """
            {"v":1,"wid":"0123456789ABCDEF","name":"Ada Watch","sid":"A1B2C3D4E5F60718","pk":"$pk","confirm":"7K4P","exp":1764432000}
        """.trim()
        val offer = LinkPayload.parseQr(json)
        assertEquals("0123456789ABCDEF", offer.watchId)
        assertEquals("7K4P", offer.confirm)
        val uri = "watchlink://link?v=1&wid=0123456789ABCDEF&name=Ada%20Watch&sid=A1B2C3D4E5F60718&pk=$pk&confirm=7k4p&exp=1764432000"
        val fromUri = LinkPayload.parseQr(uri)
        assertEquals("Ada Watch", fromUri.name)
        assertEquals("7K4P", fromUri.confirm)
        val manual = LinkPayload.parseManual("wl1-a1b2c3d4-7k4p")
        assertEquals("A1B2C3D4", manual.sessionPrefixHex)
        assertEquals("7K4P", manual.confirm)
        assertTrue(fromUri.sessionId.startsWith(manual.sessionPrefixHex))
    }

    @Test
    fun jsonEscapesQuotes() {
        val text = MiniJson.obj("body" to "say \"hi\"\n")
        val fields = MiniJson.parseObject(text)
        assertEquals("say \"hi\"\n", fields.str("body"))
    }

    private fun hex(value: String): ByteArray = CryptoBox.hexDecode(value)
}
