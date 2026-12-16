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
    val bitrateBps: Int = 6_000_000,
    val fps: Int = 60,
    val iFrameIntervalSec: Int = 2,
) {
    /** H.264 hardware encoders require even dimensions. */
    val alignedWidth: Int get() = (width and 1.inv()).coerceAtLeast(2)
    val alignedHeight: Int get() = (height and 1.inv()).coerceAtLeast(2)
}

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

    fun start(config: EncoderConfig) {
        stop()
        currentConfig = config

        val width = config.alignedWidth
        val height = config.alignedHeight
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)

        configureCodecWithLowLatencyFallback(codec, width, height, config)
        val surface = codec.createInputSurface()
        codec.start()

        val display = mediaProjection.createVirtualDisplay(
            VIRTUAL_DISPLAY_NAME,
            width,
            height,
            config.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null,
        )

        mediaCodec = codec
        inputSurface = surface
        virtualDisplay = display
        running.set(true)

        drainJob = scope.launch(Dispatchers.IO) {
            drainOutputLoop(codec)
        }
        Log.i(TAG, "Started H.264 ScreenEncoder ${width}x${height} @ ${config.fps}fps, ${config.bitrateBps}bps")
    }

    /**
     * Tears down and recreates the VirtualDisplay and MediaCodec with updated dimensions
     * (e.g., on screen rotation). Fresh SPS/PPS config packets are emitted automatically.
     */
    fun reconfigure(newConfig: EncoderConfig) {
        Log.i(TAG, "Reconfiguring ScreenEncoder to ${newConfig.alignedWidth}x${newConfig.alignedHeight}")
        start(newConfig)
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
        val clamped = bitrateBps.coerceIn(200_000, 20_000_000)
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

    fun stop() {
        running.set(false)
        drainJob?.cancel()
        drainJob = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        runCatching { mediaCodec?.stop() }
        runCatching { mediaCodec?.release() }
        mediaCodec = null

        runCatching { inputSurface?.release() }
        inputSurface = null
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

    private fun configureCodecWithLowLatencyFallback(
        codec: MediaCodec,
        width: Int,
        height: Int,
        config: EncoderConfig,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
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
