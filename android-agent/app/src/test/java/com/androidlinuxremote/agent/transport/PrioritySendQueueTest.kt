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
}
