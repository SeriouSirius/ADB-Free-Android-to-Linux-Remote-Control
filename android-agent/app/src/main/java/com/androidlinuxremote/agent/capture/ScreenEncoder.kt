package com.androidlinuxremote.agent.capture

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.androidlinuxremote.agent.protocol.Frame
import com.androidlinuxremote.agent.protocol.ProtocolConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

data class EncoderConfig(
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val bitrateBps: Int = 16_000_000,
    val fps: Int = 60,
    val iFrameIntervalSec: Int = 2,
    /** Optional cap on the shorter edge; `0` preserves full native resolution. */
    val maxShortEdge: Int = 0,
) {
    private val scale: Double
        get() {
            if (maxShortEdge <= 0) return 1.0
            val shortEdge = minOf(width, height).coerceAtLeast(1)
            return if (shortEdge > maxShortEdge) maxShortEdge.toDouble() / shortEdge else 1.0
        }

    val alignedWidth: Int
        get() = ((width * scale).toInt() and 1.inv()).coerceAtLeast(2)

    val alignedHeight: Int
        get() = ((height * scale).toInt() and 1.inv()).coerceAtLeast(2)
}

data class EncodedSize(
    val width: Int,
    val height: Int,
)

/**
 * Captures the Android screen via [MediaProjection] + [VirtualDisplay] and encodes
 * low-latency Annex-B H.264 NAL units using [MediaCodec].
 *
 * Raw NAL units bypass Protobuf and are emitted directly as `channel = 0x01` frames:
 * `[8-byte big-endian pts_us][raw Annex-B NAL unit(s)]`.
 */
