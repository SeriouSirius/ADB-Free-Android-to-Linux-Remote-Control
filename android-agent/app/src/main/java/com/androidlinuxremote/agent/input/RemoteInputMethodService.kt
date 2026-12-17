package com.androidlinuxremote.agent.input

import android.content.ClipboardManager
import android.content.Context
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent as AndroidKeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.androidlinuxremote.agent.clipboard.ClipboardSyncManager
import com.androidlinuxremote.agent.proto.KeyEvent

/**
 * Lightweight optional Input Method Editor ("Android Remote Keyboard").
 *
 * When selected as Android's active keyboard:
 * 1. Android 10+ permits the active IME to read `ClipboardManager.primaryClip` in real time,
 *    enabling fully automatic Android -> Linux clipboard synchronization across all apps.
 * 2. Inbound keyboard typing and navigation keys are delivered natively via `InputConnection`
 *    (falling back to `RemoteAccessibilityService` immediately whenever the user switches away).
 */
class RemoteInputMethodService : InputMethodService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var clipboardManager: ClipboardManager

    @Volatile
    private var inputBound: Boolean = false

    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (isSelectedAsActiveIme(this)) {
            ClipboardSyncManager.readAndPushLocalClipboard(this, explicitTrigger = false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        runCatching { clipboardManager.addPrimaryClipChangedListener(clipboardListener) }
        Log.i(TAG, "RemoteInputMethodService created")
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        inputBound = true
    }

    override fun onFinishInput() {
        inputBound = false
        super.onFinishInput()
    }

    override fun onUnbindInput() {
        inputBound = false
        super.onUnbindInput()
    }

    override fun onDestroy() {
        inputBound = false
        runCatching { clipboardManager.removePrimaryClipChangedListener(clipboardListener) }
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 10, 24, 10)
            setBackgroundColor(0xFF1E1E24.toInt())
        }

        val label = TextView(this).apply {
            text = "Android Remote Keyboard (Clipboard Auto-Sync Active)"
            setTextColor(0xFFEAEAF0.toInt())
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val switchButton = Button(this).apply {
            text = "Switch Keyboard"
            textSize = 12f
            setOnClickListener {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showInputMethodPicker()
            }
        }

        bar.addView(label)
        bar.addView(switchButton)
        return bar
    }

    private fun canHandleInputNow(): Boolean =
        isSelectedAsActiveIme(this) && inputBound && currentInputConnection != null

    /**
     * Commits UTF-8 text natively via `InputConnection`.
     * Returns `false` whenever this IME is not the user's selected keyboard or no editor is bound
     * so `RemoteAccessibilityService` handles typing seamlessly.
     */
    fun injectText(text: String): Boolean {
        if (text.isEmpty()) return true
        if (!canHandleInputNow()) return false
        mainHandler.post {
            if (canHandleInputNow()) {
                currentInputConnection?.commitText(text, 1)
            }
        }
        return true
    }

    /**
     * Injects navigation/editing/Ctrl key events natively via `InputConnection`.
     * Returns `false` for global navigation keys (`BACK`, `ESCAPE`, `HOME`) or whenever this IME
     * is not the active keyboard so `RemoteAccessibilityService` handles them cleanly.
     */
    fun injectKey(event: KeyEvent): Boolean {
        val keyCode = event.androidKeycode
        if (keyCode == AndroidKeyEvent.KEYCODE_BACK ||
            keyCode == AndroidKeyEvent.KEYCODE_ESCAPE ||
            keyCode == AndroidKeyEvent.KEYCODE_HOME
        ) {
            return false
        }

        if (!canHandleInputNow()) return false

        val isDown = event.action == KeyEvent.Action.DOWN
        val ctrlHeld = (event.metaState and AndroidKeyEvent.META_CTRL_ON) != 0

        if (ctrlHeld) {
            if (!isDown) return true
            mainHandler.post {
                val ic = currentInputConnection ?: return@post
                when (keyCode) {
                    AndroidKeyEvent.KEYCODE_A -> ic.performContextMenuAction(android.R.id.selectAll)
                    AndroidKeyEvent.KEYCODE_C -> {
                        ic.performContextMenuAction(android.R.id.copy)
                        scheduleAutoClipboardPush()
                    }
                    AndroidKeyEvent.KEYCODE_X -> {
                        ic.performContextMenuAction(android.R.id.cut)
                        scheduleAutoClipboardPush()
                    }
                    AndroidKeyEvent.KEYCODE_V -> ic.performContextMenuAction(android.R.id.paste)
                }
            }
            return true
        }

        mainHandler.post {
            val ic = currentInputConnection ?: return@post
            val now = SystemClock.uptimeMillis()
            val androidAction = if (isDown) AndroidKeyEvent.ACTION_DOWN else AndroidKeyEvent.ACTION_UP
            ic.sendKeyEvent(
                AndroidKeyEvent(now, now, androidAction, keyCode, 0, event.metaState)
            )
        }
        return true
    }

    private fun scheduleAutoClipboardPush() {
        mainHandler.postDelayed(
            { ClipboardSyncManager.readAndPushLocalClipboard(this, explicitTrigger = false) },
            120L,
        )
    }

    companion object {
        private const val TAG = "RemoteImeService"

        @Volatile
        var instance: RemoteInputMethodService? = null
            private set

        /** Checks Android's actual selected keyboard (`DEFAULT_INPUT_METHOD`). */
        fun isSelectedAsActiveIme(context: Context): Boolean {
            val defaultIme = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.DEFAULT_INPUT_METHOD,
                )
            }.getOrNull().orEmpty()
            return defaultIme.contains(RemoteInputMethodService::class.java.simpleName)
        }
    }
}
