package com.androidlinuxremote.agent.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.KeyEvent as AndroidKeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.androidlinuxremote.agent.audio.AudioCapturer
import com.androidlinuxremote.agent.clipboard.ClipboardSyncManager
import com.androidlinuxremote.agent.proto.GlobalAction
import com.androidlinuxremote.agent.proto.KeyEvent
import com.androidlinuxremote.agent.proto.TextInput
import com.androidlinuxremote.agent.proto.TouchEvent

/**
 * Standard public AccessibilityService (`canPerformGestures="true"`) injecting
 * normalized touch gestures (taps, long-presses, continuous drags), global navigation actions,
 * UTF-8 text input, and keyboard shortcuts without ADB or root.
 */
class RemoteAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var displayWidth: Int = 0

    @Volatile
    private var displayHeight: Int = 0

    // Stroke state (accessed strictly on mainHandler / main Looper).
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var gestureInFlight: Boolean = false
    private var pendingMove: PointF? = null
    private var pendingUp: PointF? = null

    // Paired two-finger pinch-to-zoom state (pointer_id 1 & 2, main Looper only).
    private val pinchAssembler = PinchGestureAssembler(PINCH_POINTER_A, PINCH_POINTER_B)

    // Tracks our last committed text in the active input field to strip browser inline autocomplete
    // suffixes (e.g., "g" -> browser shows "google.com" -> typing "o" yields "go", not "gooogle.com").
    private var lastEditNodeKey: String? = null
    private var lastCommittedText: String? = null
    private var lastCommittedCursor: Int = -1
    private var lastSelectedAllNodeKey: String? = null

    // Cached non-empty selection from TYPE_VIEW_TEXT_SELECTION_CHANGED for views/browsers that
    // don't expose selection bounds directly on AccessibilityNodeInfo.
    @Volatile
    private var lastSelectionEventText: String = ""

    @Volatile
    private var lastSelectionEventTimeMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        if (displayWidth <= 0 || displayHeight <= 0) {
            val dm: DisplayMetrics = resources.displayMetrics
            displayWidth = dm.widthPixels
            displayHeight = dm.heightPixels
        }
        Log.i(TAG, "RemoteAccessibilityService connected (${displayWidth}x${displayHeight})")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED) {
            val from = event.fromIndex
            val to = event.toIndex
            val joined = event.text.joinToString(separator = "") { it?.toString().orEmpty() }
            val selected = InputMath.extractSelectedText(joined, from, to)
            if (selected.isNotEmpty()) {
                lastSelectionEventText = selected
                lastSelectionEventTimeMs = System.currentTimeMillis()
            } else if (from >= 0 && from == to) {
                // Selection explicitly collapsed to a single caret.
                lastSelectionEventText = ""
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "RemoteAccessibilityService interrupted")
    }

    /**
     * When PC-Only Audio mode (local speaker muted) is active, intercepts the Android device's
     * physical Volume Up / Volume Down / Mute hardware buttons so they adjust the Linux PC audio
     * loudness smoothly without unmuting the Android tablet's built-in speakers.
     */
    override fun onKeyEvent(event: AndroidKeyEvent?): Boolean {
        if (event == null || !AudioCapturer.isPcOnlyAudioActive()) {
            return super.onKeyEvent(event)
        }
        return when (event.keyCode) {
            AndroidKeyEvent.KEYCODE_VOLUME_UP -> {
                if (event.action == AndroidKeyEvent.ACTION_DOWN) {
                    AudioCapturer.adjustActiveRemoteVolume(+1)
                }
                true
            }
            AndroidKeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.action == AndroidKeyEvent.ACTION_DOWN) {
                    AudioCapturer.adjustActiveRemoteVolume(-1)
                }
                true
            }
            AndroidKeyEvent.KEYCODE_VOLUME_MUTE -> {
                if (event.action == AndroidKeyEvent.ACTION_DOWN) {
                    AudioCapturer.toggleActiveRemoteMute()
                }
                true
            }
            else -> super.onKeyEvent(event)
        }
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        resetStrokeState()
        super.onDestroy()
    }

    fun updateDisplaySize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            displayWidth = width
            displayHeight = height
        }
    }

    fun injectTouch(event: TouchEvent) {
        val w = displayWidth.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val h = displayHeight.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val (px, py) = InputMath.toPixelCoords(event.x, event.y, w, h)

        mainHandler.post {
            clearTrackedTypingState()
            if (event.pointerId == PINCH_POINTER_A || event.pointerId == PINCH_POINTER_B) {
                handlePinchTouch(event.pointerId, event.action, px, py)
                return@post
            }
            when (event.action) {
                TouchEvent.Action.DOWN -> handleTouchDown(px, py)
                TouchEvent.Action.MOVE -> handleTouchMove(px, py)
                TouchEvent.Action.UP -> handleTouchUp(px, py)
                TouchEvent.Action.CANCEL,
                TouchEvent.Action.UNRECOGNIZED,
                null -> handleTouchUp(lastX, lastY)
            }
        }
    }

    fun injectGlobalAction(action: GlobalAction) {
        mainHandler.post {
            clearTrackedTypingState()
            val androidAction = when (action.type) {
                GlobalAction.Type.BACK -> GLOBAL_ACTION_BACK
                GlobalAction.Type.HOME -> GLOBAL_ACTION_HOME
                GlobalAction.Type.RECENTS -> GLOBAL_ACTION_RECENTS
                GlobalAction.Type.NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
                GlobalAction.Type.POWER_DIALOG -> GLOBAL_ACTION_POWER_DIALOG
                GlobalAction.Type.LOCK_SCREEN -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        GLOBAL_ACTION_LOCK_SCREEN
                    } else {
                        Log.w(TAG, "LOCK_SCREEN requires Android 9+ (API 28)")
                        return@post
                    }
                }
                GlobalAction.Type.UNRECOGNIZED, null -> return@post
            }
            val ok = performGlobalAction(androidAction)
            Log.d(TAG, "performGlobalAction(${action.type}) -> $ok")
        }
    }

    fun injectText(input: TextInput) {
        if (input.text.isEmpty()) return
        mainHandler.post {
            val node = findFocusedEditableNode() ?: run {
                Log.d(TAG, "No focused input node for TextInput")
                return@post
            }
            try {
                val (current, selStart, selEnd) = resolveNodeTextAndSelection(node)
                val (updated, newCursor) = InputMath.insertText(
                    currentText = current,
                    selStart = selStart,
                    selEnd = selEnd,
                    insertion = input.text,
                )
                applyNodeText(node, updated, newCursor)
            } finally {
                @Suppress("DEPRECATION")
                node.recycle()
            }
        }
    }

    fun injectKey(event: KeyEvent) {
        if (event.action != KeyEvent.Action.DOWN) return
        mainHandler.post {
            val keyCode = event.androidKeycode
            val ctrlHeld = (event.metaState and AndroidKeyEvent.META_CTRL_ON) != 0

            // Navigation & media volume keys that work globally without an editable node.
            when (keyCode) {
                AndroidKeyEvent.KEYCODE_BACK,
                AndroidKeyEvent.KEYCODE_ESCAPE -> {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    return@post
                }
                AndroidKeyEvent.KEYCODE_HOME -> {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    return@post
                }
                AndroidKeyEvent.KEYCODE_VOLUME_UP -> {
                    if (AudioCapturer.isPcOnlyAudioActive()) {
                        AudioCapturer.adjustActiveRemoteVolume(+1)
                    } else {
                        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        am.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            AudioManager.ADJUST_RAISE,
                            AudioManager.FLAG_SHOW_UI,
                        )
                    }
                    return@post
                }
                AndroidKeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (AudioCapturer.isPcOnlyAudioActive()) {
                        AudioCapturer.adjustActiveRemoteVolume(-1)
                    } else {
                        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        am.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            AudioManager.ADJUST_LOWER,
                            AudioManager.FLAG_SHOW_UI,
                        )
                    }
                    return@post
                }
            }

            val node = findFocusedEditableNode()
                ?: if (ctrlHeld && keyCode == AndroidKeyEvent.KEYCODE_C) {
                    findNodeWithTextSelection()
                } else {
                    null
                }
            if (node == null) {
                // Even if a custom view (e.g., WebView) doesn't expose FOCUS_INPUT or node selection,
                // honor fresh TYPE_VIEW_TEXT_SELECTION_CHANGED text on Ctrl+C.
                if (ctrlHeld && keyCode == AndroidKeyEvent.KEYCODE_C) {
                    val recent = readRecentSelectionEventText()
                    if (recent.isNotEmpty()) {
                        pushCopiedTextToLinux(recent)
                    }
                }
                return@post
            }
            try {
                node.refresh()
                if (ctrlHeld) {
                    handleCtrlShortcut(node, keyCode)
                    return@post
                }

                when (keyCode) {
                    AndroidKeyEvent.KEYCODE_DEL -> {
                        val (current, selStart, selEnd) = resolveNodeTextAndSelection(node)
                        val (updated, cursor) = InputMath.deleteBackward(current, selStart, selEnd)
                        applyNodeText(node, updated, cursor)
                    }
                    AndroidKeyEvent.KEYCODE_FORWARD_DEL -> {
                        val (current, selStart, selEnd) = resolveNodeTextAndSelection(node)
                        val (updated, cursor) = InputMath.deleteForward(current, selStart, selEnd)
                        applyNodeText(node, updated, cursor)
                    }
                    AndroidKeyEvent.KEYCODE_ENTER,
                    AndroidKeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        clearTrackedTypingState()
                        performEnterOnNode(node)
                    }
                    AndroidKeyEvent.KEYCODE_DPAD_LEFT -> {
                        clearTrackedTypingState()
                        val current = readEffectiveNodeText(node)
                        val pos = node.textSelectionStart.takeIf { it >= 0 } ?: current.length
                        setNodeSelection(node, (pos - 1).coerceAtLeast(0))
                    }
                    AndroidKeyEvent.KEYCODE_DPAD_RIGHT -> {
                        clearTrackedTypingState()
                        val current = readEffectiveNodeText(node)
                        val pos = node.textSelectionEnd.takeIf { it >= 0 } ?: current.length
                        setNodeSelection(node, (pos + 1).coerceAtMost(current.length))
                    }
                    AndroidKeyEvent.KEYCODE_MOVE_HOME -> {
                        clearTrackedTypingState()
                        setNodeSelection(node, 0)
                    }
                    AndroidKeyEvent.KEYCODE_MOVE_END -> {
                        clearTrackedTypingState()
                        val len = readEffectiveNodeText(node).length
                        setNodeSelection(node, len)
                    }
                    AndroidKeyEvent.KEYCODE_TAB -> {
                        val (current, selStart, selEnd) = resolveNodeTextAndSelection(node)
                        val (updated, cursor) = InputMath.insertText(current, selStart, selEnd, "\t")
                        applyNodeText(node, updated, cursor)
                    }
                }
            } finally {
                @Suppress("DEPRECATION")
                node.recycle()
            }
        }
    }

    fun pasteIntoFocusedNode() {
        mainHandler.post {
            clearTrackedTypingState()
            val node = findFocusedEditableNode() ?: return@post
            try {
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } finally {
                @Suppress("DEPRECATION")
                node.recycle()
            }
        }
    }

    // --- Touch Gesture State Machine (API 26+ continuous StrokeDescription) ---

    private fun handleTouchDown(px: Float, py: Float) {
        resetStrokeState()
        val path = Path().apply { moveTo(px, py) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, DOWN_STROKE_MS, true)
        activeStroke = stroke
        lastX = px
        lastY = py
        gestureInFlight = true
        dispatchStroke(stroke, isFinal = false)
    }

    private fun handleTouchMove(px: Float, py: Float) {
        if (activeStroke == null) return
        pendingMove = PointF(px, py)
        if (!gestureInFlight) {
            flushNextStrokeSegment()
        }
    }

    private fun handleTouchUp(px: Float, py: Float) {
        if (activeStroke == null) return
        pendingUp = PointF(px, py)
        if (!gestureInFlight) {
            flushNextStrokeSegment()
        }
    }

    private fun flushNextStrokeSegment() {
        val current = activeStroke ?: return

        val upTarget = pendingUp
        if (upTarget != null) {
            pendingUp = null
            pendingMove = null
            val dx = upTarget.x - lastX
            val dy = upTarget.y - lastY
            val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble())
            val path = Path().apply {
                moveTo(lastX, lastY)
                if (upTarget.x != lastX || upTarget.y != lastY) {
                    lineTo(upTarget.x, upTarget.y)
                }
            }
            // Rapid scroll swipes jump directly from DOWN to UP over >30px: finish in a single
            // crisp 65ms stroke (natural thumb-scroll feel, no stationary hold that triggers long-press,
            // and no 10ms rocket fling).
            val durationMs = if (dist > CONTROLLED_SCROLL_THRESHOLD_PX) {
                CONTROLLED_SCROLL_MOVE_MS
            } else {
                UP_STROKE_MS
            }
            val finalStroke = current.continueStroke(path, 0L, durationMs, false)
            activeStroke = null
            gestureInFlight = false
            lastX = upTarget.x
            lastY = upTarget.y
            dispatchStroke(finalStroke, isFinal = true)
            return
        }

        val moveTarget = pendingMove ?: return
        pendingMove = null
        val path = Path().apply {
            moveTo(lastX, lastY)
            if (moveTarget.x != lastX || moveTarget.y != lastY) {
                lineTo(moveTarget.x, moveTarget.y)
            }
        }
        val nextStroke = current.continueStroke(path, 0L, MOVE_STROKE_MS, true)
        activeStroke = nextStroke
        lastX = moveTarget.x
        lastY = moveTarget.y
        gestureInFlight = true
        dispatchStroke(nextStroke, isFinal = false)
    }

    private fun dispatchStroke(
        stroke: GestureDescription.StrokeDescription,
        isFinal: Boolean,
    ) {
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (!isFinal) {
                        gestureInFlight = false
                        flushNextStrokeSegment()
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (!isFinal) {
                        resetStrokeState()
                    }
                }
            },
            mainHandler,
        )
        if (!accepted) {
            resetStrokeState()
        }
    }

    private fun handlePinchTouch(
        pointerId: Int,
        action: TouchEvent.Action?,
        px: Float,
        py: Float,
    ) {
        when (action) {
            TouchEvent.Action.DOWN -> {
                resetSingleFingerStrokeState()
                pinchAssembler.onDown(pointerId, px, py)
            }
            TouchEvent.Action.MOVE -> {
                pinchAssembler.onMove(pointerId, px, py)
            }
            TouchEvent.Action.UP -> {
                val pinch = pinchAssembler.onUp(pointerId, px, py)
                if (pinch != null) {
                    dispatchTwoFingerPinch(pinch)
                }
            }
            TouchEvent.Action.CANCEL,
            TouchEvent.Action.UNRECOGNIZED,
            null -> {
                pinchAssembler.clear()
            }
        }
    }

    private fun dispatchTwoFingerPinch(pinch: PinchGesture) {
        val pathA = Path().apply {
            moveTo(pinch.startAx, pinch.startAy)
            lineTo(pinch.endAx, pinch.endAy)
        }
        val pathB = Path().apply {
            moveTo(pinch.startBx, pinch.startBy)
            lineTo(pinch.endBx, pinch.endBy)
        }
        val strokeA = GestureDescription.StrokeDescription(pathA, 0L, PINCH_DURATION_MS, false)
        val strokeB = GestureDescription.StrokeDescription(pathB, 0L, PINCH_DURATION_MS, false)
        val gesture = GestureDescription.Builder()
            .addStroke(strokeA)
            .addStroke(strokeB)
            .build()
        val ok = dispatchGesture(gesture, null, mainHandler)
        Log.i(TAG, "dispatchTwoFingerPinch -> $ok")
    }

    private fun resetSingleFingerStrokeState() {
        activeStroke = null
        gestureInFlight = false
        pendingMove = null
        pendingUp = null
    }

    private fun resetStrokeState() {
        resetSingleFingerStrokeState()
        pinchAssembler.clear()
    }

    // --- AccessibilityNodeInfo Text Helpers ---

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        return findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    }

    private fun findNodeWithTextSelection(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var found: AccessibilityNodeInfo? = null
        while (queue.isNotEmpty() && visited < 200) {
            val current = queue.removeFirst()
            visited++
            val start = current.textSelectionStart
            val end = current.textSelectionEnd
            if (start >= 0 && end >= 0 && start != end && !current.text.isNullOrEmpty()) {
                found = current
                break
            }
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { queue.add(it) }
            }
            if (current !== root) {
                @Suppress("DEPRECATION")
                current.recycle()
            }
        }
        while (queue.isNotEmpty()) {
            val leftover = queue.removeFirst()
            if (leftover !== root && leftover !== found) {
                @Suppress("DEPRECATION")
                leftover.recycle()
            }
        }
        if (found !== root) {
            @Suppress("DEPRECATION")
            root.recycle()
        }
        return found
    }

    private fun readRecentSelectionEventText(): String {
        val ageMs = System.currentTimeMillis() - lastSelectionEventTimeMs
        return if (ageMs in 0..30_000L) lastSelectionEventText else ""
    }

    private fun readEffectiveNodeText(node: AccessibilityNodeInfo): String {
        if (node.isShowingHintText) {
            return ""
        }
        return node.text?.toString().orEmpty()
    }

    private fun nodeIdentityKey(node: AccessibilityNodeInfo): String =
        "${node.windowId}:${node.viewIdResourceName ?: node.className}"

    private fun clearTrackedTypingState() {
        lastEditNodeKey = null
        lastCommittedText = null
        lastCommittedCursor = -1
        lastSelectedAllNodeKey = null
    }

    private fun resolveNodeTextAndSelection(node: AccessibilityNodeInfo): Triple<String, Int, Int> {
        val rawText = readEffectiveNodeText(node)
        val key = nodeIdentityKey(node)
        val trackedText = if (key == lastEditNodeKey) lastCommittedText else null
        val trackedCursor = if (key == lastEditNodeKey) lastCommittedCursor else -1
        return InputMath.stripInlineAutocomplete(
            nodeText = rawText,
            selStart = node.textSelectionStart,
            selEnd = node.textSelectionEnd,
            lastCommittedText = trackedText,
            lastCommittedCursor = trackedCursor,
        )
    }

    private fun applyNodeText(node: AccessibilityNodeInfo, text: String, cursorPos: Int) {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        setNodeSelection(node, cursorPos)
        lastEditNodeKey = nodeIdentityKey(node)
        lastCommittedText = text
        lastCommittedCursor = cursorPos
    }

    private fun setNodeSelection(node: AccessibilityNodeInfo, pos: Int, endPos: Int = pos) {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, pos)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, endPos)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
    }

    private fun handleCtrlShortcut(node: AccessibilityNodeInfo, keyCode: Int) {
        val nodeKey = nodeIdentityKey(node)
        val wasSelectedAll = (lastSelectedAllNodeKey == nodeKey)
        clearTrackedTypingState()

        when (keyCode) {
            AndroidKeyEvent.KEYCODE_A -> {
                val len = readEffectiveNodeText(node).length
                setNodeSelection(node, 0, len)
                lastSelectedAllNodeKey = nodeKey
            }
            AndroidKeyEvent.KEYCODE_C -> {
                val fullText = readEffectiveNodeText(node)
                val selected = InputMath.extractSelectedText(
                    fullText,
                    node.textSelectionStart,
                    node.textSelectionEnd,
                ).ifEmpty { readRecentSelectionEventText() }
                    .ifEmpty { if (wasSelectedAll) fullText else "" }
                node.performAction(AccessibilityNodeInfo.ACTION_COPY)
                pushCopiedTextToLinux(selected)
            }
            AndroidKeyEvent.KEYCODE_X -> {
                val fullText = readEffectiveNodeText(node)
                val selected = InputMath.extractSelectedText(
                    fullText,
                    node.textSelectionStart,
                    node.textSelectionEnd,
                ).ifEmpty { readRecentSelectionEventText() }
                    .ifEmpty { if (wasSelectedAll) fullText else "" }
                node.performAction(AccessibilityNodeInfo.ACTION_CUT)
                if (selected.isNotEmpty()) {
                    pushCopiedTextToLinux(selected)
                } else {
                    // Fallback: infer the cut substring by diffing beforeText vs afterText.
                    mainHandler.postDelayed({
                        val refreshed = findFocusedEditableNode() ?: return@postDelayed
                        try {
                            refreshed.refresh()
                            val afterText = readEffectiveNodeText(refreshed)
                            val cutDiff = InputMath.extractCutDiff(fullText, afterText)
                            if (cutDiff.isNotEmpty()) {
                                pushCopiedTextToLinux(cutDiff)
                            }
                        } finally {
                            @Suppress("DEPRECATION")
                            refreshed.recycle()
                        }
                    }, 80L)
                }
            }
            AndroidKeyEvent.KEYCODE_V -> node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
    }

    private fun pushCopiedTextToLinux(selectedText: String) {
        if (!ClipboardSyncManager.isConnected()) return
        if (selectedText.isNotEmpty()) {
            // Directly push the selected substring from AccessibilityNodeInfo so Ctrl+C/Ctrl+X
            // works immediately on Android 10-15 without violating Background Activity Launch rules.
            ClipboardSyncManager.pushLocalText(selectedText, explicitTrigger = true)
            return
        }
        if (RemoteInputMethodService.isSelectedAsActiveIme(this)) {
            mainHandler.postDelayed({
                ClipboardSyncManager.readAndPushLocalClipboard(this, explicitTrigger = false)
            }, 120L)
        }
    }

    private fun performEnterOnNode(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val imeEnterId = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            if (node.actionList.any { it.id == imeEnterId }) {
                if (node.performAction(imeEnterId)) {
                    return
                }
            }
        }
        if (node.isMultiLine) {
            val current = readEffectiveNodeText(node)
            val (updated, cursor) = InputMath.insertText(
                current,
                node.textSelectionStart,
                node.textSelectionEnd,
                "\n",
            )
            applyNodeText(node, updated, cursor)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
    }

    companion object {
        private const val TAG = "RemoteAccessibilitySvc"
        private const val DOWN_STROKE_MS = 1L
        private const val MOVE_STROKE_MS = 16L
        private const val UP_STROKE_MS = 10L
        private const val CONTROLLED_SCROLL_THRESHOLD_PX = 30.0
        private const val CONTROLLED_SCROLL_MOVE_MS = 65L
        private const val PINCH_POINTER_A = 1
        private const val PINCH_POINTER_B = 2
        private const val PINCH_DURATION_MS = 200L

        @Volatile
        var instance: RemoteAccessibilityService? = null
            private set
    }
}
