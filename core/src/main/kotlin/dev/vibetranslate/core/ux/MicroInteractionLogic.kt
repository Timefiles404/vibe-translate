package dev.vibetranslate.core.ux

import dev.vibetranslate.core.VibeTranslateCore

/**
 * Pure-Kotlin state machine for the 450ms sliding-window Triple-Space shortcut in ChatScreen.
 *
 * Safeguards:
 * 1. Ignores Space presses while an IME composition (e.g. Pinyin/Kana preedit) is active.
 * 2. Resets streak if any non-Space key is pressed in between (preventing fast English typing false-positives).
 * 3. Computes exact number of trailing spaces to strip from the chat input box upon trigger.
 */
class TripleSpaceDetector(
    private val windowMillis: Long = 450L,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    private val pressTimestamps = LongArray(3)
    private var count: Int = 0

    /**
     * Records a Space key press. Returns `true` if 3 consecutive Space presses occurred within [windowMillis].
     */
    fun onSpacePressed(isImeComposing: Boolean = false): Boolean {
        if (isImeComposing) {
            reset()
            return false
        }
        val now = clockMillis()
        if (count < 3) {
            pressTimestamps[count] = now
            count++
        } else {
            pressTimestamps[0] = pressTimestamps[1]
            pressTimestamps[1] = pressTimestamps[2]
            pressTimestamps[2] = now
        }

        if (count == 3 && (pressTimestamps[2] - pressTimestamps[0]) <= windowMillis) {
            reset()
            return true
        }
        return false
    }

    /**
     * Must be invoked when any non-Space character/navigation key is pressed in ChatScreen.
     */
    fun onNonSpaceKeyPressed() {
        reset()
    }

    fun reset() {
        count = 0
    }

    /**
     * Strips up to [maxSpaces] trailing ASCII spaces immediately preceding [cursorPosition].
     */
    fun stripMisTypedSpaces(
        currentText: String,
        cursorPosition: Int = currentText.length,
        maxSpaces: Int = 3,
    ): Pair<String, Int> {
        val safeCursor = cursorPosition.coerceIn(0, currentText.length)
        var removeCount = 0
        while (removeCount < maxSpaces && safeCursor - 1 - removeCount >= 0) {
            if (currentText[safeCursor - 1 - removeCount] == ' ') {
                removeCount++
            } else {
                break
            }
        }
        if (removeCount == 0) return currentText to safeCursor
        val updated = currentText.removeRange(safeCursor - removeCount, safeCursor)
        return updated to (safeCursor - removeCount)
    }
}

/**
 * Single-message escape hatch parser (leading backtick `` ` `` skips outbound translation once).
 */
object DraftEscapeHatch {
    sealed interface Result {
        data class BypassOnce(val strippedMessage: String) : Result
        data class NormalDraft(val message: String) : Result
    }

    fun inspect(rawDraft: String): Result {
        if (rawDraft.startsWith(VibeTranslateCore.ESCAPE_PREFIX) && rawDraft.length > 1) {
            return Result.BypassOnce(rawDraft.substring(1))
        }
        return Result.NormalDraft(rawDraft)
    }
}
