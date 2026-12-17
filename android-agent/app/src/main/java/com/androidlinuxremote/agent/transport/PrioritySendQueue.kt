package com.androidlinuxremote.agent.transport

import com.androidlinuxremote.agent.protocol.Frame
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Three-tier priority outbound queue:
 * 1. Control (`0x02`), Ping/Pong (`0x03`), and SPS/PPS video config packets (highest priority).
 * 2. Audio (`0x04`, bounded ring that evicts oldest stale chunk if backed up so A/V stays in sync).
 * 3. Video (`0x01`, drops non-keyframes under back-pressure and triggers IDR on consecutive drops).
 */
class PrioritySendQueue(
    controlCapacity: Int = 64,
    audioCapacity: Int = 3,
    videoCapacity: Int = 8,
    private val keyframeDropThreshold: Int = 1,
    private val onRequestKeyframe: () -> Unit = {},
) {
    private val controlChannel = Channel<Frame>(capacity = controlCapacity)
    private val audioChannel = Channel<Frame>(capacity = audioCapacity)
    private val videoChannel = Channel<Frame>(capacity = videoCapacity)
    private val consecutiveVideoDrops = AtomicInteger(0)
    private val awaitingKeyframeAfterDrop = AtomicBoolean(false)

    suspend fun enqueueControl(frame: Frame) {
        controlChannel.send(frame)
    }

    /**
     * Enqueues a real-time audio frame (`channel = 0x04`). If the audio queue is full due to
     * socket back-pressure, evicts the oldest queued audio chunk so playback latency never drifts.
     */
    fun enqueueAudio(frame: Frame): Boolean {
        if (audioChannel.trySend(frame).isSuccess) {
            return true
        }
        // Evict one stale audio chunk and enqueue the freshest one.
        audioChannel.tryReceive()
        return audioChannel.trySend(frame).isSuccess
    }

    /**
     * Enqueues a video frame (`channel = 0x01`), dropping non-keyframes immediately if back-pressured.
     * Once any video frame is dropped, subsequent P-frames are skipped until the next IDR keyframe
     * arrives so H.265/HEVC decoders never receive orphan slices referencing missing POC frames.
     * Returns `true` if queued, `false` if dropped.
     */
    suspend fun enqueueVideo(frame: Frame): Boolean {
        if (frame.isVideoConfig()) {
            // Never drop VPS/SPS/PPS config packets; route via high-priority channel so decoder always gets config first.
            controlChannel.send(frame)
            return true
        }

        val isKeyframe = frame.isVideoKeyframe()
        if (!isKeyframe && awaitingKeyframeAfterDrop.get()) {
            val drops = consecutiveVideoDrops.incrementAndGet()
            if (drops == keyframeDropThreshold) {
                onRequestKeyframe()
            }
            return false
        }

        val result = videoChannel.trySend(frame)
        if (result.isSuccess) {
            if (isKeyframe) {
                awaitingKeyframeAfterDrop.set(false)
                consecutiveVideoDrops.set(0)
            } else if (consecutiveVideoDrops.getAndSet(0) >= keyframeDropThreshold) {
                onRequestKeyframe()
            }
            return true
        }

        if (isKeyframe) {
            // Drain stale queued video frames so the fresh IDR keyframe goes out immediately.
            while (videoChannel.tryReceive().isSuccess) { /* discard stale frames */ }
            val retry = videoChannel.trySend(frame)
            if (retry.isSuccess) {
                awaitingKeyframeAfterDrop.set(false)
                consecutiveVideoDrops.set(0)
                return true
            }
        }

        awaitingKeyframeAfterDrop.set(true)
        val drops = consecutiveVideoDrops.incrementAndGet()
        if (drops == keyframeDropThreshold) {
            onRequestKeyframe()
        }
        return false
    }

    /**
     * Receives the next outbound frame with strict priority:
     * `controlChannel` -> `audioChannel` -> `videoChannel`.
     */
    suspend fun receiveNext(): Frame? {
        // Fast path: always drain pending control frames, then audio frames, before video.
        controlChannel.tryReceive().getOrNull()?.let { return it }
        audioChannel.tryReceive().getOrNull()?.let { return it }

        return select<Frame?> {
            controlChannel.onReceiveCatching { res ->
                res.getOrNull() ?: drainRemainingNonNull()
            }
            audioChannel.onReceiveCatching { res ->
                res.getOrNull() ?: drainRemainingNonNull()
            }
            videoChannel.onReceiveCatching { res ->
                res.getOrNull() ?: drainRemainingNonNull()
            }
        }
    }

    private fun drainRemainingNonNull(): Frame? {
        controlChannel.tryReceive().getOrNull()?.let { return it }
        audioChannel.tryReceive().getOrNull()?.let { return it }
        videoChannel.tryReceive().getOrNull()?.let { return it }
        return null
    }

    suspend fun driveWriter(transport: Transport) {
        while (true) {
            val frame = receiveNext() ?: break
            transport.writeFrame(frame)
        }
    }

    fun close() {
        controlChannel.close()
        audioChannel.close()
        videoChannel.close()
    }
}
