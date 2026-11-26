package dev.vibetranslate.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Canonical language utilities normalizing Minecraft locale codes (e.g. zh_cn, en_us)
 * and BCP-47 tags into consistent internal identifiers.
 */
object Languages {
    const val ZH_CN = "zh-CN"
    const val ZH_TW = "zh-TW"
    const val EN = "en"
    const val JA = "ja"
    const val KO = "ko"
    const val RU = "ru"
    const val ES = "es"
    const val FR = "fr"
    const val DE = "de"
    const val PT = "pt"
    const val UNKNOWN = "unknown"

    fun normalize(raw: String): String {
        val cleaned = raw.trim().replace('_', '-').lowercase()
        return when {
            cleaned.isEmpty() || cleaned == "und" || cleaned == "unknown" -> UNKNOWN
            cleaned == "zh" || cleaned.startsWith("zh-cn") || cleaned.startsWith("zh-hans") || cleaned.startsWith("zh-sg") -> ZH_CN
            cleaned.startsWith("zh-tw") || cleaned.startsWith("zh-hk") || cleaned.startsWith("zh-hant") || cleaned.startsWith("zh-mo") -> ZH_TW
            cleaned.startsWith("en") -> EN
            cleaned.startsWith("ja") -> JA
            cleaned.startsWith("ko") -> KO
            cleaned.startsWith("ru") -> RU
            cleaned.startsWith("es") -> ES
            cleaned.startsWith("fr") -> FR
            cleaned.startsWith("de") -> DE
            cleaned.startsWith("pt") -> PT
            else -> cleaned.substringBefore('-')
        }
    }

    fun isSameLanguageFamily(a: String, b: String): Boolean {
        val na = normalize(a)
        val nb = normalize(b)
        if (na == UNKNOWN || nb == UNKNOWN) return false
        return na == nb
    }
}

data class LanguageDetection(
    val language: String,
    val confidence: Double,
)

@Serializable
enum class OutboundPolicy {
    @SerialName("unset")
    UNSET,

    @SerialName("always")
    ALWAYS,

    @SerialName("contextual")
    CONTEXTUAL,

    @SerialName("never")
    NEVER,
}

@Serializable
enum class VibeTone {
    @SerialName("casual_gamer")
    CASUAL_GAMER,

    @SerialName("roleplay_lore")
    ROLEPLAY_LORE,

    @SerialName("polite_neutral")
    POLITE_NEUTRAL,
}

@Serializable
enum class BoundaryArchetype {
    @SerialName("vanilla_survival")
    VANILLA_SURVIVAL,

    @SerialName("tech_modpack")
    TECH_MODPACK,

    @SerialName("magic_rpg_lore")
    MAGIC_RPG_LORE,

    @SerialName("minigame_lobby")
    MINIGAME_LOBBY,
}

@Serializable
enum class TermCategory {
    @SerialName("natural_sentence")
    NATURAL_SENTENCE,

    @SerialName("translatable_game_term")
    TRANSLATABLE_GAME_TERM,

    @SerialName("proper_noun_keep")
    PROPER_NOUN_KEEP,

    @SerialName("ui_noise_or_code")
    UI_NOISE_OR_CODE,
}

enum class TextImportance {
    EPHEMERAL_HUD,
    CHAT,
    STANDARD_UI,
    HIGH_VALUE_LORE,
}
