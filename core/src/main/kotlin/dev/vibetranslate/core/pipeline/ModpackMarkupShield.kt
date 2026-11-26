package dev.vibetranslate.core.pipeline

/**
 * Shields third-party modpack rich-text markup codes (such as Patchouli `$(l:...)`, `$(item)`, `$(br2)`, `$()`
 * and FTB Quests `{image:...}` / `&a` formatting tokens) as immutable `§M0§..§Mn§` anchors before translation,
 * restoring them verbatim afterward so guidebook links, icons, and layout never break.
 */
object ModpackMarkupShield {

    data class ShieldedMarkup(
        val maskedText: String,
        val macros: List<String>,
    )

    // Matches Patchouli $(...) macros, FTB Quests {image:...} embeds, and ampersand formatting codes (&0..&f, &k..&r)
    private val MARKUP_TOKEN_REGEX = Regex(
        """\$\([^)\r\n]{0,96}\)|\{image:[^}\r\n]{1,120}\}|&[0-9a-fk-orA-FK-OR]""",
    )

    private val PLACEHOLDER_REGEX = Regex("""§M(\d+)§""")

    fun shield(rawText: String): ShieldedMarkup {
        if (rawText.isEmpty() || (!rawText.contains("$(") && !rawText.contains("{image:") && !rawText.contains('&'))) {
            return ShieldedMarkup(rawText, emptyList())
        }
        val macros = ArrayList<String>()
        val masked = MARKUP_TOKEN_REGEX.replace(rawText) { match ->
            val idx = macros.size
            macros.add(match.value)
            "§M${idx}§"
        }
        return ShieldedMarkup(masked, macros)
    }

    fun restore(translatedText: String, macros: List<String>): String {
        if (macros.isEmpty()) return translatedText
        return PLACEHOLDER_REGEX.replace(translatedText) { match ->
            val idx = match.groupValues[1].toIntOrNull()
            if (idx != null && idx in macros.indices) macros[idx] else match.value
        }
    }
}
