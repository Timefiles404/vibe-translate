package dev.vibetranslate.core.pipeline

/**
 * Pure-Kotlin Multi-Line Cohesion Planner for Scoreboard Sidebars and Item Tooltip Lore.
 *
 * Minecraft servers frequently hard-wrap a single English sentence across 2–4 consecutive
 * scoreboard rows or item lore lines (e.g. `"You can find the Arcade Machines"` + `"room straight ahead!"`).
 * Translating each line in isolation produces broken, disjointed Chinese.
 *
 * This planner:
 * 1. Safely groups ONLY contiguous wrapped prose lines (strictly skipping `Key: Value` rows,
 *    ALL-CAPS headings/buttons, URLs, separators, and leaderboard rows).
 * 2. Translates each prose group as ONE complete sentence.
 * 3. Smoothly re-splits the translated Chinese back across the exact original line count,
 *    preferring natural punctuation/space boundaries so nothing breaks awkwardly.
 */
object MultiLineCohesionPlanner {

    data class LineGroup(
        val startIndex: Int,
        val endIndexInclusive: Int,
        val mergedText: String,
        val lineWeights: List<Int>,
    ) {
        val lineCount: Int get() = endIndexInclusive - startIndex + 1
        val isMultiLine: Boolean get() = lineCount > 1
    }

    private val legacyFormattingRegex = Regex("""§[0-9a-fk-orxA-FK-ORX]""")
    private val keyValueRowRegex = Regex("""^[A-Za-z0-9 _-]{1,22}\s*[:：]\s*.+$""")
    private val separatorRegex = Regex("""^[\s\-_=*~·•|+#.]{2,}$""")
    private val urlLikeRegex = Regex("""(?:https?://|www\.|[a-z0-9-]+\.(?:net|com|org|gg|io|xyz))""", RegexOption.IGNORE_CASE)
    private val leaderboardRowRegex = Regex("""^(?:#?\d+[.):]\s+)?(?:\[[^\]]{1,16}]\s+)?[A-Za-z0-9_]{3,16}\s+\[[^\]]{1,16}]""")

    private val danglingTailWords = setOf(
        "the", "a", "an", "to", "of", "in", "on", "with", "for", "and", "or", "but", "that", "this",
        "these", "those", "does", "do", "is", "are", "was", "were", "will", "would", "can", "could",
        "should", "may", "might", "your", "its", "their", "our", "my", "his", "her", "from", "by",
        "as", "at", "into", "onto", "when", "if", "has", "have", "had", "make", "makes", "very",
        "surprisingly", "actually", "just", "only", "even", "while", "before", "after", "about",
    )

    private val terminalEndChars = setOf('.', '!', '?', ':', ';', '。', '！', '？', '：', '；', ')', ']', '”', '"')

    /**
     * Partitions [plainLines] into single-line and multi-line cohesive prose groups.
     */
    fun planGroups(plainLines: List<String>, maxGroupLines: Int = 4): List<LineGroup> {
        if (plainLines.isEmpty()) return emptyList()
        val result = ArrayList<LineGroup>()
        var i = 0

        while (i < plainLines.size) {
            val firstClean = clean(plainLines[i])
            if (!isProseLine(firstClean) || endsWithTerminalPunctuation(firstClean)) {
                result.add(LineGroup(i, i, firstClean, listOf(firstClean.length.coerceAtLeast(1))))
                i++
                continue
            }

            var end = i
            val parts = ArrayList<String>(maxGroupLines)
            val weights = ArrayList<Int>(maxGroupLines)
            parts.add(firstClean)
            weights.add(firstClean.length.coerceAtLeast(1))

            while (end + 1 < plainLines.size && parts.size < maxGroupLines) {
                val prev = parts.last()
                val next = clean(plainLines[end + 1])
                if (!shouldMergeNext(prev, next)) break
                parts.add(next)
                weights.add(next.length.coerceAtLeast(1))
                end++
                if (endsWithTerminalPunctuation(next)) break
            }

            result.add(
                LineGroup(
                    startIndex = i,
                    endIndexInclusive = end,
                    mergedText = parts.joinToString(" "),
                    lineWeights = weights,
                ),
            )
            i = end + 1
        }
        return result
    }

