package com.androidlinuxremote.agent.input

/**
 * Pure Kotlin helpers for normalized-to-pixel coordinate conversion and editable text mutations.
 */
object InputMath {
    /**
     * Converts normalized `[0.0, 1.0]` wire coordinates into physical screen pixel coordinates
     * clamped safely inside `[0, displayWidth - 1]` x `[0, displayHeight - 1]`.
     */
    fun toPixelCoords(
        normX: Float,
        normY: Float,
        displayWidth: Int,
        displayHeight: Int,
    ): Pair<Float, Float> {
        val maxX = (displayWidth - 1).coerceAtLeast(0).toFloat()
        val maxY = (displayHeight - 1).coerceAtLeast(0).toFloat()
        val px = (normX.coerceIn(0f, 1f) * displayWidth).coerceIn(0f, maxX)
        val py = (normY.coerceIn(0f, 1f) * displayHeight).coerceIn(0f, maxY)
        return px to py
    }

    /**
     * Inserts [insertion] into [currentText] at `[selStart, selEnd]` (or appends if selection is invalid).
     * Returns `(updatedText, newCursorOffset)`.
     */
    fun insertText(
        currentText: String,
        selStart: Int,
        selEnd: Int,
        insertion: String,
    ): Pair<String, Int> {
        val len = currentText.length
        val (start, end) = normalizedSelection(len, selStart, selEnd)
        val updated = buildString(len - (end - start) + insertion.length) {
            append(currentText, 0, start)
            append(insertion)
            append(currentText, end, len)
        }
        return updated to (start + insertion.length)
    }

    /**
     * Performs a backspace operation on [currentText] given `[selStart, selEnd]`.
     * Returns `(updatedText, newCursorOffset)`.
     */
    fun deleteBackward(
        currentText: String,
        selStart: Int,
        selEnd: Int,
    ): Pair<String, Int> {
        val len = currentText.length
        if (len == 0) return "" to 0
        val (start, end) = normalizedSelection(len, selStart, selEnd)
        if (end > start) {
            val updated = currentText.removeRange(start, end)
            return updated to start
        }
        if (start <= 0) return currentText to 0
        val deleteFrom = Character.offsetByCodePoints(currentText, start, -1)
        val updated = currentText.removeRange(deleteFrom, start)
        return updated to deleteFrom
    }

    /**
     * Performs a forward-delete operation on [currentText] given `[selStart, selEnd]`.
     * Returns `(updatedText, newCursorOffset)`.
     */
    fun deleteForward(
        currentText: String,
        selStart: Int,
        selEnd: Int,
    ): Pair<String, Int> {
        val len = currentText.length
        if (len == 0) return "" to 0
        val (start, end) = normalizedSelection(len, selStart, selEnd)
        if (end > start) {
            val updated = currentText.removeRange(start, end)
            return updated to start
        }
        if (start >= len) return currentText to len
        val deleteTo = Character.offsetByCodePoints(currentText, start, 1)
        val updated = currentText.removeRange(start, deleteTo)
        return updated to start
    }

    /**
     * Extracts the currently selected substring from [currentText] given `[selStart, selEnd]`,
     * or returns `""` if no range is selected.
     */
    fun extractSelectedText(
        currentText: String,
        selStart: Int,
        selEnd: Int,
    ): String {
        val len = currentText.length
        if (len == 0 || selStart < 0 || selEnd < 0) return ""
        val a = selStart.coerceIn(0, len)
        val b = selEnd.coerceIn(0, len)
        val start = minOf(a, b)
        val end = maxOf(a, b)
        return if (end > start) currentText.substring(start, end) else ""
    }

