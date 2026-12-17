package com.androidlinuxremote.agent.clipboard

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * Transparent, excluded-from-recents Activity launched by the Quick Settings tile or
 * persistent notification action ("Push Clipboard").
 *
 * Android 10+ restricts background clipboard reads; acquiring window focus for a single frame
 * allows reading `ClipboardManager.primaryClip` via standard public APIs and finishing immediately.
 */
class ClipboardBridgeActivity : Activity() {

    private var handled = false
    private val safetyHandler = Handler(Looper.getMainLooper())
    private val finishFallback = Runnable {
        if (!isFinishing) {
            finishQuietly()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Guarantee the translucent bridge never lingers even if focus is interrupted.
        safetyHandler.postDelayed(finishFallback, 1500L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        safetyHandler.removeCallbacks(finishFallback)

        val silent = intent?.getBooleanExtra(EXTRA_SILENT, false) == true
        val pushed = ClipboardSyncManager.readAndPushLocalClipboard(
            context = this,
            explicitTrigger = !silent,
        )
        if (!silent) {
            if (pushed) {
                Toast.makeText(applicationContext, "Clipboard sent to Linux", Toast.LENGTH_SHORT).show()
            } else if (!ClipboardSyncManager.isConnected()) {
                Toast.makeText(applicationContext, "Not connected to Linux client", Toast.LENGTH_SHORT).show()
            }
        }
        finishQuietly()
    }

    override fun onDestroy() {
        safetyHandler.removeCallbacks(finishFallback)
        super.onDestroy()
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_SILENT = "extra_silent"
    }
}
