package dev.vibetranslate.core.pipeline

/**
 * System 0 Fancy Unicode & Custom Minecraft Font Normalizer.
 *
 * Normalizes stylized Unicode alphabets and numerals widely used in Minecraft servers
 * (Hypixel, Wynncraft, Origin Realms, MCC Island, Cake Tower, ItemsAdder/Oraxen):
 * - Small Caps (`ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘꞯʀꜱᴛᴜᴠᴡxʏᴢ`)
 * - Unicode Mathematical Alphanumeric Symbols (`U+1D400..U+1D7FF`: Bold, Italic, Script, Fraktur, Double-Struck, Sans, Mono + 5 digit sets)
 * - Unicode Letterlike holes (`ℎ`, `ℬ`, `ℂ`, `ℍ`, `ℕ`, `ℙ`, `ℚ`, `ℝ`, `ℤ`, `ℓ`, etc.)
 * - Fullwidth Latin letters & digits (`Ａ-Ｚ`, `ａ-ｚ`, `０-９`)
 * - Superscript & Subscript digits, signs, and modifier letters (`⁰¹²³⁴⁵⁶⁷⁸⁹`, `₀₁₂₃₄₅₆₇₈₉`, `ᵃᵇᶜ...`)
 * - Enclosed / Circled / Squared alphanumerics (`⓪①-⑳`, `Ⓐ-Ⓩ`, `ⓐ-ⓩ`, `🄰-🅉`, `🅰-🆉`)
 * - Negative-space / pixel-shift PUA kerning control characters (`U+F801..U+F82F`, `U+C0000..U+10FFFF`)
 * - Wynncraft `banner/box` & `banner/pill` PUA-encoded alphanumeric badges (strictly scoped by font ID)
 *
 * Zero-allocation fast path: pure ASCII strings return the exact input reference in O(n).
 */
object FancyFontNormalizer {

    private val SMALL_CAPS_MAP: Map<Int, String> = mapOf(
        0x1D00 to "a", // ᴀ
        0x0299 to "b", // ʙ
        0x1D04 to "c", // ᴄ
        0x1D05 to "d", // ᴅ
        0x1D07 to "e", // ᴇ
        0xA730 to "f", // ꜰ
        0x0493 to "f", // ғ (commonly substituted for small-cap f)
        0x0262 to "g", // ɢ
        0x029C to "h", // ʜ
        0x026A to "i", // ɪ
        0x1D0A to "j", // ᴊ
        0x1D0B to "k", // ᴋ
        0x029F to "l", // ʟ
        0x1D0D to "m", // ᴍ
        0x0274 to "n", // ɴ
        0x1D0F to "o", // ᴏ
        0x1D18 to "p", // ᴘ
        0xA7AF to "q", // ꞯ
        0x01EB to "q", // ǫ
        0x0280 to "r", // ʀ
        0xA731 to "s", // ꜱ
        0x1D1B to "t", // ᴛ
        0x1D1C to "u", // ᴜ
        0x1D20 to "v", // ᴠ
        0x1D21 to "w", // ᴡ
        0x028F to "y", // ʏ
        0x1D22 to "z", // ᴢ
        // Additional small-cap/modifier variants used by Minecraft fancy text plugins
        0x1D01 to "ae", // ᴁ
        0x1D06 to "d",  // ᴆ
        0x1D0C to "l",  // ᴌ
        0x1D0E to "n",  // ᴎ
        0x1D10 to "o",  // ᴐ
        0x1D13 to "o",  // ᴓ
        0x1D14 to "oe", // ᴔ
        0x1D19 to "r",  // ᴙ
        0x1D1A to "r",  // ᴚ
        0x1D26 to "g",  // ᴦ
        0x1D28 to "p",  // ᴨ
        // Modifier superscript capitals & lowercase letters
        0x1D2C to "A", 0x1D2E to "B", 0x1D30 to "D", 0x1D31 to "E", 0x1D33 to "G",
        0x1D34 to "H", 0x1D35 to "I", 0x1D36 to "J", 0x1D37 to "K", 0x1D38 to "L",
        0x1D39 to "M", 0x1D3A to "N", 0x1D3C to "O", 0x1D3E to "P", 0x1D3F to "R",
        0x1D40 to "T", 0x1D41 to "U", 0x2C7D to "V", 0x1D42 to "W",
        0x1D43 to "a", 0x1D47 to "b", 0x1D9C to "c", 0x1D48 to "d", 0x1D49 to "e",
        0x1DA0 to "f", 0x1D4D to "g", 0x02B0 to "h", 0x2071 to "i", 0x02B2 to "j",
        0x1D4F to "k", 0x02E1 to "l", 0x1D50 to "m", 0x207F to "n", 0x1D52 to "o",
        0x1D56 to "p", 0x02B3 to "r", 0x02E2 to "s", 0x1D57 to "t", 0x1D58 to "u",
        0x1D5B to "v", 0x02B7 to "w", 0x02E3 to "x", 0x02B8 to "y", 0x1DBB to "z",
    )

