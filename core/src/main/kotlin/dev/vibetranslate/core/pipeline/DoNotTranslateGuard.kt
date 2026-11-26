package dev.vibetranslate.core.pipeline

/**
 * System 0 Do-Not-Translate Guard & Online Player Name Shielding.
 * Prevents translating slash commands, URLs, coordinates, pure numbers, Roman numerals,
 * resource paths, single-key hints, and protects online player IDs via immutable §Pi§ tokens.
 */
class DoNotTranslateGuard {

    sealed interface GuardDecision {
        data class Skip(val reason: SkipReason) : GuardDecision
        data class Proceed(
            val maskedText: String,
            val shieldedPlayers: List<String>,
        ) : GuardDecision
    }

    enum class SkipReason {
        BLANK_OR_SYMBOLS_ONLY,
        SLASH_COMMAND,
        URL_OR_ADDRESS,
        COORDINATES,
        NUMERIC_OR_TIMER,
        ROMAN_NUMERAL,
        RESOURCE_LOCATION,
        KEY_HINT,
        ONLY_PLAYER_NAMES,
    }

    @Volatile
    private var sortedOnlinePlayers: List<String> = emptyList()

    private val legacyFormattingRegex = Regex("""§[0-9a-fk-orxA-FK-ORX]""")
    private val urlRegex = Regex(
        """^(?:https?://\S+|www\.\S+|[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)+(?::\d{2,5})?(?:/\S*)?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val coordTupleRegex = Regex(
        """^[\[(]?\s*[+-]?\d+(?:\.\d+)?\s*[,/ ]\s*[+-]?\d+(?:\.\d+)?(?:\s*[,/ ]\s*[+-]?\d+(?:\.\d+)?)?\s*[\])]?$""",
    )
    private val labeledCoordRegex = Regex(
        """^(?:x\s*[:=]?\s*[+-]?\d+(?:\.\d+)?[\s,;]+)?y\s*[:=]?\s*[+-]?\d+(?:\.\d+)?[\s,;]+z\s*[:=]?\s*[+-]?\d+(?:\.\d+)?$|^x\s*[:=]?\s*[+-]?\d+(?:\.\d+)?[\s,;]+z\s*[:=]?\s*[+-]?\d+(?:\.\d+)?$""",
        RegexOption.IGNORE_CASE,
    )
    private val numericOrTimerRegex = Regex(
        """^[+-]?[\d,.\s/%×xX*:+-]+$""",
    )
    private val romanNumeralRegex = Regex(
        """^(?:M{0,3})(?:CM|CD|D?C{0,3})(?:XC|XL|L?X{0,3})(?:IX|IV|V?I{0,3})$""",
    )
    private val resourceLocationRegex = Regex(
        """^[a-z0-9_.-]+:[a-z0-9_./-]+$""",
    )
    private val keyHintRegex = Regex(
        """^(?:[A-Za-z0-9]|\[[A-Za-z0-9_+ -]{1,12}])$""",
    )
    private val playerPlaceholderOnlyRegex = Regex(
        """^(?:§P\d+§|\s|[.,!?:;\[\]()<>-])*$""",
    )

    /**
     * Updates the active online player name list (longest-first to prevent prefix partial matches).
     */
    fun updateOnlinePlayers(playerNames: Collection<String>) {
        sortedOnlinePlayers = playerNames
            .asSequence()
            .map { it.trim() }
            .filter { it.length >= 3 }
            .distinctBy { it.lowercase() }
            .sortedByDescending { it.length }
            .toList()
    }

    fun inspect(rawText: String): GuardDecision {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return GuardDecision.Skip(SkipReason.BLANK_OR_SYMBOLS_ONLY)
        if (trimmed.startsWith("/")) return GuardDecision.Skip(SkipReason.SLASH_COMMAND)

        val stripped = legacyFormattingRegex.replace(trimmed, "").trim()
        if (stripped.isEmpty() || !containsTranslatableLetter(stripped)) {
            return GuardDecision.Skip(SkipReason.BLANK_OR_SYMBOLS_ONLY)
        }
        if (urlRegex.matches(stripped)) return GuardDecision.Skip(SkipReason.URL_OR_ADDRESS)
        if (coordTupleRegex.matches(stripped) || labeledCoordRegex.matches(stripped)) {
            return GuardDecision.Skip(SkipReason.COORDINATES)
        }
        if (stripped.any { it.isDigit() } && numericOrTimerRegex.matches(stripped)) {
            return GuardDecision.Skip(SkipReason.NUMERIC_OR_TIMER)
        }
        if (stripped.length <= 8 && romanNumeralRegex.matches(stripped)) {
            return GuardDecision.Skip(SkipReason.ROMAN_NUMERAL)
        }
        if (resourceLocationRegex.matches(stripped)) {
            return GuardDecision.Skip(SkipReason.RESOURCE_LOCATION)
        }
        if (keyHintRegex.matches(stripped)) {
            return GuardDecision.Skip(SkipReason.KEY_HINT)
        }

        val (masked, players) = shieldOnlinePlayers(rawText)
        val maskedStripped = legacyFormattingRegex.replace(masked, "").trim()
        if (players.isNotEmpty() && playerPlaceholderOnlyRegex.matches(maskedStripped)) {
            return GuardDecision.Skip(SkipReason.ONLY_PLAYER_NAMES)
        }

        return GuardDecision.Proceed(maskedText = masked, shieldedPlayers = players)
    }

    fun shieldOnlinePlayers(input: String): Pair<String, List<String>> {
        val players = sortedOnlinePlayers
        if (players.isEmpty() || input.isEmpty()) return input to emptyList()

        val captured = mutableListOf<String>()
        var working = input

        for (candidate in players) {
            val escaped = Regex.escape(candidate)
            val pattern = if (candidate.all { it.code < 128 && (it.isLetterOrDigit() || it == '_') }) {
                Regex("""(?<![A-Za-z0-9_])$escaped(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE)
            } else {
                Regex(escaped, RegexOption.IGNORE_CASE)
            }

            if (pattern.containsMatchIn(working)) {
                working = pattern.replace(working) { match ->
                    val existingIndex = captured.indexOfFirst { it == match.value }
                    val slot = if (existingIndex >= 0) {
                        existingIndex
                    } else {
                        captured.add(match.value)
                        captured.lastIndex
                    }
                    "§P${slot}§"
                }
            }
        }
        return working to captured
    }

    fun restorePlayers(translated: String, shieldedPlayers: List<String>): String {
        if (shieldedPlayers.isEmpty()) return translated
        var result = translated
        shieldedPlayers.forEachIndexed { index, originalName ->
            result = result.replace("§P${index}§", originalName)
        }
        return result
    }

    private fun containsTranslatableLetter(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            // Ignore Private Use Area custom icon fonts (\uE000..\uF8FF)
            if (code in 0xE000..0xF8FF) continue
            if (Character.isLetter(code)) return true
        }
        return false
    }
}
