package dev.vibetranslate.core.pipeline

/**
 * System 0 Do-Not-Translate Guard & Online Player Name Shielding.
 * Prevents translating slash commands, URLs, coordinates, pure numbers, Roman numerals,
 * resource paths, single-key hints, leaderboard player rows (`PlayerName [GUILD]`),
 * standalone Minecraft usernames, and protects online player IDs via immutable §Pi§ tokens.
 */
class DoNotTranslateGuard {

    sealed interface GuardDecision {
        data class Skip(val reason: SkipReason) : GuardDecision
        data class Proceed(
            val maskedText: String,
            val shieldedPlayers: List<String>,
            val shieldedCommands: List<String> = emptyList(),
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
        LEADERBOARD_OR_USERNAME,
    }

    private class CompiledPlayerMatchers(
        val sortedNames: List<String>,
        val minLength: Int,
        val patterns: List<Regex>,
    )

    @Volatile
    private var compiledPlayers: CompiledPlayerMatchers = CompiledPlayerMatchers(emptyList(), Int.MAX_VALUE, emptyList())

    private val legacyFormattingRegex = Regex("""§[0-9a-fk-orxA-FK-ORX]""")
    private val astMarkerRegex = Regex("""⟦\d+⟧""")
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
        """^(?:§[PC]\d+§|\[[^\]]{1,16}]|\s|[.,!?:;\[\]()<>-])*$""",
    )
    // Matches Hypixel / RPG hologram leaderboard rows:
    // e.g. "NightHeartless [MEOW]", "1. TheFirstOracle [RISING✪] - 42,100", "[MVP+] CoalOne", "#3 hokky0930 [200JP] 1,240"
    private val leaderboardPlayerRowRegex = Regex(
        """^(?:(?:#?\d+[.):]?)\s+)?(?:\[[^\]]{1,16}]\s+)?([A-Za-z0-9_]{3,16})(?:\s+\[[^\]]{1,16}])(?:\s*[-–—:]?\s*[\d,.\s/%kKmMbB]+)?$""",
    )
    // Matches ranked player rows without guild tag: e.g. "1. NightHeartless - 1,234" or "#5 engie_ninja: 420"
    private val rankedPlayerScoreRegex = Regex(
        """^(?:#?\d+[.):])\s+([A-Za-z0-9_]{3,16})\s*[-–—:]\s*[\d,.\s/%kKmMbB]+$""",
    )
    // Matches rank-prefixed player nametag only: e.g. "[MVP+] Oberrouge", "[VIP] Steve_99"
    private val rankPrefixPlayerOnlyRegex = Regex(
        """^\[[^\]]{1,16}]\s+[A-Za-z0-9_]{3,16}$""",
    )
    private val singleMcUsernameCandidateRegex = Regex("""^[A-Za-z0-9_]{3,16}$""")
    // Matches internal map/plugin snake_case identifiers like `ctt_Lobby_Sign_125`, `npc_quest_01`, `ui_panel_header`
    private val internalSnakeIdRegex = Regex("""^[A-Za-z0-9]+(?:_[A-Za-z0-9]+){2,}$""")
    // Matches inline Minecraft slash commands inside prose (e.g. "Type /lobby to return", "Use §e/spawn§r",
    // "⟦0⟧Type ⟦1⟧/hub⟦2⟧!"), strictly avoiding URLs (`https://a.com/lobby`), fractions (`10/20`), and `yes/no`.
    private val inlineSlashCommandRegex = Regex(
        """(?<=^|[\s⟦⟧(\[{\"'`]|§[0-9a-fk-orxA-FK-ORX])(/[a-zA-Z][a-zA-Z0-9_:-]{0,28})(?![A-Za-z0-9_/])""",
    )

