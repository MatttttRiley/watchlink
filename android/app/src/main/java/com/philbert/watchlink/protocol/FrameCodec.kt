package com.philbert.watchlink.protocol

enum class FrameType(val code: Int) {
    NOTIFICATION(1),
    ACK(2),
    COMMAND(3),
    HEALTH(4),
    LINK(5),
    ;

    companion object {
        fun fromCode(code: Int): FrameType? = entries.firstOrNull { it.code == code }
    }
}

data class Frame(
    val type: FrameType,
    val seq: Int,
    val total: Int,
    val chunked: Boolean,
    val more: Boolean,
    val payload: ByteArray,
)

class Reassembler {
    private var type: FrameType? = null
    private var total: Int = 0
    private var nextSeq: Int = 0
    private val parts = ArrayList<ByteArray>()
    private var startedAtMillis: Long = 0

    fun push(frame: Frame, nowMillis: Long): ByteArray? {
        if (startedAtMillis != 0L && nowMillis - startedAtMillis > 5_000) {
            reset()
        }
        if (!frame.chunked && frame.seq == 0 && frame.total == 1 && !frame.more) {
            reset()
            return frame.payload
        }
        if (frame.seq == 0) {
            reset()
            type = frame.type
            total = frame.total
            startedAtMillis = nowMillis
        }
        if (frame.type != type || frame.seq != nextSeq || frame.total != total) {
            reset()
            throw ProtocolException("bad_chunk")
        }
        parts += frame.payload
        nextSeq += 1
        val done = !frame.more && nextSeq == total
        if (!done) return null
        val size = parts.sumOf { it.size }
        val out = ByteArray(size)
        var pos = 0
        for (part in parts) {
            part.copyInto(out, pos)
            pos += part.size
        }
        reset()
        return out
    }

    fun reset() {
        type = null
        total = 0
        nextSeq = 0
        parts.clear()
        startedAtMillis = 0
    }
}

object FrameCodec {
    fun encode(type: FrameType, payload: ByteArray, writeCap: Int): List<ByteArray> {
        if (writeCap < WatchLinkProtocol.MIN_WRITE_CAP) {
            throw ProtocolException("ATT payload $writeCap is too small to frame")
        }
        val chunkSize = writeCap - WatchLinkProtocol.FRAME_HEADER_SIZE
        if (payload.size <= chunkSize) {
            return listOf(frame(type, 0, 1, chunked = false, more = false, payload))
        }
        val count = (payload.size + chunkSize - 1) / chunkSize
        if (count > 0xFFFF) throw ProtocolException("too_large")
        return List(count) { index ->
            val start = index * chunkSize
            val end = minOf(start + chunkSize, payload.size)
            frame(
                type = type,
                seq = index,
                total = count,
                chunked = true,
                more = index != count - 1,
                payload = payload.copyOfRange(start, end),
            )
        }
    }

    fun decode(bytes: ByteArray): Frame {
        if (bytes.size < WatchLinkProtocol.FRAME_HEADER_SIZE) {
            throw ProtocolException("short frame")
        }
        val flags = bytes[0].toInt() and 0xFF
        val type = FrameType.fromCode(bytes[1].toInt() and 0xFF)
            ?: throw ProtocolException("bad frame type")
        val seq = u16(bytes, 2)
        val total = u16(bytes, 4)
        val length = u16(bytes, 6)
        if (total == 0 || seq >= total) throw ProtocolException("bad_chunk")
        if (WatchLinkProtocol.FRAME_HEADER_SIZE + length != bytes.size) {
            throw ProtocolException("bad_chunk")
        }
        val chunked = flags and 0x01 != 0
        val more = flags and 0x02 != 0
        if (chunked != (total > 1)) throw ProtocolException("bad_chunk")
        if (more != (seq != total - 1)) throw ProtocolException("bad_chunk")
        return Frame(
            type = type,
            seq = seq,
            total = total,
            chunked = chunked,
            more = more,
            payload = bytes.copyOfRange(WatchLinkProtocol.FRAME_HEADER_SIZE, bytes.size),
        )
    }

    private fun frame(
        type: FrameType,
        seq: Int,
        total: Int,
        chunked: Boolean,
        more: Boolean,
        payload: ByteArray,
    ): ByteArray {
        val out = ByteArray(WatchLinkProtocol.FRAME_HEADER_SIZE + payload.size)
        var flags = 0x04
        if (chunked) flags = flags or 0x01
        if (more) flags = flags or 0x02
        out[0] = flags.toByte()
        out[1] = type.code.toByte()
        putU16(out, 2, seq)
        putU16(out, 4, total)
        putU16(out, 6, payload.size)
        payload.copyInto(out, WatchLinkProtocol.FRAME_HEADER_SIZE)
        return out
    }

    private fun u16(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
    }

    private fun putU16(out: ByteArray, offset: Int, value: Int) {
        out[offset] = (value shr 8).toByte()
        out[offset + 1] = (value and 0xFF).toByte()
    }
}
