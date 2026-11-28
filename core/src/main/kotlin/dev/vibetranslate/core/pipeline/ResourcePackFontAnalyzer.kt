package dev.vibetranslate.core.pipeline

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Pure-Kotlin Minecraft Resource Pack font JSON analyzer (`assets/<ns>/font/<path>.json`).
 *
 * Parses `providers` (`space`, `bitmap`, `reference`, `ttf`, `unihex`) across the full font stack
 * (from vanilla pack up to highest-priority server resource pack), providing 100% ground truth on:
 * - Resource-pack spacing glyphs (`type="space"`) and their signed pixel advances — strictly excluding
 *   standard whitespace (`' '`, `\t`, `\n`, `\r`) so normal sentences are NEVER split at every word!
 * - Resource-pack sprite/icon glyphs (`type="bitmap"`) — strictly excluding standard printable ASCII,
 *   `§` (`U+00A7`), and real text alphabets (summed across the ENTIRE font, not per single provider!)
 *   so custom text fonts split across multiple bitmaps are NEVER misclassified as icon fonts!
 * - Vertical `ascent` offset detection (`hasAbnormalAscentOnText`) on text fonts.
 * - Invisible metadata fonts (`minecraft:invisible`, zero-height providers).
 * - Exact greedy pixel-shift encoder (`encodePixelShift`) for multi-column table alignment.
 */
object ResourcePackFontAnalyzer {

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private const val NORMAL_ASCENT_MIN = 4
    private const val NORMAL_ASCENT_MAX = 11

    private data class RawBitmapProvider(
        val file: String,
        val height: Int,
        val ascent: Int,
        val codePoints: List<Int>,
        val asciiLetterCount: Int,
    )

    data class ParsedFontProfile(
        val fontId: String,
        val spaceAdvances: Map<Int, Int>,
        val advanceToSpaceCodePoint: Map<Int, Int>,
        val iconCodePoints: Set<Int>,
        val textBitmapCodePoints: Set<Int>,
        val hasAbnormalAscentOnText: Boolean,
        val isInvisibleFont: Boolean,
        val supportsCjk: Boolean,
        val minTextAscent: Int?,
        val maxTextAscent: Int?,
    ) {
        val isPureIconOrSpaceFont: Boolean
            get() = !supportsCjk &&
                textBitmapCodePoints.isEmpty() &&
                (iconCodePoints.isNotEmpty() || spaceAdvances.isNotEmpty() || isInvisibleFont)

        fun isProtectedCodePoint(cp: Int): Boolean {
            if (isNeverProtectedTextChar(cp)) return false
            if (isInvisibleFont) return true
            if (cp in spaceAdvances) return true
            if (cp in iconCodePoints) return true
            return false
        }

        fun isSpaceCodePoint(cp: Int): Boolean {
            if (isNeverProtectedTextChar(cp)) return false
            return cp in spaceAdvances
        }

        fun spaceAdvanceOf(cp: Int): Int? = spaceAdvances[cp]

        /**
         * Encodes a signed pixel shift [deltaPx] using this font's own `space` codepoints via greedy
         * largest-magnitude decomposition. Returns `null` if [deltaPx] == 0 or cannot be represented
         * cleanly within [maxGlyphs] characters.
         */
        fun encodePixelShift(deltaPx: Int, maxGlyphs: Int = 8): String? {
            if (deltaPx == 0 || advanceToSpaceCodePoint.isEmpty()) return null
            advanceToSpaceCodePoint[deltaPx]?.let { cp ->
                return String(Character.toChars(cp))
            }

            val candidates = if (deltaPx > 0) {
                advanceToSpaceCodePoint.entries.filter { it.key > 0 }.sortedByDescending { it.key }
            } else {
                advanceToSpaceCodePoint.entries.filter { it.key < 0 }.sortedBy { it.key }
            }
            if (candidates.isEmpty()) return null

            var remaining = deltaPx
            val sb = StringBuilder()
            var count = 0
            for ((adv, cp) in candidates) {
                while (count < maxGlyphs &&
                    ((deltaPx > 0 && remaining >= adv) || (deltaPx < 0 && remaining <= adv))
                ) {
                    sb.appendCodePoint(cp)
                    remaining -= adv
                    count++
                }
                if (remaining == 0 || count >= maxGlyphs) break
            }
            return if (sb.isNotEmpty() && abs(remaining) <= 1) sb.toString() else null
        }
    }

