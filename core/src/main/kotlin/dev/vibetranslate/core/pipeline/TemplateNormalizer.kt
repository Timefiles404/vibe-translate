package dev.vibetranslate.core.pipeline

/**
 * System 0 Dynamic Template Normalizer:
 * Extracts volatile numbers/timers (e.g. "HP: 1420 / 2000" -> "HP: {0} / {1}")
 * while strictly leaving AST markers (⟦0⟧), player shields (§P0§), and legacy formatting (§a) untouched.
 */
object TemplateNormalizer {

    data class NormalizedTemplate(
        val template: String,
        val arguments: List<String>,
    )

    // Group 1 matches protected tokens that must NOT have their digits extracted;
    // Group 2 matches standalone numeric/timer values (including comma-formatted numbers, decimals, mm:ss,
    // and numbers directly followed by common short game units like `439ms`, `12s`, `50%`, `100HP`, `2.5k`).
    private val TOKEN_OR_NUMBER_REGEX = Regex(
        """(⟦\d+⟧|§[PCMG]\d+§|\{\d+\}|§[0-9a-fk-orxA-FK-ORX]|#[0-9a-fA-F]{6})|((?<![A-Za-z0-9_])\d{1,3}(?:,\d{3})+(?:\.\d+)?(?=(?:ms|s|m|h|d|k|M|B|HP|MP|XP|FE|RF|EU|tps|fps)?(?![A-Za-z0-9_]))|(?<![A-Za-z0-9_])\d+:\d{2}(?::\d{2})?(?![A-Za-z0-9_])|(?<![A-Za-z0-9_])\d+(?:\.\d+)?(?=(?:ms|s|m|h|d|k|M|B|HP|MP|XP|FE|RF|EU|tps|fps)?(?![A-Za-z0-9_])))""",
    )

    private val ARG_SLOT_REGEX = Regex("""\{(\d+)\}""")

    fun normalize(input: String): NormalizedTemplate {
        if (input.isEmpty()) return NormalizedTemplate(input, emptyList())
        val args = mutableListOf<String>()

        val normalized = TOKEN_OR_NUMBER_REGEX.replace(input) { match ->
            val protectedToken = match.groups[1]?.value
            if (protectedToken != null) {
                protectedToken
            } else {
                val numericLiteral = match.groups[2]!!.value
                val slotIndex = args.size
                args.add(numericLiteral)
                "{$slotIndex}"
            }
        }
        return NormalizedTemplate(normalized, args)
    }

    fun restore(translatedTemplate: String, arguments: List<String>): String {
        if (arguments.isEmpty()) return translatedTemplate
        return ARG_SLOT_REGEX.replace(translatedTemplate) { match ->
            val index = match.groupValues[1].toIntOrNull()
            if (index != null && index in arguments.indices) {
                arguments[index]
            } else {
                match.value
            }
        }
    }
}