    private val LETTERLIKE_HOLES: Map<Int, String> = mapOf(
        0x2102 to "C", // ℂ
        0x210A to "g", // ℊ
        0x210B to "H", // ℋ
        0x210C to "H", // ℌ
        0x210D to "H", // ℍ
        0x210E to "h", // ℎ
        0x2110 to "I", // ℐ
        0x2111 to "I", // ℑ
        0x2112 to "L", // ℒ
        0x2113 to "l", // ℓ
        0x2115 to "N", // ℕ
        0x2119 to "P", // ℙ
        0x211A to "Q", // ℚ
        0x211B to "R", // ℛ
        0x211C to "R", // ℜ
        0x211D to "R", // ℝ
        0x2124 to "Z", // ℤ
        0x2128 to "Z", // ℨ
        0x212C to "B", // ℬ
        0x212D to "C", // ℭ
        0x212F to "e", // ℯ
        0x2130 to "E", // ℰ
        0x2131 to "F", // ℱ
        0x2133 to "M", // ℳ
        0x2134 to "o", // ℴ
    )

    private val SUPERSCRIPT_SUBSCRIPT_MAP: Map<Int, String> = mapOf(
        0x2070 to "0", 0x00B9 to "1", 0x00B2 to "2", 0x00B3 to "3",
        0x2074 to "4", 0x2075 to "5", 0x2076 to "6", 0x2077 to "7",
        0x2078 to "8", 0x2079 to "9",
        0x207A to "+", 0x207B to "-", 0x207C to "=", 0x207D to "(", 0x207E to ")",
        0x2080 to "0", 0x2081 to "1", 0x2082 to "2", 0x2083 to "3",
        0x2084 to "4", 0x2085 to "5", 0x2086 to "6", 0x2087 to "7",
        0x2088 to "8", 0x2089 to "9",
        0x208A to "+", 0x208B to "-", 0x208C to "=", 0x208D to "(", 0x208E to ")",
    )

