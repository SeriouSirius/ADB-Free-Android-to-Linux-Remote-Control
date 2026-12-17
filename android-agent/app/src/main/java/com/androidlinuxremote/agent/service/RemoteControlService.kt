package com.androidlinuxremote.agent.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.androidlinuxremote.agent.MainActivity
import com.androidlinuxremote.agent.R
import com.androidlinuxremote.agent.audio.AudioCapturer
import com.androidlinuxremote.agent.capture.EncoderConfig
import com.androidlinuxremote.agent.capture.ScreenEncoder
import com.androidlinuxremote.agent.capture.VideoCodec
import com.androidlinuxremote.agent.clipboard.ClipboardBridgeActivity
import com.androidlinuxremote.agent.clipboard.ClipboardSyncManager
import com.androidlinuxremote.agent.input.RemoteAccessibilityService
import com.androidlinuxremote.agent.input.RemoteInputMethodService
import com.androidlinuxremote.agent.proto.AudioConfig
import com.androidlinuxremote.agent.proto.DisplayMetrics as ProtoDisplayMetrics
import com.androidlinuxremote.agent.proto.Envelope
import com.androidlinuxremote.agent.proto.Handshake
import com.androidlinuxremote.agent.protocol.Frame
import com.androidlinuxremote.agent.protocol.ProtocolConstants
import com.androidlinuxremote.agent.transport.MdnsAdvertiser
import com.androidlinuxremote.agent.transport.PrioritySendQueue
import com.androidlinuxremote.agent.transport.TcpTransportServer
import com.androidlinuxremote.agent.transport.TlsIdentity
import com.androidlinuxremote.agent.transport.Transport
import com.androidlinuxremote.agent.transport.TransportCapabilities
import com.androidlinuxremote.agent.transport.UsbAccessoryTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

private data class DisplaySnapshot(
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val rotationDeg: Int,
)

/**
 * ForegroundService managing [MediaProjection], display rotation detection, H.264 [ScreenEncoder],
 * mDNS (`NsdManager`), TLS pairing, and transport-agnostic sessions across Wi-Fi TLS/TCP,
 * Bluetooth RFCOMM, and USB AOA.
 */
