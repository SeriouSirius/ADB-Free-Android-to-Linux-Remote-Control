package com.androidlinuxremote.agent.protocol

import com.androidlinuxremote.agent.proto.Envelope
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

object ProtocolConstants {
    /** Fixed 6-byte big-endian outer header: [channel:u8][flags:u8][payload_len:u32]. */
    const val HEADER_LEN: Int = 6

    /** Hard cap on any single frame payload (8 MiB). */
    const val MAX_PAYLOAD_LEN: Int = 8 * 1024 * 1024

    /** Leading 8-byte big-endian pts_us prefix inside video and audio payloads. */
    const val VIDEO_PTS_LEN: Int = 8
    const val AUDIO_PTS_LEN: Int = 8

    /** Wire protocol version exchanged in Handshake. */
    const val PROTOCOL_VERSION: Int = 1

    /** Default TCP port for LAN / USB-Tethering connections. */
    const val DEFAULT_TCP_PORT: Int = 27183

    // Multiplexed channels
    const val CHANNEL_VIDEO: Byte = 0x01
    const val CHANNEL_CONTROL: Byte = 0x02
    const val CHANNEL_PING_PONG: Byte = 0x03
    const val CHANNEL_AUDIO: Byte = 0x04

    // Video flags (channel = 0x01)
    const val VIDEO_FLAG_NONE: Byte = 0x00
    const val VIDEO_FLAG_CONFIG: Byte = 0x01
    const val VIDEO_FLAG_KEYFRAME: Byte = 0x02

    // Control flags (channel = 0x02)
    const val CONTROL_FLAG_RAW_PROTOBUF: Byte = 0x00

    // Ping/Pong flags (channel = 0x03)
    const val PING_FLAG_PING: Byte = 0x00
    const val PING_FLAG_PONG: Byte = 0x01

    // Audio flags (channel = 0x04)
    const val AUDIO_FLAG_PCM_S16LE: Byte = 0x00
    const val AUDIO_FLAG_OPUS: Byte = 0x01
}

class ProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class VideoPayload(
    val ptsUs: Long,
    val nalBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoPayload) return false
        return ptsUs == other.ptsUs && nalBytes.contentEquals(other.nalBytes)
    }

    override fun hashCode(): Int {
        var result = ptsUs.hashCode()
        result = 31 * result + nalBytes.contentHashCode()
        return result
    }
}

/**
 * Outer multiplexing frame identical across Wi-Fi TCP, Bluetooth RFCOMM, and USB transports.
 */