    /**
     * Analyzes one font definition stack (ordered lowest-priority vanilla -> highest-priority server pack),
     * recursively resolving `"type": "reference"` providers via [referenceLoader].
     */
    fun analyzeFontStack(
        fontId: String,
        jsonDocuments: List<String>,
        referenceLoader: (refId: String) -> List<String> = { emptyList() },
        maxDepth: Int = 6,
    ): ParsedFontProfile {
        val rawSpaceAdvances = HashMap<Int, Int>()
        val rawBitmaps = ArrayList<RawBitmapProvider>()
        val visitedRefs = HashSet<String>()
        val normalizedId = normalizeFontId(fontId)
        visitedRefs.add(normalizedId)

        var sawVisibleNonBitmap = false
        var sawInvisibleProvider = false
        var supportsCjk = false

        val lowerFontId = normalizedId.lowercase()
        if (lowerFontId.contains("invisible") || lowerFontId.contains("hidden")) {
            sawInvisibleProvider = true
        }
        if (lowerFontId == "minecraft:default" || lowerFontId == "minecraft:uniform") {
            supportsCjk = true
        }

        fun collectProviders(docs: List<String>, depth: Int) {
            if (depth > maxDepth) return
            for (rawJson in docs) {
                val root = runCatching { lenientJson.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: continue
                val providers = root["providers"] as? JsonArray ?: continue
                for (elem in providers) {
                    val obj = elem as? JsonObject ?: continue
                    val type = obj["type"]?.jsonPrimitive?.content?.lowercase() ?: continue
                    when (type) {
                        "space" -> {
                            val advancesObj = obj["advances"] as? JsonObject ?: continue
                            for ((key, value) in advancesObj) {
                                if (key.isEmpty()) continue
                                val cp = key.codePointAt(0)
                                val adv = (value as? JsonPrimitive)?.doubleOrNull?.roundToInt() ?: continue
                                rawSpaceAdvances[cp] = adv
                            }
                        }

                        "unihex", "ttf" -> {
                            supportsCjk = true
                            sawVisibleNonBitmap = true
                        }

                        "reference" -> {
                            val refRaw = obj["id"]?.jsonPrimitive?.content ?: continue
                            val refId = normalizeFontId(refRaw)
                            val lowerRef = refId.lowercase()
                            if (lowerRef.contains("unifont") || lowerRef == "minecraft:include/default" || lowerRef == "minecraft:default") {
                                supportsCjk = true
                            }
                            if (visitedRefs.add(refId)) {
                                collectProviders(referenceLoader(refId), depth + 1)
                            }
                        }

                        "bitmap" -> {
                            val file = obj["file"]?.jsonPrimitive?.content?.lowercase().orEmpty()
                            val height = (obj["height"] as? JsonPrimitive)?.intOrNull ?: 8
                            val ascent = (obj["ascent"] as? JsonPrimitive)?.intOrNull ?: 7
                            val charsArr = obj["chars"] as? JsonArray ?: continue

                            if (height <= 1 || ascent < -2000 || file.contains("invisible") || file.contains("blank") || file.contains("empty")) {
                                sawInvisibleProvider = true
                            }

                            val cps = ArrayList<Int>()
                            var asciiLetters = 0
                            for (rowElem in charsArr) {
                                val row = (rowElem as? JsonPrimitive)?.content ?: continue
                                var i = 0
                                while (i < row.length) {
                                    val cp = row.codePointAt(i)
                                    i += Character.charCount(cp)
                                    if (cp == 0) continue
                                    cps.add(cp)
                                    if (cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code) {
                                        asciiLetters++
                                    }
                                }
                            }
                            if (cps.isNotEmpty()) {
                                rawBitmaps.add(RawBitmapProvider(file, height, ascent, cps, asciiLetters))
                            }
                        }
                    }
                }
            }
        }

        collectProviders(jsonDocuments, depth = 0)

        // Whole-font classification: sum distinct ASCII letters across ALL visible bitmap providers first!
        val distinctAsciiLetters = HashSet<Int>()
        var sawVisibleBitmap = false
        for (bm in rawBitmaps) {
            val isHiddenBm = bm.height <= 1 || bm.ascent < -2000 || bm.file.contains("invisible") || bm.file.contains("blank")
            if (!isHiddenBm) {
                sawVisibleBitmap = true
                for (cp in bm.codePoints) {
                    if (cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code) {
                        distinctAsciiLetters.add(cp)
                    }
                }
            }
        }

        val isInvisible = (sawInvisibleProvider && !sawVisibleBitmap && !sawVisibleNonBitmap) ||
            lowerFontId.endsWith(":invisible") ||
            lowerFontId.endsWith("/invisible")

        // A real Latin text alphabet covers at least ~24 distinct ASCII letters (26 upper or 26 lower);
        // icon sprite sheets mapped to ASCII letters (e.g. 12 profession icons `A..L`) stay < 24 and
        // are properly classified as pure icon fonts so letters like `E`/`F`/`G` never leak into text!
        val fontHasTextAlphabet = !isInvisible && (supportsCjk || distinctAsciiLetters.size >= 24)

        val iconCodePoints = HashSet<Int>()
        val textBitmapCodePoints = HashSet<Int>()
        var minTextAscent: Int? = null
        var maxTextAscent: Int? = null
        var hasAbnormalAscentOnText = false

        for (bm in rawBitmaps) {
            val isHiddenBm = bm.height <= 1 || bm.ascent < -2000 || bm.file.contains("invisible") || bm.file.contains("blank")
            if (isHiddenBm) continue

            val providerHasLetters = bm.asciiLetterCount > 0
            if (fontHasTextAlphabet && providerHasLetters) {
                if (minTextAscent == null || bm.ascent < minTextAscent) minTextAscent = bm.ascent
                if (maxTextAscent == null || bm.ascent > maxTextAscent) maxTextAscent = bm.ascent
                if (bm.ascent !in NORMAL_ASCENT_MIN..NORMAL_ASCENT_MAX) {
                    hasAbnormalAscentOnText = true
                }
                for (cp in bm.codePoints) {
                    if (isNeverProtectedTextChar(cp)) continue
                    if (FancyFontNormalizer.isCustomTexturePua(cp)) {
                        iconCodePoints.add(cp)
                    } else {
                        textBitmapCodePoints.add(cp)
                    }
                }
            } else {
                // Non-alphabet bitmap provider (icon sprites, pills, UI frames, or non-Latin punctuation sheet)
                for (cp in bm.codePoints) {
                    if (isNeverProtectedTextChar(cp)) continue
                    if (FancyFontNormalizer.isCustomTexturePua(cp)) {
                        iconCodePoints.add(cp)
                    } else if (!fontHasTextAlphabet && !supportsCjk) {
                        // In a pure icon font (fewer than 24 ASCII letters and no CJK), ALL mapped bitmap glyphs
                        // — including single-letter icon sheets like A..L profession sprites — are icons!
                        iconCodePoints.add(cp)
                    }
                }
            }
        }

        // Filter spaceAdvances: NEVER treat ordinary whitespace (' ', \t, \n, \r) as protected layout tokens!
        val protectedSpaces = HashMap<Int, Int>()
        val reverseSpaces = HashMap<Int, Int>()
        for ((cp, adv) in rawSpaceAdvances) {
            if (isNeverProtectedTextChar(cp)) continue
            val isLayoutSpace = !fontHasTextAlphabet ||
                adv < 0 ||
                adv >= 8 ||
                FancyFontNormalizer.isCustomTexturePua(cp) ||
                Character.getType(cp) == Character.FORMAT.toInt()
            if (isLayoutSpace) {
                protectedSpaces[cp] = adv
                if (adv != 0 && cp !in reverseSpaces.values) {
                    reverseSpaces.putIfAbsent(adv, cp)
                }
            }
        }

        return ParsedFontProfile(
            fontId = normalizedId,
            spaceAdvances = protectedSpaces,
            advanceToSpaceCodePoint = reverseSpaces,
            iconCodePoints = iconCodePoints,
            textBitmapCodePoints = textBitmapCodePoints,
            hasAbnormalAscentOnText = hasAbnormalAscentOnText,
            isInvisibleFont = isInvisible,
            supportsCjk = supportsCjk,
            minTextAscent = minTextAscent,
            maxTextAscent = maxTextAscent,
        )
    }

    fun normalizeFontId(raw: String): String {
        val trimmed = raw.trim()
        return if (':' in trimmed) trimmed else "minecraft:$trimmed"
    }

    /**
     * Standard whitespace (`' '`, `\t`, `\n`, `\r`) and Minecraft's legacy section sign (`§`, `U+00A7`)
     * must NEVER be isolated into protected `ImmutableAtom`s by font analysis, otherwise vanilla
     * `minecraft:include/space` and `nonlatin_european.png` would shatter every English sentence at
     * every space and split `§` away from color digits!
     */
    private fun isNeverProtectedTextChar(cp: Int): Boolean {
        return cp == ' '.code ||
            cp == '\t'.code ||
            cp == '\n'.code ||
            cp == '\r'.code ||
            cp == '§'.code ||
            cp == 0x200C // ZWNJ in vanilla include/space
    }
}
