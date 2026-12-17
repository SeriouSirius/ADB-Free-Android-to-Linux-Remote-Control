package com.androidlinuxremote.agent.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.androidlinuxremote.agent.input.RemoteAccessibilityService
import com.androidlinuxremote.agent.proto.ClipboardAck
import com.androidlinuxremote.agent.proto.ClipboardSync
import com.androidlinuxremote.agent.proto.Envelope
import com.google.protobuf.ByteString
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates bidirectional clipboard sync between Android's [ClipboardManager]
 * and the active remote session while preventing echo loops via SHA-256 hashing.
 */
object ClipboardSyncManager {
    private const val TAG = "ClipboardSyncManager"

    private val filter = ClipboardLoopFilter()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val outboundSender = AtomicReference<((Envelope) -> Unit)?>(null)

    fun attachSender(sender: (Envelope) -> Unit) {
        outboundSender.set(sender)
    }

    fun detachSender() {
        outboundSender.set(null)
    }

    fun isConnected(): Boolean = outboundSender.get() != null

    /**
     * Applies an incoming Linux -> Android [ClipboardSync] payload onto the system clipboard
     * and returns the matching [ClipboardAck] envelope.
     */
    fun applyRemoteClipboard(context: Context, sync: ClipboardSync): Envelope {
        val ack = Envelope.newBuilder()
            .setClipboardAck(
                ClipboardAck.newBuilder()
                    .setSequenceId(sync.sequenceId)
                    .build()
            )
            .build()

        val mime = sync.mimeType
        if (mime.isNotEmpty() && !mime.startsWith("text/")) {
            Log.d(TAG, "Ignoring non-text remote clipboard mime=$mime")
            return ack
        }

        val rawBytes = sync.data.toByteArray()
        val text = String(rawBytes, StandardCharsets.UTF_8)

        // Store SHA-256 BEFORE calling setPrimaryClip() to guarantee echo suppression.
        filter.recordRemoteApplied(rawBytes)

        val appCtx = context.applicationContext
        mainHandler.post {
            runCatching {
                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("remote", text))
                Log.d(TAG, "Applied remote clipboard seq=${sync.sequenceId} len=${rawBytes.size}")
                if (sync.autoPaste) {
                    RemoteAccessibilityService.instance?.pasteIntoFocusedNode()
                }
            }.onFailure {
                Log.w(TAG, "Failed to write system clipboard", it)
            }
        }

        return ack
    }

    /**
     * Reads the current Android primary clipboard text (must be invoked while the app/bridge
     * has window focus on Android 10+) and transmits it to Linux if not an echo.
     *
     * Returns `true` if a new `ClipboardSync` frame was enqueued.
     */
    fun readAndPushLocalClipboard(context: Context, explicitTrigger: Boolean): Boolean {
        val sender = outboundSender.get()
        if (sender == null) {
            Log.d(TAG, "No active Linux client connected; skipping clipboard push")
            return false
        }

        val cm = context.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return false
        if (clip.itemCount <= 0) return false
        val text = clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
        return pushLocalText(text, explicitTrigger = explicitTrigger)
    }

    /**
     * Pushes locally obtained plain text (from `ClipboardManager` or an `AccessibilityNodeInfo`
     * `Ctrl+C`/`Ctrl+X` selection) to the connected Linux client with SHA-256 loop prevention.
     */
    fun pushLocalText(text: String, explicitTrigger: Boolean): Boolean {
        val sender = outboundSender.get()
        if (sender == null) {
            Log.d(TAG, "No active Linux client connected; skipping clipboard push")
            return false
        }
        if (text.isEmpty()) return false

        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val seq = filter.shouldSendLocal(bytes, allowResendSameLocal = explicitTrigger) ?: run {
            Log.d(TAG, "Suppressed local clipboard echo/duplicate")
            return false
        }

        val env = Envelope.newBuilder()
            .setClipboardSync(
                ClipboardSync.newBuilder()
                    .setSequenceId(seq)
                    .setMimeType("text/plain")
                    .setData(ByteString.copyFrom(bytes))
                    .setAutoPaste(false)
                    .build()
            )
            .build()

        sender(env)
        Log.i(TAG, "Pushed Android clipboard to Linux (seq=$seq, len=${bytes.size})")
        return true
    }
}
