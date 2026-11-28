package dev.vibetranslate.core.ux

/**
 * 100% server-agnostic streaming/typewriter HUD text debouncer.
 *
 * Works purely on text time-series geometry without inspecting any server-specific fonts or control hints:
 * - Prefix-growth frames (typical typewriter reveal: `"Hey"` -> `"Hey, Bob"` -> `"Hey, Bob! Ready?"`)
 *   adaptively wait until character growth has settled for `max(minStreamSettleMs, avgInterval * 4)`
 *   (capped at [maxStreamSettleMs]) before requesting ONE clean full-sentence translation.
 * - Instant screen switches (e.g. switching classes on a custom selection screen) wait only
 *   [instantSettleMs] to confirm no typewriter growth starts, or 0ms if already cached in L1.
 */
class AdaptiveHudStreamDebouncer(
    private val minStreamSettleMs: Long = 380L,
    private val unfinishedStreamSettleMs: Long = 580L,
    private val maxStreamSettleMs: Long = 820L,
    private val instantSettleMs: Long = 160L,
    private val staleTimeoutMs: Long = 3_600L,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    data class StateSnapshot(
        val lines: List<String>,
        val signature: String,
        val isStreamingGrowth: Boolean,
        val readyToTranslate: Boolean,
        val firstSeenMs: Long,
        val lastSeenMs: Long,
        val lastChangeMs: Long,
    )

    private var currentLines: List<String> = emptyList()
    private var currentSignature: String = ""
    private var firstSeenMs: Long = 0L
    private var lastSeenMs: Long = 0L
    private var lastChangeMs: Long = 0L
    private var isStreamingGrowth: Boolean = false
    private var avgGrowthIntervalMs: Long = 90L

    fun clear() {
        currentLines = emptyList()
        currentSignature = ""
        isStreamingGrowth = false
        firstSeenMs = 0L
        lastSeenMs = 0L
        lastChangeMs = 0L
    }

    fun observe(lines: List<String>): StateSnapshot? {
        val cleaned = lines.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) {
            clear()
            return null
        }

        val now = clockMillis()
        val sig = cleaned.joinToString("\n")
        if (sig == currentSignature) {
            lastSeenMs = now
            return snapshotAt(now)
        }

        val wasPrefixGrowth = isPrefixGrowth(currentLines, cleaned)
        if (wasPrefixGrowth && lastChangeMs > 0L) {
            val dt = (now - lastChangeMs).coerceIn(25L, 400L)
            avgGrowthIntervalMs = ((avgGrowthIntervalMs * 2L) + dt) / 3L
            isStreamingGrowth = true
        } else {
            firstSeenMs = now
            isStreamingGrowth = false
            avgGrowthIntervalMs = 90L
        }

        currentLines = cleaned
        currentSignature = sig
        lastSeenMs = now
        lastChangeMs = now
        return snapshotAt(now)
    }

    fun keepAlive() {
        if (currentLines.isNotEmpty()) {
            lastSeenMs = clockMillis()
        }
    }

    fun currentSnapshot(): StateSnapshot? {
        if (currentLines.isEmpty()) return null
        val now = clockMillis()
        if (now - lastSeenMs > staleTimeoutMs) {
            clear()
            return null
        }
        return snapshotAt(now)
    }

    private fun snapshotAt(now: Long): StateSnapshot {
        val settleWindow = if (isStreamingGrowth) {
            val baseMin = if (looksLikeCompleteSentence(currentLines.lastOrNull().orEmpty())) {
                minStreamSettleMs
            } else {
                unfinishedStreamSettleMs
            }
            (avgGrowthIntervalMs * 4L).coerceIn(baseMin, maxStreamSettleMs)
        } else {
            instantSettleMs
        }
        val ready = (now - lastChangeMs) >= settleWindow
        return StateSnapshot(
            lines = currentLines,
            signature = currentSignature,
            isStreamingGrowth = isStreamingGrowth,
            readyToTranslate = ready,
            firstSeenMs = firstSeenMs,
            lastSeenMs = lastSeenMs,
            lastChangeMs = lastChangeMs,
        )
    }

    private fun looksLikeCompleteSentence(text: String): Boolean {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return true
        val last = trimmed.last()
        return last == '.' || last == '!' || last == '?' || last == '…' ||
            last == '"' || last == '\'' || last == ']' || last == ')' ||
            last == '。' || last == '！' || last == '？' || last == '”' || last == '）'
    }

    private fun isPrefixGrowth(prev: List<String>, next: List<String>): Boolean {
        if (prev.isEmpty() || next.size < prev.size) return false
        val prevJoined = prev.joinToString(" ")
        val nextJoined = next.joinToString(" ")
        if (nextJoined.length > prevJoined.length && nextJoined.startsWith(prevJoined)) {
            return true
        }
        // Also detect when an earlier line stays unchanged (e.g. speaker header) while a later line grows
        var anyGrew = false
        for (idx in prev.indices) {
            val p = prev[idx]
            val n = next[idx]
            if (n == p) continue
            if (n.length > p.length && n.startsWith(p)) {
                anyGrew = true
            } else {
                return false
            }
        }
        return anyGrew || next.size > prev.size
    }
}