    /**
     * Normalizes fancy Unicode fonts, stylized numbers, and negative-space PUA control characters
     * into clean standard ASCII while leaving CJK, Kana, Hangul, Cyrillic, emojis, and protocol
     * markers (`⟦0⟧`, `§P0§`, `§C0§`, `{0}`) completely intact.
     */
    fun normalize(input: String): String {
        if (input.isEmpty()) return input

        // Zero-allocation fast path for pure ASCII text
        var needsWork = false
        for (i in 0 until input.length) {
            if (input[i].code >= 0x80) {
                needsWork = true
                break
            }
        }
        if (!needsWork) return input

        val sb = StringBuilder(input.length)
        var changed = false
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            i += charCount

            // Strip Minecraft negative-space / pixel-shift PUA kerning control chars
            // (e.g. AmberWat Negative Space Font U+F801..U+F82F, Wynncraft U+DAFF U+DFFF = U+CFFFF, Supp PUA U+F0000..U+10FFFF)
            if (isNegativeSpaceControl(cp)) {
                changed = true
                continue
            }

            val mapped = mapFancyCodePoint(cp)
            if (mapped != null) {
                sb.append(mapped)
                changed = true
            } else if (charCount == 1) {
                sb.append(cp.toChar())
            } else {
                sb.appendCodePoint(cp)
            }
        }
        return if (changed) sb.toString() else input
    }

    /**
     * Decodes server-specific PUA alphanumeric badges (such as Wynncraft's `banner/box` & `banner/pill`
     * bitmap fonts) strictly when [fontId] identifies a known PUA alphanumeric font.
     * Unrelated custom icon fonts (e.g. `minecraft:default` item/coin icons) are never modified.
     */
    fun decodeFontSpecificPua(text: String, fontId: String?): String {
        if (text.isEmpty() || fontId.isNullOrBlank()) return text
        val lowerFont = fontId.lowercase()
        val isWynncraftBanner =
            lowerFont.contains("banner/box") ||
                lowerFont.contains("banner/pill") ||
                lowerFont.contains("wynn") && (lowerFont.contains("box") || lowerFont.contains("pill") || lowerFont.contains("banner"))
        if (!isWynncraftBanner) return text

        var changed = false
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            i += charCount

            if (isNegativeSpaceControl(cp)) {
                changed = true
                continue
            }

            val decoded: Char? = when (cp) {
                0xE020, 0xE021 -> ' '
                0xE02E -> '.'
                0xE02D -> '-'
                0xE02B -> '+'
                0xE025 -> '%'
                in 0xE030..0xE039 -> ('0'.code + (cp - 0xE030)).toChar()
                in 0xE040..0xE059 -> ('A'.code + (cp - 0xE040)).toChar()
                in 0xE060..0xE069 -> ('0'.code + (cp - 0xE060)).toChar()
                in 0xE070..0xE089 -> ('A'.code + (cp - 0xE070)).toChar()
                else -> null
            }

            if (decoded != null) {
                sb.append(decoded)
                changed = true
            } else if (cp in 0xE000..0xE0FF) {
                // Skip Wynncraft banner cap/border glyphs inside pill/box runs
                changed = true
            } else if (charCount == 1) {
                sb.append(cp.toChar())
            } else {
                sb.appendCodePoint(cp)
            }
        }
        return if (changed) sb.toString() else text
    }

    /**
     * Returns true if [text] contains at least one translatable letter (including surrogate-pair
     * Mathematical Alphanumerics and Small Caps), properly ignoring PUA icon code points.
     */
    fun containsTranslatableLetter(text: String): Boolean = countTranslatableLetters(text, stopAt = 1) >= 1

    /**
     * Counts translatable letters across Unicode code points (after fancy-font recognition),
     * short-circuiting once [stopAt] is reached.
     */
    fun countTranslatableLetters(text: String, stopAt: Int = Int.MAX_VALUE): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)

            if (cp in 0xE000..0xF8FF || isNegativeSpaceControl(cp)) continue

            val mapped = if (cp >= 0x80) mapFancyCodePoint(cp) else null
            if (mapped != null) {
                for (ch in mapped) {
                    if (ch.isLetter()) {
                        count++
                        if (count >= stopAt) return count
                    }
                }
            } else if (Character.isLetter(cp)) {
                count++
                if (count >= stopAt) return count
            }
        }
        return count
    }

    /**
     * Returns true if [text] contains non-ASCII letters (CJK, Kana, Hangul, Cyrillic, Arabic, etc.)
     * that custom ASCII-only resource pack bitmap fonts typically lack glyphs for.
     */
    fun containsNonAsciiLetters(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp >= 0x00C0 && cp !in 0xE000..0xF8FF && Character.isLetter(cp)) {
                return true
            }
        }
        return false
    }

    fun isNegativeSpaceControl(cp: Int): Boolean {
        return cp in 0xF801..0xF82F ||
            cp in 0xC0000..0x10FFFF
    }

    fun isCustomTexturePua(cp: Int): Boolean {
        return cp in 0xE000..0xF8FF || cp in 0xC0000..0x10FFFF
    }

    /**
     * Identifies pure resource-pack spacing/offset fonts (e.g. `space:default`, `wynn:space`,
     * `minecraft:space`, `negative_spaces`) whose glyphs only advance/rewind the horizontal cursor
     * and must NEVER be classified as translatable text even when mapped to ASCII characters.
     */
    fun isSpacingOrOffsetFontId(fontId: String?): Boolean {
        if (fontId.isNullOrBlank()) return false
        val lower = fontId.lowercase()
        val path = lower.substringAfter(':', lower)
        val ns = lower.substringBefore(':', "")
        return ns == "space" ||
            ns == "spaces" ||
            path == "space" ||
            path == "spaces" ||
            path.startsWith("space/") ||
            path.endsWith("/space") ||
            path.contains("negative_space") ||
            path.contains("negativespace") ||
            path.contains("pixel_shift") ||
            path.contains("kerning")
    }

    private fun mapFancyCodePoint(cp: Int): String? {
        SMALL_CAPS_MAP[cp]?.let { return it }
        LETTERLIKE_HOLES[cp]?.let { return it }
        SUPERSCRIPT_SUBSCRIPT_MAP[cp]?.let { return it }

        // Mathematical Alphanumeric Symbols (U+1D400..U+1D6A3): 13 consecutive 52-letter blocks (A-Z, a-z)
        if (cp in 0x1D400..0x1D6A3) {
            val offset = (cp - 0x1D400) % 52
            val ch = if (offset < 26) ('A'.code + offset).toChar() else ('a'.code + (offset - 26)).toChar()
            return ch.toString()
        }

        // Mathematical Digits (U+1D7CE..U+1D7FF): 5 consecutive 10-digit blocks (Bold, Double-Struck, Sans, Sans-Bold, Mono)
        if (cp in 0x1D7CE..0x1D7FF) {
            val digit = (cp - 0x1D7CE) % 10
            return ('0'.code + digit).toChar().toString()
        }

        // Fullwidth Latin letters & digits (keep CJK punctuation untouched!)
        when (cp) {
            in 0xFF10..0xFF19 -> return ('0'.code + (cp - 0xFF10)).toChar().toString()
            in 0xFF21..0xFF3A -> return ('A'.code + (cp - 0xFF21)).toChar().toString()
            in 0xFF41..0xFF5A -> return ('a'.code + (cp - 0xFF41)).toChar().toString()
            0xFF05 -> return "%" // ％
            0xFF0B -> return "+" // ＋
            0xFF0D -> return "-" // －
        }

        // Enclosed / Circled / Squared numbers & letters
        return when (cp) {
            0x24EA -> "0" // ⓪
            in 0x2460..0x2473 -> (cp - 0x2460 + 1).toString() // ①..⑳
            in 0x2776..0x277F -> (cp - 0x2776 + 1).toString() // ❶..❿
            in 0x2780..0x2789 -> (cp - 0x2780 + 1).toString() // ➀..➉
            in 0x278A..0x2793 -> (cp - 0x278A + 1).toString() // ➊..➓
            in 0x24B6..0x24CF -> ('A'.code + (cp - 0x24B6)).toChar().toString() // Ⓐ..Ⓩ
            in 0x24D0..0x24E9 -> ('a'.code + (cp - 0x24D0)).toChar().toString() // ⓐ..ⓩ
            in 0x1F130..0x1F149 -> ('A'.code + (cp - 0x1F130)).toChar().toString() // 🄰..🅉
            in 0x1F150..0x1F169 -> ('A'.code + (cp - 0x1F150)).toChar().toString() // 🅐..🅩
            in 0x1F170..0x1F189 -> ('A'.code + (cp - 0x1F170)).toChar().toString() // 🅰..🆉
            else -> null
        }
    }
}