class ScreenEncoder(
    private val mediaProjection: MediaProjection,
    private val scope: CoroutineScope,
    private val onEncodedFrame: suspend (Frame) -> Unit,
) {
    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var drainJob: Job? = null
    private val running = AtomicBoolean(false)

    @Volatile
    var currentConfig: EncoderConfig? = null
        private set

    @Volatile
    var activeEncodedSize: EncodedSize? = null
        private set

    /**
     * Stops any previous encoder, configures [MediaCodec] at the highest supported resolution
     * up to [config] (native by default), invokes [onBeforeStart] with the exact encoded dimensions
     * (so `Handshake` / `DisplayMetrics` is sent cleanly before new frames), and starts streaming.
     */
    suspend fun start(
        config: EncoderConfig,
        onBeforeStart: (suspend (EncodedSize) -> Unit)? = null,
    ): EncodedSize {
        stopEncoderOnly()
        currentConfig = config

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val size = fitToEncoderCapabilities(codec, config.alignedWidth, config.alignedHeight)
        val effectiveDpi = if (config.width > 0) {
            (config.densityDpi * size.width / config.width).coerceAtLeast(120)
        } else {
            config.densityDpi
        }

        configureCodecWithFallback(codec, size.width, size.height, config)
        val surface = codec.createInputSurface()

        // Emit Handshake / DisplayMetrics after the old encoder is stopped and before new frames flow.
        onBeforeStart?.invoke(size)

        codec.start()

        // On Android 14+ (API 34+), reuse the existing VirtualDisplay across rotations and client
        // reconnects (creating a second VirtualDisplay on the same MediaProjection token can fail).
        // On Android <= 13 (API < 34), recreate the VirtualDisplay cleanly to avoid OEM resize quirks.
        val existingDisplay = virtualDisplay
        if (existingDisplay != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            existingDisplay.resize(size.width, size.height, effectiveDpi)
            existingDisplay.surface = surface
        } else {
            runCatching { existingDisplay?.release() }
            virtualDisplay = mediaProjection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                size.width,
                size.height,
                effectiveDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null,
            )
        }

        mediaCodec = codec
        inputSurface = surface
        activeEncodedSize = size
        running.set(true)

        drainJob = scope.launch(Dispatchers.IO) {
            drainOutputLoop(codec)
        }
        Log.i(
            TAG,
            "Started H.264 ScreenEncoder ${size.width}x${size.height} (native ${config.width}x${config.height}) @ ${config.fps}fps, ${config.bitrateBps}bps",
        )
        return size
    }

    fun requestKeyframe() {
        val codec = mediaCodec ?: return
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec.setParameters(params)
            Log.d(TAG, "Requested IDR sync frame from MediaCodec")
        }.onFailure {
            Log.w(TAG, "Failed to request sync frame", it)
        }
    }

    fun updateBitrate(bitrateBps: Int) {
        val codec = mediaCodec ?: return
        val clamped = bitrateBps.coerceIn(200_000, 40_000_000)
        currentConfig = currentConfig?.copy(bitrateBps = clamped)
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
            }
            codec.setParameters(params)
            Log.i(TAG, "Updated MediaCodec bitrate to $clamped bps")
        }.onFailure {
            Log.w(TAG, "Failed to update bitrate", it)
        }
    }

    /** Stops encoding while keeping the VirtualDisplay alive for fast client reconnect / rotation. */
    fun stopEncoderOnly() {
        running.set(false)
        drainJob?.cancel()
        drainJob = null

        runCatching { virtualDisplay?.surface = null }

        runCatching { mediaCodec?.stop() }
        runCatching { mediaCodec?.release() }
        mediaCodec = null

        runCatching { inputSurface?.release() }
        inputSurface = null
        activeEncodedSize = null
    }

    /** Releases MediaCodec, Surface, and the VirtualDisplay when the service stops. */
    fun release() {
        stopEncoderOnly()
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
    }

    private fun fitToEncoderCapabilities(
        codec: MediaCodec,
        requestedWidth: Int,
        requestedHeight: Int,
    ): EncodedSize {
        val caps = runCatching {
            codec.codecInfo
                .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                .videoCapabilities
        }.getOrNull() ?: return EncodedSize(requestedWidth, requestedHeight)

        val wAlign = caps.widthAlignment.coerceAtLeast(2)
        val hAlign = caps.heightAlignment.coerceAtLeast(2)

        fun alignDown(value: Int, alignment: Int): Int =
            ((value / alignment) * alignment).coerceAtLeast(alignment)

        var w = alignDown(requestedWidth, wAlign)
        var h = alignDown(requestedHeight, hAlign)
        if (caps.isSizeSupported(w, h)) {
            return EncodedSize(w, h)
        }

        // Proportionally step down only when the hardware H.264 encoder does not support native size.
        var factor = 0.9
        while (factor >= 0.25) {
            w = alignDown((requestedWidth * factor).toInt(), wAlign)
            h = alignDown((requestedHeight * factor).toInt(), hAlign)
            if (caps.isSizeSupported(w, h)) {
                Log.w(
                    TAG,
                    "Encoder does not support ${requestedWidth}x${requestedHeight}; scaled to ${w}x${h}",
                )
                return EncodedSize(w, h)
            }
            factor -= 0.05
        }

        val fallbackW = alignDown(minOf(requestedWidth, caps.supportedWidths.upper), wAlign)
        val fallbackH = alignDown(minOf(requestedHeight, caps.supportedHeights.upper), hAlign)
        Log.w(TAG, "Using clamped encoder bounds ${fallbackW}x${fallbackH}")
        return EncodedSize(fallbackW, fallbackH)
    }

    private fun createBaseFormat(
        width: Int,
        height: Int,
        config: EncoderConfig,
    ): MediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateBps)
        setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, config.iFrameIntervalSec)
        // Repeat SPS/PPS before IDR frames when supported for fast recovery after packet drops.
        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
    }

    private fun configureCodecWithFallback(
        codec: MediaCodec,
        width: Int,
        height: Int,
        config: EncoderConfig,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Try low-latency + VBR first for sharp UI text and minimal frame delay.
            try {
                val fmt = createBaseFormat(width, height, config).apply {
                    setInteger(MediaFormat.KEY_LATENCY, 1)
                    setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                    )
                }
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Device rejected KEY_LATENCY/VBR; trying KEY_LATENCY only", e)
            }

            try {
                val lowLatencyFormat = createBaseFormat(width, height, config).apply {
                    setInteger(MediaFormat.KEY_LATENCY, 1)
                }
                codec.configure(lowLatencyFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Device rejected KEY_LATENCY=1; falling back to standard encoder config", e)
            }
        }

        codec.configure(createBaseFormat(width, height, config), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    private suspend fun drainOutputLoop(codec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()

        while (running.get() && scope.isActive) {
            val outputIndex = try {
                codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
            } catch (e: IllegalStateException) {
                if (running.get()) {
                    Log.w(TAG, "MediaCodec dequeue interrupted", e)
                }
                break
            }

            when {
                outputIndex >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outputIndex)
                    if (outBuf != null && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        val nalBytes = ByteArray(bufferInfo.size)
                        outBuf.get(nalBytes)

                        var flags = ProtocolConstants.VIDEO_FLAG_NONE.toInt()
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            flags = flags or ProtocolConstants.VIDEO_FLAG_CONFIG.toInt()
                        }
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                            flags = flags or ProtocolConstants.VIDEO_FLAG_KEYFRAME.toInt()
                        }

                        val frame = Frame.video(
                            flags = flags.toByte(),
                            ptsUs = bufferInfo.presentationTimeUs,
                            nalBytes = nalBytes,
                        )
                        onEncodedFrame(frame)
                    }
                    runCatching { codec.releaseOutputBuffer(outputIndex, false) }
                }

                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    Log.d(TAG, "MediaCodec output format changed: ${codec.outputFormat}")
                }
            }
        }
    }

    companion object {
        private const val TAG = "ScreenEncoder"
        private const val VIRTUAL_DISPLAY_NAME = "AndroidLinuxRemoteDisplay"
        private const val DEQUEUE_TIMEOUT_US = 10_000L
    }
}
