package com.androidlinuxremote.agent.transport

import com.androidlinuxremote.agent.protocol.Frame
import com.androidlinuxremote.agent.protocol.ProtocolConstants
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PrioritySendQueueTest {

    @Test
    fun controlPreemptsQueuedVideoFrames() = runTest {
        val queue = PrioritySendQueue(controlCapacity = 8, videoCapacity = 4)

        val v1 = Frame.video(ProtocolConstants.VIDEO_FLAG_NONE, 1L, byteArrayOf(1))
        val v2 = Frame.video(ProtocolConstants.VIDEO_FLAG_NONE, 2L, byteArrayOf(2))
        val c1 = Frame(ProtocolConstants.CHANNEL_CONTROL, ProtocolConstants.CONTROL_FLAG_RAW_PROTOBUF, byteArrayOf(10))
        val p1 = Frame.ping(99L)

        assertTrue(queue.enqueueVideo(v1))
        assertTrue(queue.enqueueVideo(v2))
        queue.enqueueControl(c1)
        queue.enqueueControl(p1)

        assertEquals(c1, queue.receiveNext())
        assertEquals(p1, queue.receiveNext())
        assertEquals(v1, queue.receiveNext())
        assertEquals(v2, queue.receiveNext())
    }

    @Test
    fun dropsStaleVideoAndRequestsKeyframeWithoutDroppingConfig() = runTest {
        val keyframeRequests = AtomicInteger(0)
        val queue = PrioritySendQueue(
            controlCapacity = 8,
            videoCapacity = 2,
            keyframeDropThreshold = 2,
            onRequestKeyframe = { keyframeRequests.incrementAndGet() },
        )

        val v1 = Frame.video(ProtocolConstants.VIDEO_FLAG_NONE, 1L, byteArrayOf(1))
        val v2 = Frame.video(ProtocolConstants.VIDEO_FLAG_NONE, 2L, byteArrayOf(2))
        val v3 = Frame.video(ProtocolConstants.VIDEO_FLAG_NONE, 3L, byteArrayOf(3))
        val v4 = Frame.video(ProtocolConstants.VIDEO_FLAG_NONE, 4L, byteArrayOf(4))
        val cfg = Frame.video(ProtocolConstants.VIDEO_FLAG_CONFIG, 5L, byteArrayOf(0, 0, 0, 1, 0x67))

        assertTrue(queue.enqueueVideo(v1))
        assertTrue(queue.enqueueVideo(v2))
        // Queue full -> non-keyframes dropped
        assertFalse(queue.enqueueVideo(v3))
        assertFalse(queue.enqueueVideo(v4))
        assertEquals(1, keyframeRequests.get())

        // Config packet must NEVER be dropped even when video queue is full
        assertTrue(queue.enqueueVideo(cfg))
        assertEquals(cfg, queue.receiveNext())
    }

    @Test
    fun audioPreemptsVideoAndEvictsOldestChunkWhenFull() = runTest {
        val queue = PrioritySendQueue(controlCapacity = 8, audioCapacity = 2, videoCapacity = 4)

        val v1 = Frame.video(ProtocolConstants.VIDEO_FLAG_NONE, 1L, byteArrayOf(1))
        val a1 = Frame.audio(ProtocolConstants.AUDIO_FLAG_PCM_S16LE, 10L, byteArrayOf(10, 0))
        val a2 = Frame.audio(ProtocolConstants.AUDIO_FLAG_PCM_S16LE, 20L, byteArrayOf(20, 0))
        val a3 = Frame.audio(ProtocolConstants.AUDIO_FLAG_PCM_S16LE, 30L, byteArrayOf(30, 0))
        val c1 = Frame.ping(99L)

        assertTrue(queue.enqueueVideo(v1))
        assertTrue(queue.enqueueAudio(a1))
        assertTrue(queue.enqueueAudio(a2))
        // Audio queue capacity is 2 -> a1 evicted, a2 and a3 retained.
        assertTrue(queue.enqueueAudio(a3))
        queue.enqueueControl(c1)

        // Strict priority: control -> audio (a2, a3) -> video (v1).
        assertEquals(c1, queue.receiveNext())
        assertEquals(a2, queue.receiveNext())
        assertEquals(a3, queue.receiveNext())
        assertEquals(v1, queue.receiveNext())
    }

    @Test
    fun skipsOrphanPFramesAfterDropUntilKeyframeArrives() = runTest {
        val keyframeRequests = AtomicInteger(0)
        val queue = PrioritySendQueue(
            controlCapacity = 8,
            audioCapacity = 3,
            videoCapacity = 1,
            keyframeDropThreshold = 1,
            onRequestKeyframe = { keyframeRequests.incrementAndGet() },
        )

        val p1 = Frame.video(ProtocolConstants.VIDEO_FLAG_NONE, 1L, byteArrayOf(1))
        val p2 = Frame.video(ProtocolConstants.VIDEO_FLAG_NONE, 2L, byteArrayOf(2))
        val p3 = Frame.video(ProtocolConstants.VIDEO_FLAG_NONE, 3L, byteArrayOf(3))
        val idr = Frame.video(ProtocolConstants.VIDEO_FLAG_KEYFRAME, 4L, byteArrayOf(4))
        val p4 = Frame.video(ProtocolConstants.VIDEO_FLAG_NONE, 5L, byteArrayOf(5))

        assertTrue(queue.enqueueVideo(p1))
        // Queue full -> p2 drops and triggers immediate keyframe request
        assertFalse(queue.enqueueVideo(p2))
        assertEquals(1, keyframeRequests.get())
        // Drain p1 so queue has space; p3 must still be skipped until IDR arrives
        assertEquals(p1, queue.receiveNext())
        assertFalse(queue.enqueueVideo(p3))
        // IDR clears the drop gate and resumes normal P-frame forwarding
        assertTrue(queue.enqueueVideo(idr))
        assertEquals(idr, queue.receiveNext())
        assertTrue(queue.enqueueVideo(p4))
        assertEquals(p4, queue.receiveNext())
    }
}
