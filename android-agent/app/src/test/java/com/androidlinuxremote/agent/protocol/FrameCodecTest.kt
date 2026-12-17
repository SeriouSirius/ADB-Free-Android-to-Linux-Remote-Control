package com.androidlinuxremote.agent.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class FrameCodecTest {

    @Test
    fun goldenVideoFrameEncodingMatchesRust() {
        val nal = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E)
        val frame = Frame.video(
            flags = ProtocolConstants.VIDEO_FLAG_CONFIG,
            ptsUs = 0x0102030405060708L,
            nalBytes = nal,
        )
        val raw = frame.encodeToBytes()

        val expected = byteArrayOf(
            0x01, // channel = VIDEO
            0x01, // flags = CONFIG (SPS/PPS)
            0x00, 0x00, 0x00, 0x10, // payload_len = 16 (8 pts + 8 nal)
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, // pts_us big-endian
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E, // Annex-B NAL
        )
        assertArrayEquals(expected, raw)

        val decoded = ProtocolCodec.readFrame(ByteArrayInputStream(raw))
        assertEquals(frame, decoded)
        val parsed = decoded.parseVideoPayload()
        assertEquals(0x0102030405060708L, parsed.ptsUs)
        assertArrayEquals(nal, parsed.nalBytes)
    }

    @Test
    fun pingPongRoundtrip() {
        val ping = Frame.ping(1_700_000_000_000L)
        val pong = Frame.pong(1_700_000_000_000L)
        val out = ByteArrayOutputStream()
        ProtocolCodec.writeFrame(out, ping)
        ProtocolCodec.writeFrame(out, pong)

        val input = ByteArrayInputStream(out.toByteArray())
        val r1 = ProtocolCodec.readFrame(input)
        val r2 = ProtocolCodec.readFrame(input)

        assertEquals(ProtocolConstants.CHANNEL_PING_PONG, r1.channel)
        assertEquals(ProtocolConstants.PING_FLAG_PING, r1.flags)
        assertEquals(1_700_000_000_000L, r1.parsePingTimestamp())

        assertEquals(ProtocolConstants.CHANNEL_PING_PONG, r2.channel)
        assertEquals(ProtocolConstants.PING_FLAG_PONG, r2.flags)
        assertEquals(1_700_000_000_000L, r2.parsePingTimestamp())
    }

    @Test
    fun rejectsPayloadOver8MiB() {
        val oversized = ProtocolConstants.MAX_PAYLOAD_LEN + 1
        val header = byteArrayOf(
            ProtocolConstants.CHANNEL_VIDEO,
            ProtocolConstants.VIDEO_FLAG_KEYFRAME,
            ((oversized ushr 24) and 0xFF).toByte(),
            ((oversized ushr 16) and 0xFF).toByte(),
            ((oversized ushr 8) and 0xFF).toByte(),
            (oversized and 0xFF).toByte(),
        )
        assertThrows(ProtocolException::class.java) {
            ProtocolCodec.readFrame(ByteArrayInputStream(header))
        }
    }

    @Test
    fun goldenAudioFrameEncodingMatchesRust() {
        val pcm = byteArrayOf(0x01, 0x00, 0xFF.toByte(), 0x7F)
        val frame = Frame.audio(
            flags = ProtocolConstants.AUDIO_FLAG_PCM_S16LE,
            ptsUs = 20_000L,
            audioBytes = pcm,
        )
        val raw = frame.encodeToBytes()

        val expected = byteArrayOf(
            0x04, // channel = AUDIO
            0x00, // flags = PCM_S16LE
            0x00, 0x00, 0x00, 0x0C, // payload_len = 12 (8 pts + 4 pcm)
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x4E, 0x20, // pts_us = 20000
            0x01, 0x00, 0xFF.toByte(), 0x7F, // pcm_s16le samples
        )
        assertArrayEquals(expected, raw)

        val decoded = ProtocolCodec.readFrame(ByteArrayInputStream(raw))
        val (pts, data) = decoded.parseAudioPayload()
        assertEquals(20_000L, pts)
        assertArrayEquals(pcm, data)
    }
}