    fun updateOnlinePlayers(playerNames: Collection<String>) {
        val sorted = playerNames
            .asSequence()
            .map { it.trim() }
            .filter { it.length >= 3 }
            .distinctBy { it.lowercase() }
            .sortedByDescending { it.length }
            .toList()
        if (sorted == compiledPlayers.sortedNames) return

        if (sorted.isEmpty()) {
            compiledPlayers = CompiledPlayerMatchers(emptyList(), Int.MAX_VALUE, emptyList())
            return
        }

        val asciiNames = ArrayList<String>(sorted.size)
        val nonAsciiNames = ArrayList<String>()
        var minLen = Int.MAX_VALUE
        for (name in sorted) {
            if (name.length < minLen) minLen = name.length
            if (name.all { it.code < 128 && (it.isLetterOrDigit() || it == '_') }) {
                asciiNames.add(name)
            } else {
                nonAsciiNames.add(name)
            }
        }

        // Pre-compile into chunked alternation regexes ONCE when the online player list changes
        // (eliminates hundreds of Pattern.compile() calls per render frame on busy multiplayer servers).
        val patterns = ArrayList<Regex>()
        for (chunk in asciiNames.chunked(48)) {
            val alt = chunk.joinToString("|") { Regex.escape(it) }
            patterns.add(Regex("""(?<![A-Za-z0-9_])(?:$alt)(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE))
        }
        for (chunk in nonAsciiNames.chunked(32)) {
            val alt = chunk.joinToString("|") { Regex.escape(it) }
            patterns.add(Regex("""(?:$alt)""", RegexOption.IGNORE_CASE))
        }
        compiledPlayers = CompiledPlayerMatchers(sorted, minLen, patterns)
    }

    fun inspect(rawText: String): GuardDecision {
        val normalizedInput = FancyFontNormalizer.normalize(rawText)
        val trimmed = normalizedInput.trim()
        if (trimmed.isEmpty()) return GuardDecision.Skip(SkipReason.BLANK_OR_SYMBOLS_ONLY)
        if (trimmed.startsWith("/")) return GuardDecision.Skip(SkipReason.SLASH_COMMAND)

        val stripped = stripFormattingAndAst(trimmed)
        if (stripped.isEmpty() || !FancyFontNormalizer.containsTranslatableLetter(stripped)) {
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
        if (resourceLocationRegex.matches(stripped) || internalSnakeIdRegex.matches(stripped)) {
            return GuardDecision.Skip(SkipReason.RESOURCE_LOCATION)
        }
        if (keyHintRegex.matches(stripped)) {
            return GuardDecision.Skip(SkipReason.KEY_HINT)
        }
        if (leaderboardPlayerRowRegex.matches(stripped) ||
            rankedPlayerScoreRegex.matches(stripped) ||
            rankPrefixPlayerOnlyRegex.matches(stripped) ||
            looksLikeStandaloneUsername(stripped)
        ) {
            return GuardDecision.Skip(SkipReason.LEADERBOARD_OR_USERNAME)
        }

        val (cmdMasked, commands) = shieldInlineCommands(normalizedInput)
        val (masked, players) = shieldOnlinePlayers(cmdMasked)
        val maskedStripped = stripFormattingAndAst(masked)
        if ((players.isNotEmpty() || commands.isNotEmpty()) && playerPlaceholderOnlyRegex.matches(maskedStripped)) {
            return GuardDecision.Skip(SkipReason.ONLY_PLAYER_NAMES)
        }

        return GuardDecision.Proceed(
            maskedText = masked,
            shieldedPlayers = players,
            shieldedCommands = commands,
        )
    }

    /**
     * Shields inline slash commands (e.g. `/lobby`, `/spawn`, `/party`) as immutable `§C0§` tokens
     * so translators NEVER turn `"Type /lobby"` into `"输入 /大厅"`.
     */
    fun shieldInlineCommands(input: String): Pair<String, List<String>> {
        if (!input.contains('/')) return input to emptyList()
        val captured = mutableListOf<String>()
        val masked = inlineSlashCommandRegex.replace(input) { match ->
            val cmd = match.groupValues[1]
            val existingIdx = captured.indexOf(cmd)
            val slot = if (existingIdx >= 0) {
                existingIdx
            } else {
                captured.add(cmd)
                captured.lastIndex
            }
            "§C${slot}§"
        }
        return masked to captured
    }

    fun restoreInlineCommands(translated: String, shieldedCommands: List<String>): String {
        if (shieldedCommands.isEmpty()) return translated
        var result = translated
        shieldedCommands.forEachIndexed { index, originalCmd ->
            result = result.replace("§C${index}§", originalCmd)
        }
        return result
    }

    fun restoreAll(
        translated: String,
        shieldedPlayers: List<String>,
        shieldedCommands: List<String>,
    ): String {
        val withPlayers = restorePlayers(translated, shieldedPlayers)
        return restoreInlineCommands(withPlayers, shieldedCommands)
    }

    fun shieldOnlinePlayers(input: String): Pair<String, List<String>> {
        val compiled = compiledPlayers
        if (compiled.patterns.isEmpty() || input.length < compiled.minLength) return input to emptyList()

        var captured: MutableList<String>? = null
        var working = input

        for (pattern in compiled.patterns) {
            if (!pattern.containsMatchIn(working)) continue
            working = pattern.replace(working) { match ->
                val list = captured ?: ArrayList<String>(4).also { captured = it }
                val existingIndex = list.indexOfFirst { it == match.value }
                val slot = if (existingIndex >= 0) {
                    existingIndex
                } else {
                    list.add(match.value)
                    list.lastIndex
                }
                "§P${slot}§"
            }
        }
        return working to (captured ?: emptyList())
    }

    fun restorePlayers(translated: String, shieldedPlayers: List<String>): String {
        if (shieldedPlayers.isEmpty()) return translated
        var result = translated
        shieldedPlayers.forEachIndexed { index, originalName ->
            result = result.replace("§P${index}§", originalName)
        }
        return result
    }

    private fun stripFormattingAndAst(text: String): String {
        val noAst = astMarkerRegex.replace(text, "")
        return legacyFormattingRegex.replace(noAst, "").trim()
    }

    /**
     * Detects standalone Minecraft usernames that are NOT normal English words:
     * - Contains underscore (`engie_ninja`, `offlist_`, `mc_hi_qwq_`)
     * - Mixes letters and digits (`hokky0930`, `tarakan2003`, `Player734`)
     * - Internal CamelCase with >=2 uppercase letters and >=1 lowercase (`NightHeartless`, `SweetRachel`, `TheFirstOracle`)
     */
    private fun looksLikeStandaloneUsername(stripped: String): Boolean {
        if (!singleMcUsernameCandidateRegex.matches(stripped)) return false
        if (stripped.contains('_')) return true
        val hasDigit = stripped.any { it.isDigit() }
        val hasLetter = stripped.any { it.isLetter() }
        if (hasDigit && hasLetter) return true

        val hasLower = stripped.any { it.isLowerCase() }
        val internalUpper = stripped.drop(1).any { it.isUpperCase() }
        return hasLower && internalUpper
    }
}