    /**
     * Splits a translated fluent sentence across [lineWeights].size lines proportionally,
     * preferring Chinese/English punctuation or spaces near each target split offset.
     */
    fun splitTranslatedAcrossLines(translated: String, lineWeights: List<Int>): List<String> {
        val count = lineWeights.size
        if (count <= 1) return listOf(translated)
        val trimmed = translated.trim()
        if (trimmed.isEmpty()) return List(count) { "" }

        val totalWeight = lineWeights.sum().coerceAtLeast(1)
        val out = ArrayList<String>(count)
        var cursor = 0
        var remainingWeight = totalWeight

        for (lineIdx in 0 until count) {
            if (lineIdx == count - 1) {
                out.add(trimmed.substring(cursor).trim())
                break
            }
            val remainingTextLen = trimmed.length - cursor
            val remainingLines = count - lineIdx
            if (remainingTextLen <= remainingLines) {
                if (cursor < trimmed.length) {
                    out.add(trimmed.substring(cursor, cursor + 1))
                    cursor++
                } else {
                    out.add("")
                }
                remainingWeight = (remainingWeight - lineWeights[lineIdx]).coerceAtLeast(1)
                continue
            }

            val ratio = lineWeights[lineIdx].toDouble() / remainingWeight.toDouble()
            val idealLen = (remainingTextLen * ratio).toInt().coerceIn(1, remainingTextLen - (remainingLines - 1))
            val splitPos = findNaturalBreakPoint(trimmed, cursor, cursor + idealLen, trimmed.length - (remainingLines - 1))
            out.add(trimmed.substring(cursor, splitPos).trim())
            cursor = splitPos
            while (cursor < trimmed.length && trimmed[cursor] == ' ') cursor++
            remainingWeight = (remainingWeight - lineWeights[lineIdx]).coerceAtLeast(1)
        }

        while (out.size < count) out.add("")
        return out
    }

    private fun shouldMergeNext(prev: String, next: String): Boolean {
        if (!isProseLine(next)) return false
        if (endsWithTerminalPunctuation(prev)) return false

        val firstLetter = next.firstOrNull { Character.isLetter(it) } ?: return false
        if (Character.isLowerCase(firstLetter)) return true

        val lastWord = prev.substringAfterLast(' ').trim(',', ';', '"', '\'').lowercase()
        return lastWord in danglingTailWords
    }

    private fun isProseLine(clean: String): Boolean {
        if (clean.length < 4) return false
        if (containsCustomTexturePua(clean)) return false
        val normalized = FancyFontNormalizer.normalize(clean)
        if (separatorRegex.matches(normalized)) return false
        if (keyValueRowRegex.matches(normalized)) return false
        if (urlLikeRegex.containsMatchIn(normalized)) return false
        if (leaderboardRowRegex.matches(normalized)) return false
        // Skip ALL-CAPS button/header labels like "CLICK TO VIEW", "RIGHT CLICK", "ARCADE GAMES"
        val letters = normalized.filter { Character.isLetter(it) }
        if (letters.length < 3) return false
        val hasLower = letters.any { Character.isLowerCase(it) }
        val isAllAsciiLetters = letters.all { it.code < 128 }
        if (isAllAsciiLetters && !hasLower) return false
        return true
    }

    private fun containsCustomTexturePua(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (cp in 0xE000..0xF8FF || cp in 0xC0000..0x10FFFF) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun endsWithTerminalPunctuation(clean: String): Boolean {
        val last = clean.lastOrNull() ?: return true
        return last in terminalEndChars
    }

    private fun findNaturalBreakPoint(text: String, start: Int, ideal: Int, maxPos: Int): Int {
        val minPos = (start + 1).coerceAtMost(maxPos)
        val clampedIdeal = ideal.coerceIn(minPos, maxPos)
        val searchRadius = 6

        // Prefer breaking right AFTER Chinese/ASCII punctuation or spaces within searchRadius
        var bestPos = -1
        var bestDist = Int.MAX_VALUE
        val lo = (clampedIdeal - searchRadius).coerceAtLeast(minPos)
        val hi = (clampedIdeal + searchRadius).coerceAtMost(maxPos)

        for (pos in lo..hi) {
            val prevChar = text[pos - 1]
            val isGoodBreak = prevChar == '，' || prevChar == '、' || prevChar == '。' ||
                prevChar == '；' || prevChar == '！' || prevChar == '？' ||
                prevChar == ',' || prevChar == ';' || prevChar == ' '
            if (isGoodBreak) {
                val dist = kotlin.math.abs(pos - clampedIdeal)
                if (dist < bestDist) {
                    bestDist = dist
                    bestPos = pos
                }
            }
        }
        if (bestPos != -1) return bestPos

        // Avoid stranding closing punctuation at the very start of the next line
        if (clampedIdeal < maxPos && text[clampedIdeal] in setOf('，', '。', '！', '？', '、', '；', ',', '.', '!', '?')) {
            return (clampedIdeal + 1).coerceAtMost(maxPos)
        }
        return clampedIdeal
    }

    private fun clean(raw: String): String {
        return legacyFormattingRegex.replace(raw, "").trim()
    }
}
