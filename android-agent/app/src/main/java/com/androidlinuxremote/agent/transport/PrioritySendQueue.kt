package com.androidlinuxremote.agent.transport

import com.androidlinuxremote.agent.protocol.Frame
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.util.concurrent.atomic.AtomicInteger

/**
 * Two-channel priority outbound queue preventing video back-pressure from starving control/clipboard frames.
 *
 * Policy:
 * - Control (`0x02`) and Ping/Pong (`0x03`) frames are always drained before video frames (`0x01`).
 * - SPS/PPS config packets (`flags & 0x01`) are never dropped.
 * - Under back-pressure, queued non-keyframe video frames are dropped and an IDR keyframe is requested
 *   once consecutive drops cross [keyframeDropThreshold].
 */
class PrioritySendQueue(
    controlCapacity: Int = 64,
    videoCapacity: Int = 4,
    private val keyframeDropThreshold: Int = 3,
    private val onRequestKeyframe: () -> Unit = {},
) {
    private val controlChannel = Channel<Frame>(capacity = controlCapacity)
    private val videoChannel = Channel<Frame>(capacity = videoCapacity)
    private val consecutiveVideoDrops = AtomicInteger(0)

    suspend fun enqueueControl(frame: Frame) {
        controlChannel.send(frame)
    }

    /**
     * Enqueues a video frame (`channel = 0x01`), dropping non-keyframes immediately if back-pressured.
     * Returns `true` if queued, `false` if dropped due to back-pressure.
     */
    suspend fun enqueueVideo(frame: Frame): Boolean {
        if (frame.isVideoConfig()) {
            // Never drop SPS/PPS config packets; route via high-priority channel so decoder always gets config first.
            controlChannel.send(frame)
            return true
        }

        val result = videoChannel.trySend(frame)
        if (result.isSuccess) {
            if (consecutiveVideoDrops.getAndSet(0) >= keyframeDropThreshold) {
                onRequestKeyframe()
            }
            return true
        }

        if (frame.isVideoKeyframe()) {
            // Evict one stale queued video frame to make room for an IDR keyframe.
            videoChannel.tryReceive()
            val retry = videoChannel.trySend(frame)
            if (retry.isSuccess) {
                consecutiveVideoDrops.set(0)
                return true
            }
        }

        val drops = consecutiveVideoDrops.incrementAndGet()
        if (drops == keyframeDropThreshold) {
            onRequestKeyframe()
        }
        return false
    }

    /**
     * Receives the next outbound frame with strict bias toward [controlChannel].
     */
    suspend fun receiveNext(): Frame? {
        // Fast path: drain any pending control frames first.
        val immediate = controlChannel.tryReceive()
        if (immediate.isSuccess) {
            return immediate.getOrNull()
        }

        return select<Frame?> {
            controlChannel.onReceiveCatching { res ->
                res.getOrNull() ?: videoChannel.receiveCatching().getOrNull()
            }
            videoChannel.onReceiveCatching { res ->
                res.getOrNull() ?: controlChannel.receiveCatching().getOrNull()
            }
        }
    }

    suspend fun driveWriter(transport: Transport) {
        while (true) {
            val frame = receiveNext() ?: break
            transport.writeFrame(frame)
        }
    }

    fun close() {
        controlChannel.close()
        videoChannel.close()
    }
}
