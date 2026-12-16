package com.androidlinuxremote.agent.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import androidx.core.app.NotificationCompat
import com.androidlinuxremote.agent.MainActivity
import com.androidlinuxremote.agent.R
import com.androidlinuxremote.agent.capture.EncoderConfig
import com.androidlinuxremote.agent.capture.ScreenEncoder
import com.androidlinuxremote.agent.proto.DisplayMetrics as ProtoDisplayMetrics
import com.androidlinuxremote.agent.proto.Envelope
import com.androidlinuxremote.agent.proto.Handshake
import com.androidlinuxremote.agent.protocol.Frame
import com.androidlinuxremote.agent.protocol.ProtocolConstants
import com.androidlinuxremote.agent.transport.PrioritySendQueue
import com.androidlinuxremote.agent.transport.TcpSocketTransport
import com.androidlinuxremote.agent.transport.TcpTransportServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * ForegroundService managing the [MediaProjection] lifecycle, display rotation detection,
 * H.264 [ScreenEncoder], and active remote client sessions.
 */
class RemoteControlService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var mediaProjection: MediaProjection? = null
    private var screenEncoder: ScreenEncoder? = null
    private var tcpServer: TcpTransportServer? = null
    private var acceptJob: Job? = null

    private val activeSendQueue = AtomicReference<PrioritySendQueue?>(null)

    @Volatile
    private var currentWidth: Int = 1080

    @Volatile
    private var currentHeight: Int = 1920

    @Volatile
    private var currentDensityDpi: Int = DisplayMetrics.DENSITY_DEFAULT

    @Volatile
    private var currentRotationDeg: Int = 0

    private val displayManager by lazy {
        getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system/user")
            stopSessionAndSelf()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            handleDisplayMetricsChanged()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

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

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    Log.e(TAG, "Missing MediaProjection permission result")
                    stopSelf()
                    return START_NOT_STICKY
                }

                // Foreground service MUST be active with mediaProjection type BEFORE calling getMediaProjection().
                promoteToForeground(port)
                startRemoteServer(resultCode, resultData, port)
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

    private fun promoteToForeground(port: Int) {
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

        val notification: Notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText("Listening on TCP port $port (ADB-free)")
            .setOngoing(true)
            .setContentIntent(openAppPending)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.notification_action_stop),
                stopPending,
            )
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startRemoteServer(resultCode: Int, resultData: Intent, port: Int) {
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
        refreshDisplayMetrics()
        displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))

        val encoder = ScreenEncoder(
            mediaProjection = projection,
            scope = serviceScope,
            onEncodedFrame = { frame ->
                activeSendQueue.get()?.enqueueVideo(frame)
            },
        )
        screenEncoder = encoder

        acceptJob = serviceScope.launch(Dispatchers.IO) {
            val server = TcpTransportServer(port)
            tcpServer = server
            isRunning = true
            Log.i(TAG, "TCP remote control server listening on port $port")

            try {
                while (isActive) {
                    val transport = server.accept()
                    Log.i(TAG, "Accepted Linux client TCP connection")
                    try {
                        handleClientSession(transport, encoder)
                    } catch (e: Exception) {
                        Log.w(TAG, "Client session ended: ${e.message}")
                    } finally {
                        encoder.stop()
                        transport.close()
                    }
                }
            } catch (e: Exception) {
                if (isActive) {
                    Log.e(TAG, "TCP server accept loop terminated", e)
                }
            }
        }
    }

    private suspend fun handleClientSession(
        transport: TcpSocketTransport,
        encoder: ScreenEncoder,
    ) = coroutineScope {
        val sendQueue = PrioritySendQueue(
            controlCapacity = 64,
            videoCapacity = 4,
            keyframeDropThreshold = 3,
            onRequestKeyframe = { encoder.requestKeyframe() },
        )
        activeSendQueue.set(sendQueue)

        // Start writer loop first so Handshake and config packets transmit immediately.
        val writerJob = launch(Dispatchers.IO) {
            sendQueue.driveWriter(transport)
        }

        try {
            refreshDisplayMetrics()
            val config = EncoderConfig(
                width = currentWidth,
                height = currentHeight,
                densityDpi = currentDensityDpi,
                bitrateBps = transport.capabilities.maxRecommendedBitrateBps.coerceAtMost(6_000_000),
                fps = transport.capabilities.maxRecommendedFps,
            )

            // Send server Handshake describing the display & codec.
            val handshake = Envelope.newBuilder()
                .setHandshake(
                    Handshake.newBuilder()
                        .setProtocolVersion(ProtocolConstants.PROTOCOL_VERSION)
                        .setDeviceName("${Build.MANUFACTURER} ${Build.MODEL}".trim())
                        .setVideoWidth(config.alignedWidth)
                        .setVideoHeight(config.alignedHeight)
                        .setRotationDeg(currentRotationDeg)
                        .setCodec("h264")
                        .build()
                )
                .build()
            sendQueue.enqueueControl(Frame.fromEnvelope(handshake))

            // Start H.264 capture/encoder pipeline.
            encoder.start(config)

            // Read incoming frames from Linux client until disconnect.
            while (isActive) {
                val frame = transport.readFrame()
                handleIncomingFrame(frame, sendQueue, encoder)
            }
        } finally {
            activeSendQueue.compareAndSet(sendQueue, null)
            sendQueue.close()
            writerJob.cancel()
        }
    }

    private suspend fun handleIncomingFrame(
        frame: Frame,
        sendQueue: PrioritySendQueue,
        encoder: ScreenEncoder,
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
                        Log.i(TAG, "Client handshake: ${hs.deviceName} (v${hs.protocolVersion})")
                    }
                    Envelope.PayloadCase.STREAM_CONTROL -> {
                        val sc = envelope.streamControl
                        if (sc.targetBitrateBps > 0) {
                            encoder.updateBitrate(sc.targetBitrateBps)
                        }
                        if (sc.requestKeyframe) {
                            encoder.requestKeyframe()
                        }
                    }
                    Envelope.PayloadCase.TOUCH,
                    Envelope.PayloadCase.KEY,
                    Envelope.PayloadCase.TEXT,
                    Envelope.PayloadCase.GLOBAL_ACTION -> {
                        Log.d(TAG, "Received input ${envelope.payloadCase} (Phase 2 injector pending)")
                    }
                    Envelope.PayloadCase.CLIPBOARD_SYNC,
                    Envelope.PayloadCase.CLIPBOARD_ACK -> {
                        Log.d(TAG, "Received clipboard ${envelope.payloadCase} (Phase 2 handler pending)")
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

    private fun handleDisplayMetricsChanged() {
        val oldW = currentWidth
        val oldH = currentHeight
        val oldRot = currentRotationDeg
        refreshDisplayMetrics()

        if (currentWidth == oldW && currentHeight == oldH && currentRotationDeg == oldRot) {
            return
        }

        Log.i(TAG, "Display changed: ${currentWidth}x${currentHeight} rot=$currentRotationDeg")
        val encoder = screenEncoder ?: return
        val prevCfg = encoder.currentConfig ?: return
        val updatedCfg = prevCfg.copy(
            width = currentWidth,
            height = currentHeight,
            densityDpi = currentDensityDpi,
        )

        serviceScope.launch(Dispatchers.IO) {
            val metricsEnv = Envelope.newBuilder()
                .setDisplayMetrics(
                    ProtoDisplayMetrics.newBuilder()
                        .setWidth(updatedCfg.alignedWidth)
                        .setHeight(updatedCfg.alignedHeight)
                        .setRotationDeg(currentRotationDeg)
                        .build()
                )
                .build()
            activeSendQueue.get()?.enqueueControl(Frame.fromEnvelope(metricsEnv))
            encoder.reconfigure(updatedCfg)
        }
    }

    private fun refreshDisplayMetrics() {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        display?.getRealMetrics(dm)
        if (dm.widthPixels > 0 && dm.heightPixels > 0) {
            currentWidth = dm.widthPixels
            currentHeight = dm.heightPixels
            currentDensityDpi = dm.densityDpi
        }
        currentRotationDeg = when (display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun stopSessionAndSelf() {
        cleanup()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup() {
        isRunning = false
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        acceptJob?.cancel()
        acceptJob = null
        activeSendQueue.getAndSet(null)?.close()
        screenEncoder?.stop()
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
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_PORT = "extra_port"

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
