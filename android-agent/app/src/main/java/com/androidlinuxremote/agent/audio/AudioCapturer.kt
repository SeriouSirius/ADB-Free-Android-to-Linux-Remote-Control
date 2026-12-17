package com.androidlinuxremote.agent.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.androidlinuxremote.agent.protocol.Frame
import com.androidlinuxremote.agent.protocol.ProtocolConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Captures internal Android playback audio (media, games, unknown) via standard public
 * `AudioPlaybackCaptureConfiguration` (Android 10+ / API 29+, zero ADB) and emits raw 20ms
 * 48 kHz stereo `pcm_s16le` frames on `channel = 0x04`.
 *
 * Volume tracking runs asynchronously via `VOLUME_CHANGED_ACTION` broadcast + low-frequency
 * background watcher so `captureLoop` performs ZERO Binder IPCs and maintains minimal latency.
 */
class AudioCapturer(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val scope: CoroutineScope,
    private val onAudioFrame: suspend (Frame) -> Unit,
) {
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null
    private var volumeWatchJob: Job? = null
    private var volumeReceiverRegistered: Boolean = false
    private val running = AtomicBoolean(false)

    @Volatile
    private var cachedMaxVol: Int = 15

    @Volatile
    private var cachedMinVol: Int = 0

    @Volatile
    private var cachedGain: Float = 1.0f

    // Virtual remote volume used when PC-Only Audio mode mutes the local Android speaker.
    @Volatile
    private var remoteVolume: Int = 8

    @Volatile
    private var remoteMuted: Boolean = false

    @Volatile
    private var isLocalSpeakerMutedByUs: Boolean = false

    private var savedVolumeBeforeMute: Int = -1
    private var wasMutedBeforeMute: Boolean = false

    private var lastLoggedVolume: Int = -1
    private var lastLoggedMuted: Boolean = false

    val isCapturing: Boolean get() = running.get()

    private val audioManager by lazy {
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (!isLocalSpeakerMutedByUs) {
                refreshMediaVolumeGain()
            }
        }
    }

    /**
     * Starts internal audio capture if Android 10+ and `RECORD_AUDIO` permission is granted.
     * Returns `true` if capture started cleanly, `false` otherwise.
     */
    fun start(sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ): Boolean {
        stop()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.i(TAG, "AudioPlaybackCapture requires Android 10+ (API 29)")
            return false
        }
        if (!hasRecordAudioPermission(context)) {
            Log.i(TAG, "RECORD_AUDIO permission not granted; audio forwarding disabled")
            return false
        }
        return startApi29(sampleRateHz)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun startApi29(sampleRateHz: Int): Boolean {
        val rate = if (sampleRateHz in 16_000..48_000) sampleRateHz else DEFAULT_SAMPLE_RATE_HZ
        // 20ms stereo 16-bit PCM chunk: rate / 50 frames * 2 channels * 2 bytes/sample.
        val chunkBytes = (rate / 50) * CHANNELS * BYTES_PER_SAMPLE

        val minBuf = AudioRecord.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            Log.w(TAG, "AudioRecord.getMinBufferSize failed ($minBuf)")
            return false
        }

        val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val record = runCatching {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf, chunkBytes * 2))
                .setAudioPlaybackCaptureConfig(playbackConfig)
                .build()
        }.onFailure {
            Log.e(TAG, "Failed to build AudioRecord for AudioPlaybackCapture", it)
        }.getOrNull() ?: return false

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize (state=${record.state})")
            runCatching { record.release() }
            return false
        }

        runCatching { record.startRecording() }.onFailure {
            Log.e(TAG, "AudioRecord.startRecording failed", it)
            runCatching { record.release() }
            return false
        }

        audioRecord = record
        running.set(true)
        activeInstance = this
        initVolumeBoundsAndWatchers()

        captureJob = scope.launch(Dispatchers.IO) {
            captureLoop(record, chunkBytes)
        }
        Log.i(
            TAG,
            "Started internal AudioPlaybackCapture (${rate}Hz stereo pcm_s16le, chunk=${chunkBytes}B, pcOnly=$muteLocalSpeaker)",
        )
        return true
    }

    fun stop() {
        running.set(false)
        if (activeInstance === this) {
            activeInstance = null
        }
        captureJob?.cancel()
        captureJob = null
        volumeWatchJob?.cancel()
        volumeWatchJob = null
        if (volumeReceiverRegistered) {
            runCatching { context.applicationContext.unregisterReceiver(volumeReceiver) }
            volumeReceiverRegistered = false
        }
        restoreDeviceSpeakerIfMuted()
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
    }

    fun applyMuteLocalSpeakerMode(enablePcOnly: Boolean) {
        if (!running.get()) return
        if (enablePcOnly && !isLocalSpeakerMutedByUs) {
            enablePcOnlySpeakerMute()
        } else if (!enablePcOnly && isLocalSpeakerMutedByUs) {
            restoreDeviceSpeakerIfMuted()
            refreshMediaVolumeGain()
        }
    }

    fun adjustRemoteVolume(delta: Int) {
        if (!running.get()) return
        val next = (remoteVolume + delta).coerceIn(cachedMinVol, cachedMaxVol)
        remoteVolume = next
        remoteMuted = (next <= cachedMinVol)
        updateRemoteGainSummary()
        // Keep Android device speaker muted in PC-Only mode.
        if (isLocalSpeakerMutedByUs) {
            ensureDeviceSpeakerMuted()
        }
    }

    fun toggleRemoteMute() {
        if (!running.get()) return
        remoteMuted = !remoteMuted
        updateRemoteGainSummary()
        if (isLocalSpeakerMutedByUs) {
            ensureDeviceSpeakerMuted()
        }
    }

    private fun initVolumeBoundsAndWatchers() {
        runCatching {
            cachedMaxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            cachedMinVol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                audioManager.getStreamMinVolume(AudioManager.STREAM_MUSIC)
            } else {
                0
            }
        }

        if (muteLocalSpeaker) {
            enablePcOnlySpeakerMute()
        } else {
            refreshMediaVolumeGain()
        }

        runCatching {
            val filter = IntentFilter(ACTION_VOLUME_CHANGED)
            ContextCompat.registerReceiver(
                context.applicationContext,
                volumeReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED,
            )
            volumeReceiverRegistered = true
        }.onFailure {
            Log.w(TAG, "Could not register volume broadcast receiver; falling back to background watcher", it)
        }

        // Lightweight fallback poll completely off the real-time AudioRecord read loop.
        volumeWatchJob = scope.launch(Dispatchers.Default) {
            while (running.get() && isActive) {
                delay(VOLUME_WATCH_INTERVAL_MS)
                if (!isLocalSpeakerMutedByUs) {
                    refreshMediaVolumeGain()
                }
            }
        }
    }

    private fun enablePcOnlySpeakerMute() {
        runCatching {
            val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val muted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
            savedVolumeBeforeMute = curVol
            wasMutedBeforeMute = muted
            remoteVolume = if (muted) cachedMinVol else curVol.coerceIn(cachedMinVol, cachedMaxVol)
            remoteMuted = muted || remoteVolume <= cachedMinVol
            isLocalSpeakerMutedByUs = true
            updateRemoteGainSummary()
            ensureDeviceSpeakerMuted()
            Log.i(TAG, "Enabled PC-Only audio: muted local speaker (saved vol=$curVol/$cachedMaxVol)")
        }.onFailure {
            Log.w(TAG, "Failed to mute local speaker for PC-Only mode", it)
            isLocalSpeakerMutedByUs = false
            refreshMediaVolumeGain()
        }
    }

    private fun ensureDeviceSpeakerMuted() {
        runCatching {
            if (!audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_MUTE,
                    0,
                )
            }
            if (!audioManager.isStreamMute(AudioManager.STREAM_MUSIC) &&
                audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) > 0
            ) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            }
        }
    }

    private fun restoreDeviceSpeakerIfMuted() {
        if (!isLocalSpeakerMutedByUs) return
        isLocalSpeakerMutedByUs = false
        runCatching {
            if (!wasMutedBeforeMute) {
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_UNMUTE,
                    0,
                )
                if (savedVolumeBeforeMute > 0 &&
                    audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
                ) {
                    audioManager.setStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        savedVolumeBeforeMute.coerceIn(cachedMinVol, cachedMaxVol),
                        0,
                    )
                }
            }
            Log.i(TAG, "Restored Android local speaker volume (saved vol=$savedVolumeBeforeMute)")
        }.onFailure {
            Log.w(TAG, "Failed to restore local speaker volume", it)
        }
    }

    private fun updateRemoteGainSummary() {
        val gain = computeVolumeGain(
            currentVolume = remoteVolume,
            maxVolume = cachedMaxVol,
            isMuted = remoteMuted,
            minVolume = cachedMinVol,
        )
        cachedGain = gain
        val pct = String.format(Locale.US, "%.2f%%", gain * 100f)
        lastVolumeSummary = if (remoteMuted) {
            "PC-only muted ($remoteVolume/$cachedMaxVol)"
        } else {
            "PC-only $remoteVolume/$cachedMaxVol (gain $pct)"
        }
        Log.i(TAG, "Remote PC audio volume -> $lastVolumeSummary")
    }

    private fun refreshMediaVolumeGain() {
        runCatching {
            val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val muted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
            val gain = computeVolumeGain(
                currentVolume = curVol,
                maxVolume = cachedMaxVol,
                isMuted = muted,
                minVolume = cachedMinVol,
            )
            cachedGain = gain
            if (curVol != lastLoggedVolume || muted != lastLoggedMuted) {
                lastLoggedVolume = curVol
                lastLoggedMuted = muted
                val pct = String.format(Locale.US, "%.2f%%", gain * 100f)
                lastVolumeSummary = if (muted) {
                    "muted ($curVol/$cachedMaxVol)"
                } else {
                    "$curVol/$cachedMaxVol (gain $pct)"
                }
                Log.i(TAG, "STREAM_MUSIC volume -> $lastVolumeSummary")
            }
        }
    }

    private suspend fun captureLoop(record: AudioRecord, chunkBytes: Int) {
        val buf = ByteArray(chunkBytes)
        var silentRun = SILENT_TAIL_CHUNKS

        while (running.get() && scope.isActive) {
            val read = try {
                record.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "AudioRecord read interrupted: ${e.message}")
                }
                break
            }

            if (read <= 0) {
                if (read < 0) {
                    Log.w(TAG, "AudioRecord read error: $read")
                    break
                }
                continue
            }

            // Volatile read only — zero Binder IPC on the real-time audio capture thread.
            applyGainPcm16Le(buf, read, cachedGain)

            if (isAllZero(buf, read)) {
                // Emit a few trailing silent frames to avoid click/pop when media pauses, then save bandwidth.
                if (silentRun >= SILENT_TAIL_CHUNKS) {
                    continue
                }
                silentRun++
            } else {
                silentRun = 0
            }

            val payload = buf.copyOf(read)
            val ptsUs = SystemClock.elapsedRealtimeNanos() / 1_000L
            val frame = Frame.audio(
                flags = ProtocolConstants.AUDIO_FLAG_PCM_S16LE,
                ptsUs = ptsUs,
                audioBytes = payload,
            )
            onAudioFrame(frame)
        }
    }

    companion object {
        private const val TAG = "AudioCapturer"
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        const val DEFAULT_SAMPLE_RATE_HZ = 48_000
        const val CHANNELS = 2
        private const val BYTES_PER_SAMPLE = 2
        private const val SILENT_TAIL_CHUNKS = 3
        private const val VOLUME_WATCH_INTERVAL_MS = 750L

        @Volatile
        var lastVolumeSummary: String = ""
            private set

        /** When true, mutes the Android device speaker during audio capture so sound plays only on Linux PC. */
        @Volatile
        var muteLocalSpeaker: Boolean = true

        @Volatile
        private var activeInstance: AudioCapturer? = null

        fun isPcOnlyAudioActive(): Boolean {
            val inst = activeInstance ?: return false
            return inst.running.get() && inst.isLocalSpeakerMutedByUs
        }

        fun setMuteLocalSpeakerPreference(enabled: Boolean) {
            muteLocalSpeaker = enabled
            activeInstance?.applyMuteLocalSpeakerMode(enabled)
        }

        fun adjustActiveRemoteVolume(delta: Int) {
            activeInstance?.adjustRemoteVolume(delta)
        }

        fun toggleActiveRemoteMute() {
            activeInstance?.toggleRemoteMute()
        }

        fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        fun hasRecordAudioPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

        fun canCaptureAudio(context: Context): Boolean =
            isSupported() && hasRecordAudioPermission(context)

        /**
         * Logarithmic perceptual volume fader mapping Android `STREAM_MUSIC` volume
         * into `[0.0, 1.0]` using a -48 dB to 0 dB exponential taper.
         *
         * Examples:
         * - 0 / 15 -> 0.0 (muted)
         * - 5 / 15 (33%) -> -32 dB ~= 0.0251 linear
         * - 8 / 16 (50%) -> -24 dB ~= 0.0631 linear
         * - 15 / 15 (100%) -> 0 dB = 1.0 linear
         */
        fun computeVolumeGain(
            currentVolume: Int,
            maxVolume: Int,
            isMuted: Boolean,
            minVolume: Int = 0,
        ): Float {
            if (isMuted || maxVolume <= minVolume || currentVolume <= minVolume) return 0f
            if (currentVolume >= maxVolume) return 1f

            val span = (maxVolume - minVolume).toDouble()
            val ratio = ((currentVolume - minVolume).toDouble() / span).coerceIn(0.0, 1.0)
            val taperDb = -48.0 * (1.0 - ratio)
            return 10.0.pow(taperDb / 20.0).toFloat()
        }

        /** Scales signed 16-bit little-endian PCM samples in-place by [gain]. */
        fun applyGainPcm16Le(buf: ByteArray, length: Int, gain: Float) {
            if (gain >= 0.999f) return
            if (gain <= 0.00005f) {
                buf.fill(0, 0, length.coerceAtMost(buf.size))
                return
            }
            val limit = (length.coerceAtMost(buf.size) and 1.inv())
            var i = 0
            while (i < limit) {
                val sample = ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort()
                val scaled = (sample * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                buf[i] = (scaled and 0xFF).toByte()
                buf[i + 1] = ((scaled shr 8) and 0xFF).toByte()
                i += 2
            }
        }

        internal fun isAllZero(data: ByteArray, length: Int): Boolean {
            for (i in 0 until length) {
                if (data[i].toInt() != 0) return false
            }
            return true
        }
    }
}
