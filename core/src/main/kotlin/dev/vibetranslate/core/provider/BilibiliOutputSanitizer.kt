package dev.vibetranslate.core.provider

/**
 * Mandatory output sanitizer for Bilibili `Index-Translate` and open-weights translation models.
 *
 * Strips reasoning leaks (`<think>...</think>`), Markdown code fences, explanatory prefixes,
 * detects length inflation / N-gram repetition loops, and verifies placeholder preservation.
 */
object BilibiliOutputSanitizer {

    enum class RejectReason {
        EMPTY_OUTPUT,
        LENGTH_INFLATION,
        REPETITION_LOOP,
        PLACEHOLDER_CORRUPTED,
    }

    sealed interface SanitizeResult {
        data class Clean(val text: String) : SanitizeResult
        data class Rejected(val reason: RejectReason, val detail: String) : SanitizeResult
    }

    private val closedThinkRegex = Regex("""<think>[\s\S]*?</think>""", RegexOption.IGNORE_CASE)
    private val unclosedThinkRegex = Regex("""<think>[\s\S]*$""", RegexOption.IGNORE_CASE)
    private val codeFenceRegex = Regex("""^\s*```[a-zA-Z0-9_-]*\s*([\s\S]*?)\s*```\s*$""")
    private val chattyPrefixRegex = Regex(
        """^(?:translation|translated\s+text|output|here\s+is\s+the\s+translation|译文|翻译结果|翻译)\s*[:：]\s*""",
        RegexOption.IGNORE_CASE,
    )
    // Detects any 2..20 char sequence repeating consecutively >= 4 times (e.g. "伤害伤害伤害伤害" or "abcabcabcabc")
    private val repetitionLoopRegex = Regex("""(.{2,20})\1{3,}""")
    private val singleCharFloodRegex = Regex("""([^\s])\1{9,}""")
    private val criticalPlaceholderRegex = Regex("""\{\d+\}|§[PCMG]\d+§""")
    private val astMarkerRegex = Regex("""⟦\d+⟧""")

    fun sanitize(sourceText: String, rawModelOutput: String): SanitizeResult {
        var cleaned = closedThinkRegex.replace(rawModelOutput, "")
        cleaned = unclosedThinkRegex.replace(cleaned, "")
        cleaned = cleaned.trim()

        codeFenceRegex.matchEntire(cleaned)?.let { match ->
            cleaned = match.groupValues[1].trim()
        }

        cleaned = chattyPrefixRegex.replace(cleaned, "").trim()

        // Strip wrapping quotes only if source was not quoted and model wrapped the whole output
        if (cleaned.length >= 2 &&
            ((cleaned.startsWith('"') && cleaned.endsWith('"') && !sourceText.trim().startsWith('"')) ||
                (cleaned.startsWith('“') && cleaned.endsWith('”') && !sourceText.trim().startsWith('“')))
        ) {
            cleaned = cleaned.substring(1, cleaned.length - 1).trim()
        }

        if (cleaned.isEmpty()) {
            return SanitizeResult.Rejected(RejectReason.EMPTY_OUTPUT, "Sanitized output is empty")
        }

        val maxAllowedLength = (sourceText.length * 3.5 + 32).toInt()
        if (sourceText.length >= 8 && cleaned.length > maxAllowedLength) {
            return SanitizeResult.Rejected(
                RejectReason.LENGTH_INFLATION,
                "Output length ${cleaned.length} exceeds limit $maxAllowedLength for source length ${sourceText.length}",
            )
        }

        if (repetitionLoopRegex.containsMatchIn(cleaned) || singleCharFloodRegex.containsMatchIn(cleaned)) {
            return SanitizeResult.Rejected(
                RejectReason.REPETITION_LOOP,
                "Detected consecutive repetition loop in output",
            )
        }

        // Verify all {i} numeric template slots and §Pi§ player shields survived intact
        val requiredPlaceholders = criticalPlaceholderRegex.findAll(sourceText).map { it.value }.toList()
        for (token in requiredPlaceholders) {
            if (!cleaned.contains(token)) {
                return SanitizeResult.Rejected(
                    RejectReason.PLACEHOLDER_CORRUPTED,
                    "Missing required placeholder '$token'",
                )
            }
        }

        // For multi-slot AST strings (2+ ⟦i⟧ markers), verify all slot indices survived
        val sourceAstMarkers = astMarkerRegex.findAll(sourceText).map { it.value }.toSet()
        if (sourceAstMarkers.size >= 2) {
            for (marker in sourceAstMarkers) {
                if (!cleaned.contains(marker)) {
                    return SanitizeResult.Rejected(
                        RejectReason.PLACEHOLDER_CORRUPTED,
                        "Missing multi-slot AST marker '$marker'",
                    )
                }
            }
        }

        return SanitizeResult.Clean(cleaned)
    }
}