data class Frame(
    val channel: Byte,
    val flags: Byte,
    val payload: ByteArray,
) {
    init {
        if (payload.size > ProtocolConstants.MAX_PAYLOAD_LEN) {
            throw ProtocolException(
                "Frame payload length ${payload.size} exceeds hard cap of ${ProtocolConstants.MAX_PAYLOAD_LEN} bytes"
            )
        }
    }

    fun isVideoConfig(): Boolean =
        channel == ProtocolConstants.CHANNEL_VIDEO &&
            (flags.toInt() and ProtocolConstants.VIDEO_FLAG_CONFIG.toInt()) != 0

    fun isVideoKeyframe(): Boolean =
        channel == ProtocolConstants.CHANNEL_VIDEO &&
            (flags.toInt() and ProtocolConstants.VIDEO_FLAG_KEYFRAME.toInt()) != 0

    fun decodeEnvelope(): Envelope {
        return try {
            Envelope.parseFrom(payload)
        } catch (e: Exception) {
            throw ProtocolException("Failed to decode Protobuf Envelope", e)
        }
    }

    fun parseVideoPayload(): VideoPayload {
        if (payload.size < ProtocolConstants.VIDEO_PTS_LEN) {
            throw ProtocolException(
                "Invalid video payload: expected at least ${ProtocolConstants.VIDEO_PTS_LEN} bytes, got ${payload.size}"
            )
        }
        val ptsUs = ByteBuffer.wrap(payload, 0, ProtocolConstants.VIDEO_PTS_LEN)
            .order(ByteOrder.BIG_ENDIAN)
            .long
        val nal = payload.copyOfRange(ProtocolConstants.VIDEO_PTS_LEN, payload.size)
        return VideoPayload(ptsUs = ptsUs, nalBytes = nal)
    }

    fun parseAudioPayload(): Pair<Long, ByteArray> {
        if (payload.size < ProtocolConstants.AUDIO_PTS_LEN) {
            throw ProtocolException(
                "Invalid audio payload: expected at least ${ProtocolConstants.AUDIO_PTS_LEN} bytes, got ${payload.size}"
            )
        }
        val ptsUs = ByteBuffer.wrap(payload, 0, ProtocolConstants.AUDIO_PTS_LEN)
            .order(ByteOrder.BIG_ENDIAN)
            .long
        val data = payload.copyOfRange(ProtocolConstants.AUDIO_PTS_LEN, payload.size)
        return ptsUs to data
    }

    fun parsePingTimestamp(): Long {
        if (payload.size != 8) {
            throw ProtocolException("Invalid ping/pong payload: expected 8 bytes, got ${payload.size}")
        }
        return ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).long
    }

    fun encodeHeader(): ByteArray {
        val header = ByteArray(ProtocolConstants.HEADER_LEN)
        header[0] = channel
        header[1] = flags
        val len = payload.size
        header[2] = ((len ushr 24) and 0xFF).toByte()
        header[3] = ((len ushr 16) and 0xFF).toByte()
        header[4] = ((len ushr 8) and 0xFF).toByte()
        header[5] = (len and 0xFF).toByte()
        return header
    }

    fun encodeToBytes(): ByteArray {
        val header = encodeHeader()
        val out = ByteArray(header.size + payload.size)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(payload, 0, out, header.size, payload.size)
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Frame) return false
        return channel == other.channel &&
            flags == other.flags &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = channel.toInt()
        result = 31 * result + flags.toInt()
        result = 31 * result + payload.contentHashCode()
        return result
    }

    companion object {
        fun fromEnvelope(envelope: Envelope): Frame {
            return Frame(
                channel = ProtocolConstants.CHANNEL_CONTROL,
                flags = ProtocolConstants.CONTROL_FLAG_RAW_PROTOBUF,
                payload = envelope.toByteArray(),
            )
        }

        fun video(flags: Byte, ptsUs: Long, nalBytes: ByteArray): Frame {
            val totalLen = ProtocolConstants.VIDEO_PTS_LEN + nalBytes.size
            if (totalLen > ProtocolConstants.MAX_PAYLOAD_LEN) {
                throw ProtocolException("Video payload length $totalLen exceeds hard cap")
            }
            val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
            buf.putLong(ptsUs)
            buf.put(nalBytes)
            return Frame(
                channel = ProtocolConstants.CHANNEL_VIDEO,
                flags = flags,
                payload = buf.array(),
            )
        }

        fun audio(flags: Byte, ptsUs: Long, audioBytes: ByteArray): Frame {
            val totalLen = ProtocolConstants.AUDIO_PTS_LEN + audioBytes.size
            if (totalLen > ProtocolConstants.MAX_PAYLOAD_LEN) {
                throw ProtocolException("Audio payload length $totalLen exceeds hard cap")
            }
            val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
            buf.putLong(ptsUs)
            buf.put(audioBytes)
            return Frame(
                channel = ProtocolConstants.CHANNEL_AUDIO,
                flags = flags,
                payload = buf.array(),
            )
        }

        fun ping(timestampMs: Long): Frame {
            val payload = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(timestampMs).array()
            return Frame(
                channel = ProtocolConstants.CHANNEL_PING_PONG,
                flags = ProtocolConstants.PING_FLAG_PING,
                payload = payload,
            )
        }

        fun pong(timestampMs: Long): Frame {
            val payload = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(timestampMs).array()
            return Frame(
                channel = ProtocolConstants.CHANNEL_PING_PONG,
                flags = ProtocolConstants.PING_FLAG_PONG,
                payload = payload,
            )
        }
    }
}
