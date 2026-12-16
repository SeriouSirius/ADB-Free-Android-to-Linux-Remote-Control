package com.androidlinuxremote.agent.input

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * AccessibilityService for ADB-free gesture, key, global action, and text injection.
 * Full touch/drag/text dispatch is implemented in Phase 2.
 */
class RemoteAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "RemoteAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not needed for gesture injection; events are driven by incoming wire commands.
    }

    override fun onInterrupt() {
        Log.w(TAG, "RemoteAccessibilityService interrupted")
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RemoteAccessibilitySvc"

        @Volatile
        var instance: RemoteAccessibilityService? = null
            private set
    }
}