class RemoteControlService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val encoderMutex = Mutex()
    private val sessionMutex = Mutex()

    private var mediaProjection: MediaProjection? = null
    private var screenEncoder: ScreenEncoder? = null
    private var audioCapturer: AudioCapturer? = null
    private var tcpServer: TcpTransportServer? = null
    private var mdnsAdvertiser: MdnsAdvertiser? = null

    private var tcpAcceptJob: Job? = null
    private var usbSessionJob: Job? = null
    private var activeSessionJob: Job? = null

    private val activeSendQueue = AtomicReference<PrioritySendQueue?>(null)
    private val activeTransport = AtomicReference<Transport?>(null)

    @Volatile
    private var lastSystemSnapshot = DisplaySnapshot(1080, 1920, DisplayMetrics.DENSITY_DEFAULT, 0)

    @Volatile
    private var targetSnapshot = DisplaySnapshot(1080, 1920, DisplayMetrics.DENSITY_DEFAULT, 0)

    @Volatile
    private var requestedBitrateBps: Int = 16_000_000

    @Volatile
    private var requestedFps: Int = 60

    @Volatile
    private var activeSessionCodec: VideoCodec = VideoCodec.H264

    @Volatile
    private var videoStreamingPaused: Boolean = false

    @Volatile
    private var activeTransportCaps: TransportCapabilities = TransportCapabilities.WIFI_LAN

    private val displayManager by lazy {
        getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    }

    private val clipboardManager by lazy {
        getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }

    private val primaryClipChangedListener = ClipboardManager.OnPrimaryClipChangedListener {
        ClipboardSyncManager.readAndPushLocalClipboard(this, explicitTrigger = false)
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system/user")
            stopSessionAndSelf()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width <= 0 || height <= 0) return
            val sys = readSystemDisplaySnapshot()
            Log.i(
                TAG,
                "MediaProjection.onCapturedContentResize: ${width}x${height} (system=${sys.width}x${sys.height} rot=${sys.rotationDeg})",
            )
            applyTargetSnapshot(
                DisplaySnapshot(
                    width = width,
                    height = height,
                    densityDpi = sys.densityDpi,
                    rotationDeg = sys.rotationDeg,
                ),
                source = "onCapturedContentResize",
            )
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            checkSystemDisplayChanged("onDisplayChanged")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        checkSystemDisplayChanged("onConfigurationChanged")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSessionAndSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val port = intent.getIntExtra(EXTRA_PORT, ProtocolConstants.DEFAULT_TCP_PORT)
                val useTls = intent.getBooleanExtra(EXTRA_USE_TLS, true)
                preferredDefaultCodec =
                    VideoCodec.fromWireName(intent.getStringExtra(EXTRA_CODEC)) ?: preferredDefaultCodec

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    Log.e(TAG, "Missing MediaProjection permission result")
                    stopSelf()
                    return START_NOT_STICKY
                }

                // Foreground service MUST be active with mediaProjection type BEFORE calling getMediaProjection().
                promoteToForeground(port, useTls)
                startRemoteServer(resultCode, resultData, port, useTls)
                return START_NOT_STICKY
            }
            ACTION_ATTACH_USB -> {
                tryStartUsbAoaSession()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanup()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground(port: Int, useTls: Boolean) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)

        val stopIntent = Intent(this, RemoteControlService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openAppPending = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pushClipboardIntent = Intent(this, ClipboardBridgeActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        val pushClipboardPending = PendingIntent.getActivity(
            this,
            2,
            pushClipboardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val modeLabel = if (useTls) "TLS+mDNS" else "TCP+mDNS"
        val notification: Notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText("Port $port ($modeLabel) • ADB-free")
            .setOngoing(true)
            .setContentIntent(openAppPending)
            .addAction(
                android.R.drawable.ic_menu_share,
                getString(R.string.notification_action_push_clipboard),
                pushClipboardPending,
            )
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.notification_action_stop),
                stopPending,
            )
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsType = if (AudioCapturer.hasRecordAudioPermission(this)) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startRemoteServer(resultCode: Int, resultData: Intent, port: Int, useTls: Boolean) {
        cleanup()

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            Log.e(TAG, "getMediaProjection returned null")
            stopSessionAndSelf()
            return
        }

        projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
        mediaProjection = projection
        val initial = readSystemDisplaySnapshot()
        lastSystemSnapshot = initial
        targetSnapshot = initial
        RemoteAccessibilityService.instance?.updateDisplaySize(initial.width, initial.height)
        displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        runCatching { clipboardManager.addPrimaryClipChangedListener(primaryClipChangedListener) }

        val encoder = ScreenEncoder(
            mediaProjection = projection,
            scope = serviceScope,
            onEncodedFrame = { frame ->
                activeSendQueue.get()?.enqueueVideo(frame)
            },
        )
        screenEncoder = encoder

        audioCapturer = AudioCapturer(
            context = this,
            mediaProjection = projection,
            scope = serviceScope,
            onAudioFrame = { frame ->
                activeSendQueue.get()?.enqueueAudio(frame)
            },
        )

        // 1. Prepare TLS Keystore identity (when TLS is enabled).
        val (sslContext, certInfo) = if (useTls) {
            runCatching { TlsIdentity.getOrCreateSslContext() }
                .onFailure { Log.e(TAG, "TLS Keystore init failed; falling back to plain TCP", it) }
                .getOrNull() ?: (null to null)
        } else {
            null to null
        }
        currentPairingPin = certInfo?.pairingPin
        currentCertFingerprint = certInfo?.fingerprintColon
        tlsActive = sslContext != null

        // 2. Advertise `_androidremote._tcp.` via NsdManager for zero-IP LAN auto-discovery.
        val advertiser = MdnsAdvertiser(this)
        advertiser.start(
            port = port,
            tlsEnabled = sslContext != null,
            certFingerprintPrefix = certInfo?.fingerprintHex?.take(12),
        )
        mdnsAdvertiser = advertiser

        // 3. Start TCP/TLS accept loop.
        tcpAcceptJob = serviceScope.launch(Dispatchers.IO) {
            val server = TcpTransportServer(port, sslContext)
            tcpServer = server
            isRunning = true
            Log.i(TAG, "TCP server listening on port $port (tls=${server.tlsEnabled})")

            try {
                while (isActive) {
                    val transport = try {
                        server.accept()
                    } catch (e: Exception) {
                        if (isActive) {
                            lastError = "TLS/TCP accept failed: ${e.javaClass.simpleName}: ${e.message}"
                            Log.w(TAG, lastError!!, e)
                            delay(200)
                        }
                        continue
                    }
                    lastError = null
                    Log.i(TAG, "Accepted Linux client TCP connection (tls=${server.tlsEnabled})")
                    launchPreemptingSession(transport, encoder)
                }
            } catch (e: Exception) {
                if (isActive) {
                    Log.e(TAG, "TCP server accept loop terminated", e)
                }
            }
        }

        // 4. If USB AOA accessory is already attached, open it too.
        tryStartUsbAoaSession()
    }

    private fun tryStartUsbAoaSession() {
        val encoder = screenEncoder ?: return
        val usbTransport = UsbAccessoryTransport.tryOpenAttached(this) ?: return
        usbSessionJob?.cancel()
        usbSessionJob = launchPreemptingSession(usbTransport, encoder)
    }

    /**
     * Immediately closes any stale/half-open previous client transport and launches the new
     * session serialized by [sessionMutex], enabling instant Wi-Fi auto-reconnect recovery.
     */
    private fun launchPreemptingSession(transport: Transport, encoder: ScreenEncoder): Job {
        val prevTransport = activeTransport.getAndSet(null)
        val prevJob = activeSessionJob
        val nextJob = serviceScope.launch(Dispatchers.IO) {
            if (prevTransport != null) {
                Log.i(TAG, "Preempting previous client session for newly connected client")
                runCatching { prevTransport.close() }
            }
            prevJob?.cancel()
            runSerializedSession(transport, encoder)
        }
        activeSessionJob = nextJob
        return nextJob
    }

    private suspend fun runSerializedSession(transport: Transport, encoder: ScreenEncoder) {
        sessionMutex.withLock {
            activeTransport.set(transport)
            try {
                handleClientSession(transport, encoder)
            } catch (e: Exception) {
                Log.w(TAG, "Client session ended: ${e.message}")
            } finally {
                activeTransport.compareAndSet(transport, null)
                audioCapturer?.stop()
                encoderMutex.withLock {
                    encoder.stopEncoderOnly()
                }
                transport.close()
            }
        }
    }

    private suspend fun handleClientSession(
        transport: Transport,
        encoder: ScreenEncoder,
    ) = coroutineScope {
        activeTransportCaps = transport.capabilities
        videoStreamingPaused = !transport.capabilities.supportsVideo

        val sendQueue = PrioritySendQueue(
            controlCapacity = 64,
            audioCapacity = 3,
            videoCapacity = 8,
            keyframeDropThreshold = 1,
            onRequestKeyframe = { encoder.requestKeyframe() },
        )
        activeSendQueue.set(sendQueue)
        ClipboardSyncManager.attachSender { envelope ->
            serviceScope.launch(Dispatchers.IO) {
                runCatching { sendQueue.enqueueControl(Frame.fromEnvelope(envelope)) }
            }
        }

        val writerJob = launch(Dispatchers.IO) {
            sendQueue.driveWriter(transport)
        }

        val rotationMonitorJob = launch(Dispatchers.Default) {
            while (isActive) {
                delay(500)
                checkSystemDisplayChanged("watchdog")
            }
        }

        try {
            val snap = readSystemDisplaySnapshot()
            lastSystemSnapshot = snap
            targetSnapshot = snap
            RemoteAccessibilityService.instance?.updateDisplaySize(snap.width, snap.height)

            val isLowBandwidth = transport.capabilities.maxRecommendedBitrateBps <= 1_000_000
            requestedBitrateBps = if (isLowBandwidth) {
                transport.capabilities.maxRecommendedBitrateBps
            } else {
                16_000_000.coerceAtMost(transport.capabilities.maxRecommendedBitrateBps)
            }
            requestedFps = transport.capabilities.maxRecommendedFps
            activeSessionCodec = preferredDefaultCodec

            val config = buildEncoderConfig(snap, transport.capabilities)

            encoderMutex.withLock {
                encoder.start(config) { encodedSize ->
                    activeSessionCodec = encodedSize.codec
                    val handshake = buildServerHandshake(encodedSize, snap.rotationDeg)
                    sendQueue.enqueueControl(Frame.fromEnvelope(handshake))
                }
            }

            while (isActive) {
                val frame = transport.readFrame()
                handleIncomingFrame(frame, sendQueue, encoder, transport)
            }
        } finally {
            ClipboardSyncManager.detachSender()
            activeSendQueue.compareAndSet(sendQueue, null)
            rotationMonitorJob.cancel()
            sendQueue.close()
            writerJob.cancel()
        }
    }

    private fun buildServerHandshake(
        encodedSize: com.androidlinuxremote.agent.capture.EncodedSize,
        rotationDeg: Int,
    ): Envelope = Envelope.newBuilder()
        .setHandshake(
            Handshake.newBuilder()
                .setProtocolVersion(ProtocolConstants.PROTOCOL_VERSION)
                .setDeviceName("${Build.MANUFACTURER} ${Build.MODEL} (v0.4.5 api=${Build.VERSION.SDK_INT})".trim())
                .setVideoWidth(encodedSize.width)
                .setVideoHeight(encodedSize.height)
                .setRotationDeg(rotationDeg)
                .setCodec(encodedSize.codec.wireName)
                .build()
        )
        .build()

    private fun buildEncoderConfig(
        snap: DisplaySnapshot,
        caps: TransportCapabilities,
    ): EncoderConfig {
        val isBluetoothLike = caps.maxRecommendedBitrateBps <= 1_000_000
        return EncoderConfig(
            width = snap.width,
            height = snap.height,
            densityDpi = snap.densityDpi,
            bitrateBps = requestedBitrateBps.coerceAtMost(caps.maxRecommendedBitrateBps),
            fps = requestedFps.coerceIn(1, caps.maxRecommendedFps),
            maxShortEdge = if (isBluetoothLike) 480 else 0,
            codec = activeSessionCodec,
        )
    }

    private suspend fun handleIncomingFrame(
        frame: Frame,
        sendQueue: PrioritySendQueue,
        encoder: ScreenEncoder,
        transport: Transport,
    ) {
        when (frame.channel) {
            ProtocolConstants.CHANNEL_PING_PONG -> {
                val ts = frame.parsePingTimestamp()
                if (frame.flags == ProtocolConstants.PING_FLAG_PING) {
                    sendQueue.enqueueControl(Frame.pong(ts))
                }
            }

            ProtocolConstants.CHANNEL_CONTROL -> {
                val envelope = frame.decodeEnvelope()
                when (envelope.payloadCase) {
                    Envelope.PayloadCase.HANDSHAKE -> {
                        val hs = envelope.handshake
                        Log.i(
                            TAG,
                            "Client handshake: ${hs.deviceName} (v${hs.protocolVersion}, codec='${hs.codec}')",
                        )
                        val requestedCodec = VideoCodec.fromWireName(hs.codec)
                        if (requestedCodec != null && requestedCodec != activeSessionCodec) {
                            activeSessionCodec = requestedCodec
                            if (!videoStreamingPaused) {
                                val snap = targetSnapshot
                                val cfg = buildEncoderConfig(snap, transport.capabilities)
                                encoderMutex.withLock {
                                    encoder.start(cfg) { encodedSize ->
                                        activeSessionCodec = encodedSize.codec
                                        val updatedHs = buildServerHandshake(encodedSize, snap.rotationDeg)
                                        sendQueue.enqueueControl(Frame.fromEnvelope(updatedHs))
                                    }
                                }
                            }
                        }
                    }
                    Envelope.PayloadCase.STREAM_CONTROL -> {
                        val sc = envelope.streamControl
                        // Support `--control-only` (max_fps == 0 and target_bitrate_bps == 0 and !request_keyframe).
                        if (sc.maxFps == 0 && sc.targetBitrateBps == 0 && !sc.requestKeyframe) {
                            Log.i(TAG, "Client requested control+clipboard only mode (video paused)")
                            videoStreamingPaused = true
                            encoderMutex.withLock {
                                encoder.stopEncoderOnly()
                            }
                            return
                        }
                        if (sc.targetBitrateBps > 0) {
                            requestedBitrateBps = sc.targetBitrateBps.coerceAtMost(
                                transport.capabilities.maxRecommendedBitrateBps
                            )
                            encoder.updateBitrate(requestedBitrateBps)
                        }
                        if (sc.maxFps > 0) {
                            requestedFps = sc.maxFps.coerceAtMost(transport.capabilities.maxRecommendedFps)
                            if (videoStreamingPaused) {
                                videoStreamingPaused = false
                                val cfg = buildEncoderConfig(targetSnapshot, transport.capabilities)
                                encoderMutex.withLock {
                                    encoder.start(cfg)
                                }
                            }
                        }
                        if (sc.requestKeyframe && !videoStreamingPaused) {
                            encoder.requestKeyframe()
                        }
                    }
                    Envelope.PayloadCase.TOUCH -> {
                        val svc = RemoteAccessibilityService.instance
                        if (svc != null) {
                            svc.updateDisplaySize(targetSnapshot.width, targetSnapshot.height)
                            svc.injectTouch(envelope.touch)
                        } else {
                            Log.w(TAG, "Ignoring TouchEvent: AccessibilityService not enabled")
                        }
                    }
                    Envelope.PayloadCase.KEY -> {
                        val handledByIme = RemoteInputMethodService.instance?.injectKey(envelope.key) == true
                        if (!handledByIme) {
                            RemoteAccessibilityService.instance?.injectKey(envelope.key)
                        }
                    }
                    Envelope.PayloadCase.TEXT -> {
                        val handledByIme = RemoteInputMethodService.instance?.injectText(envelope.text.text) == true
                        if (!handledByIme) {
                            RemoteAccessibilityService.instance?.injectText(envelope.text)
                        }
                    }
                    Envelope.PayloadCase.GLOBAL_ACTION -> {
                        RemoteAccessibilityService.instance?.injectGlobalAction(envelope.globalAction)
                    }
                    Envelope.PayloadCase.CLIPBOARD_SYNC -> {
                        val ack = ClipboardSyncManager.applyRemoteClipboard(this, envelope.clipboardSync)
                        sendQueue.enqueueControl(Frame.fromEnvelope(ack))
                    }
                    Envelope.PayloadCase.CLIPBOARD_ACK -> {
                        Log.d(TAG, "Received ClipboardAck seq=${envelope.clipboardAck.sequenceId}")
                    }
                    Envelope.PayloadCase.AUDIO_CONFIG -> {
                        val ac = envelope.audioConfig
                        val capturer = audioCapturer
                        if (ac.enabled && capturer != null) {
                            val requestedRate = if (ac.sampleRateHz > 0) ac.sampleRateHz else AudioCapturer.DEFAULT_SAMPLE_RATE_HZ
                            val started = capturer.start(requestedRate)
                            val reply = Envelope.newBuilder()
                                .setAudioConfig(
                                    AudioConfig.newBuilder()
                                        .setEnabled(started)
                                        .setCodec("pcm_s16le")
                                        .setSampleRateHz(requestedRate)
                                        .setChannels(AudioCapturer.CHANNELS)
                                        .build()
                                )
                                .build()
                            sendQueue.enqueueControl(Frame.fromEnvelope(reply))
                        } else {
                            capturer?.stop()
                            Log.i(TAG, "Audio forwarding disabled by client")
                        }
                    }
                    Envelope.PayloadCase.DISPLAY_METRICS,
                    Envelope.PayloadCase.PAYLOAD_NOT_SET,
                    null -> Unit
                }
            }

            else -> {
                Log.w(TAG, "Ignoring unexpected inbound frame on channel ${frame.channel}")
            }
        }
    }

    private fun checkSystemDisplayChanged(source: String) {
        val current = readSystemDisplaySnapshot()
        val prev = lastSystemSnapshot
        if (current.width == prev.width &&
            current.height == prev.height &&
            current.rotationDeg == prev.rotationDeg
        ) {
            return
        }
        lastSystemSnapshot = current
        applyTargetSnapshot(current, source)
    }

    private fun applyTargetSnapshot(snapshot: DisplaySnapshot, source: String) {
        val prevTarget = targetSnapshot
        if (snapshot.width == prevTarget.width &&
            snapshot.height == prevTarget.height &&
            snapshot.rotationDeg == prevTarget.rotationDeg
        ) {
            return
        }
        targetSnapshot = snapshot
        RemoteAccessibilityService.instance?.updateDisplaySize(snapshot.width, snapshot.height)
        Log.i(
            TAG,
            "Display changed ($source): ${snapshot.width}x${snapshot.height} rot=${snapshot.rotationDeg}",
        )

        if (videoStreamingPaused) return

        serviceScope.launch(Dispatchers.IO) {
            encoderMutex.withLock {
                val encoder = screenEncoder ?: return@withLock
                val queue = activeSendQueue.get() ?: return@withLock
                val latest = targetSnapshot
                val prevCfg = encoder.currentConfig ?: return@withLock
                if (prevCfg.width == latest.width && prevCfg.height == latest.height) {
                    return@withLock
                }

                val updatedCfg = buildEncoderConfig(latest, activeTransportCaps)
                encoder.start(updatedCfg) { encodedSize ->
                    val metricsEnv = Envelope.newBuilder()
                        .setDisplayMetrics(
                            ProtoDisplayMetrics.newBuilder()
                                .setWidth(encodedSize.width)
                                .setHeight(encodedSize.height)
                                .setRotationDeg(latest.rotationDeg)
                                .build()
                        )
                        .build()
                    queue.enqueueControl(Frame.fromEnvelope(metricsEnv))
                }
            }
        }
    }

    private fun readSystemDisplaySnapshot(): DisplaySnapshot {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val rotationDeg = when (display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        display?.getRealMetrics(dm)
        val densityDpi = if (dm.densityDpi > 0) dm.densityDpi else DisplayMetrics.DENSITY_DEFAULT

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && display != null) {
            val bounds = runCatching {
                val displayCtx = createDisplayContext(display)
                displayCtx.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
            }.getOrNull()
            if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                return DisplaySnapshot(
                    width = bounds.width(),
                    height = bounds.height(),
                    densityDpi = densityDpi,
                    rotationDeg = rotationDeg,
                )
            }
        }

        val width = if (dm.widthPixels > 0) dm.widthPixels else lastSystemSnapshot.width
        val height = if (dm.heightPixels > 0) dm.heightPixels else lastSystemSnapshot.height
        return DisplaySnapshot(
            width = width,
            height = height,
            densityDpi = densityDpi,
            rotationDeg = rotationDeg,
        )
    }

    private fun stopSessionAndSelf() {
        cleanup()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup() {
        isRunning = false
        ClipboardSyncManager.detachSender()
        runCatching { clipboardManager.removePrimaryClipChangedListener(primaryClipChangedListener) }
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        mdnsAdvertiser?.stop()
        mdnsAdvertiser = null
        tcpAcceptJob?.cancel()
        tcpAcceptJob = null
        usbSessionJob?.cancel()
        usbSessionJob = null
        activeSessionJob?.cancel()
        activeSessionJob = null
        activeTransport.getAndSet(null)?.let { t ->
            serviceScope.launch(Dispatchers.IO) { runCatching { t.close() } }
        }
        activeSendQueue.getAndSet(null)?.close()
        audioCapturer?.stop()
        audioCapturer = null
        screenEncoder?.release()
        screenEncoder = null
        tcpServer?.close()
        tcpServer = null
        mediaProjection?.unregisterCallback(projectionCallback)
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
    }

    companion object {
        private const val TAG = "RemoteControlService"
        private const val NOTIFICATION_CHANNEL_ID = "remote_control_session"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.androidlinuxremote.agent.action.START"
        const val ACTION_STOP = "com.androidlinuxremote.agent.action.STOP"
        const val ACTION_ATTACH_USB = "com.androidlinuxremote.agent.action.ATTACH_USB"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_USE_TLS = "extra_use_tls"
        const val EXTRA_CODEC = "extra_codec"

        @Volatile
        var preferredDefaultCodec: VideoCodec = VideoCodec.H264

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var tlsActive: Boolean = false
            private set

        @Volatile
        var currentPairingPin: String? = null
            private set

        @Volatile
        var currentCertFingerprint: String? = null
            private set

        @Volatile
        var lastError: String? = null
            private set
    }
}
