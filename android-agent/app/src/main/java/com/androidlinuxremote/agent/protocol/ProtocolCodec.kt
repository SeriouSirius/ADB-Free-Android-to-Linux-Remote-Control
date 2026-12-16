package com.androidlinuxremote.agent.protocol

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream

data class FrameHeader(
    val channel: Byte,
    val flags: Byte,
    val payloadLen: Int,
)

/**
 * Big-endian 6-byte outer frame reader/writer shared by all Android transports.
 */
object ProtocolCodec {

    fun decodeHeader(header: ByteArray): FrameHeader {
        if (header.size != ProtocolConstants.HEADER_LEN) {
            throw ProtocolException("Expected ${ProtocolConstants.HEADER_LEN}-byte header, got ${header.size}")
        }
        val channel = header[0]
        val flags = header[1]
        val unsignedLen: Long =
            ((header[2].toLong() and 0xFF) shl 24) or
                ((header[3].toLong() and 0xFF) shl 16) or
                ((header[4].toLong() and 0xFF) shl 8) or
                (header[5].toLong() and 0xFF)

        if (unsignedLen > ProtocolConstants.MAX_PAYLOAD_LEN.toLong()) {
            throw ProtocolException(
                "Frame payload length $unsignedLen exceeds hard cap of ${ProtocolConstants.MAX_PAYLOAD_LEN} bytes"
            )
        }
        return FrameHeader(channel = channel, flags = flags, payloadLen = unsignedLen.toInt())
    }

    fun readFrame(input: InputStream): Frame {
        val dataIn = if (input is DataInputStream) input else DataInputStream(input)
        val headerBytes = ByteArray(ProtocolConstants.HEADER_LEN)
        dataIn.readFully(headerBytes)

        val header = decodeHeader(headerBytes)
        val payload = ByteArray(header.payloadLen)
        if (header.payloadLen > 0) {
            dataIn.readFully(payload)
        }
        return Frame(channel = header.channel, flags = header.flags, payload = payload)
    }

    fun writeFrame(output: OutputStream, frame: Frame) {
        val header = frame.encodeHeader()
        output.write(header)
        if (frame.payload.isNotEmpty()) {
            output.write(frame.payload)
        }
        output.flush()
    }
}