    /**
     * Infers the contiguous substring removed by a Cut (`Ctrl+X`) operation by comparing
     * [before] and [after] when a view does not report selection offsets.
     */
    fun extractCutDiff(before: String, after: String): String {
        if (before.length <= after.length) return ""
        var prefix = 0
        while (prefix < after.length && before[prefix] == after[prefix]) {
            prefix++
        }
        var suffix = 0
        val maxSuffix = after.length - prefix
        while (suffix < maxSuffix &&
            before[before.length - 1 - suffix] == after[after.length - 1 - suffix]
        ) {
            suffix++
        }
        val cutEnd = before.length - suffix
        return if (cutEnd > prefix) before.substring(prefix, cutEnd) else ""
    }

    private fun normalizedSelection(len: Int, selStart: Int, selEnd: Int): Pair<Int, Int> {
        if (selStart < 0 || selEnd < 0) {
            return len to len
        }
        val a = selStart.coerceIn(0, len)
        val b = selEnd.coerceIn(0, len)
        return if (a <= b) a to b else b to a
    }

    /**
     * Strips uncommitted browser URL-bar inline autocomplete suffixes (e.g., typing "g" causes
     * the browser to display "google.com" with cursor at index 1 while reporting `selStart=1, selEnd=1`).
     *
     * When [nodeText] is longer than [lastCommittedText], starts with [lastCommittedText]
     * (case-insensitively), and the cursor is still at [lastCommittedCursor] (or unknown `< 0`),
     * returns `(lastCommittedText, lastCommittedCursor, lastCommittedCursor)` so the next typed
     * character or backspace does not permanently commit the inline suggestion.
     */
    fun stripInlineAutocomplete(
        nodeText: String,
        selStart: Int,
        selEnd: Int,
        lastCommittedText: String?,
        lastCommittedCursor: Int,
    ): Triple<String, Int, Int> {
        if (lastCommittedText != null &&
            lastCommittedText.isNotEmpty() &&
            lastCommittedCursor == lastCommittedText.length &&
            nodeText.length > lastCommittedText.length &&
            nodeText.startsWith(lastCommittedText, ignoreCase = true)
        ) {
            val cursorAtEndOfTyped =
                (selStart == lastCommittedCursor && (selEnd == lastCommittedCursor || selEnd == nodeText.length)) ||
                    (selStart < 0 && selEnd < 0)
            if (cursorAtEndOfTyped) {
                return Triple(lastCommittedText, lastCommittedCursor, lastCommittedCursor)
            }
        }
        return Triple(nodeText, selStart, selEnd)
    }
}

data class PinchGesture(
    val startAx: Float,
    val startAy: Float,
    val endAx: Float,
    val endAy: Float,
    val startBx: Float,
    val startBy: Float,
    val endBx: Float,
    val endBy: Float,
)

/**
 * Pure Kotlin state machine pairing simultaneous two-finger pinch-to-zoom events
 * (`pointerId = 1` and `pointerId = 2`) into a single atomic [PinchGesture].
 */
class PinchGestureAssembler(
    private val pointerA: Int = 1,
    private val pointerB: Int = 2,
) {
    private val starts = mutableMapOf<Int, Pair<Float, Float>>()
    private val ends = mutableMapOf<Int, Pair<Float, Float>>()

    fun onDown(pointerId: Int, x: Float, y: Float) {
        starts[pointerId] = x to y
        ends.remove(pointerId)
    }

    fun onMove(pointerId: Int, x: Float, y: Float) {
        ends[pointerId] = x to y
    }

    fun onUp(pointerId: Int, x: Float, y: Float): PinchGesture? {
        ends[pointerId] = x to y
        val startA = starts[pointerA]
        val startB = starts[pointerB]
        val endA = ends[pointerA]
        val endB = ends[pointerB]
        if (startA != null && startB != null && endA != null && endB != null) {
            clear()
            return PinchGesture(
                startAx = startA.first,
                startAy = startA.second,
                endAx = endA.first,
                endAy = endA.second,
                startBx = startB.first,
                startBy = startB.second,
                endBx = endB.first,
                endBy = endB.second,
            )
        }
        return null
    }

    fun clear() {
        starts.clear()
        ends.clear()
    }
}
