package dev.vibetranslate.core.vibe

import dev.vibetranslate.core.model.LanguageDetection
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.pipeline.FancyFontNormalizer
import kotlin.math.min

/**
 * System 0 sub-millisecond offline language detector combining:
 * 1. Unicode script distribution (Han Simplified/Traditional, Hiragana/Katakana, Hangul, Cyrillic)
 * 2. Chinese Pinyin/gamer slang & kaomoji recognition
 * 3. Character 3-gram + stopword scoring across English, Spanish, French, German, and Portuguese
 */
object FastLanguageDetector {

    private val TRADITIONAL_MARKERS: Set<Char> = (
        "們個這為會來對開關點體國劍龍護擊傷害裝備寶石傳送門任務選擇設" +
            "備等級屬性發動時間後臺連線錯誤請確認伺服器與網際網路狀態鐵鑽礦"
        ).toSet()

    private val SIMPLIFIED_MARKERS: Set<Char> = (
        "们个这为会来对开关点体国剑龙护击伤害装备宝石传送门任务选择设" +
            "备等级属性发动时间后台连接错误请确认服务器与互联网状态铁钻矿"
        ).toSet()

    // Universal kaomoji / abbreviations that should not trigger false foreign-language detection
    private val NEUTRAL_SLANG_OR_KAOMOJI: Set<String> = setOf(
        "gg", "glhf", "wp", "afk", "brb", "lol", "lmao", "xd", "ty", "thx", "np", "rip",
        "qaq", "qwq", "awa", "ovo", "tat", "orz", "o/", "\\o",
    )

    private val ZH_PINYIN_SLANG: Set<String> = setOf(
        "yyds", "xswl", "awsl", "woc", "nb", "wc", "666", "233", "2333", "hhh", "hhhh",
    )

    private val EN_WORDS: Set<String> = setOf(
        "the", "and", "for", "you", "with", "that", "this", "from", "have", "are",
        "not", "your", "can", "will", "all", "has", "was", "one", "out", "into",
        "sword", "damage", "health", "mana", "level", "click", "press", "craft",
        "player", "server", "world", "block", "item", "chest", "stone", "iron",
        "anyone", "going", "need", "more", "spawn", "ender", "dragon", "diamond",
        "pickaxe", "shovel", "helmet", "armor", "potion", "enchanted", "victory",
    )

    private val ES_WORDS: Set<String> = setOf(
        "que", "los", "las", "del", "por", "con", "para", "una", "como", "pero", "espada", "jugador", "mundo", "hola",
    )

    private val FR_WORDS: Set<String> = setOf(
        "les", "des", "est", "dans", "pour", "une", "sur", "pas", "plus", "avec", "monde", "joueur", "bonjour", "épée",
    )

    private val DE_WORDS: Set<String> = setOf(
        "der", "die", "das", "und", "nicht", "mit", "ein", "eine", "auf", "ist", "schwert", "spieler", "welt", "rüstung",
    )

    private val PT_WORDS: Set<String> = setOf(
        "não", "para", "com", "uma", "dos", "das", "você", "está", "espada", "jogador", "mundo",
    )

    private val EN_TRIGRAMS: Set<String> = setOf(
        "the", "and", "ing", "ion", "tio", "ent", "ati", "for", "her", "ter", "hat", "tha", "ere", "ate", "his", "con",
    )
    private val ES_TRIGRAMS: Set<String> = setOf(
        "que", "de ", "os ", "as ", "ión", "ado", "nte", "est", "par", "con", "del", "los", "las",
    )
    private val FR_TRIGRAMS: Set<String> = setOf(
        "les", "des", "ent", "ion", "que", "ait", "est", "ous", "ais", "our", "men", "eur",
    )
    private val DE_TRIGRAMS: Set<String> = setOf(
        "ein", "ich", "nde", "die", "der", "ung", "sch", "cht", "den", "gen", "ten", "ver",
    )

    private val PLACEHOLDER_CLEAN_REGEX = Regex("""⟦\d+⟧|\{\d+\}|§[PCMG]\d+§|§[0-9a-fk-orxA-FK-ORX]""")
    private val WORD_SPLIT_REGEX = Regex("""[^a-zA-ZÀ-ÿ0-9]+""")

    fun detect(rawText: String): LanguageDetection {
        val text = FancyFontNormalizer.normalize(PLACEHOLDER_CLEAN_REGEX.replace(rawText, " ")).trim()
        if (text.isEmpty()) return LanguageDetection(Languages.UNKNOWN, 0.0)

        val lowerSingle = text.lowercase()
        if (lowerSingle in NEUTRAL_SLANG_OR_KAOMOJI) {
            return LanguageDetection(Languages.UNKNOWN, 0.95)
        }
        if (lowerSingle in ZH_PINYIN_SLANG) {
            return LanguageDetection(Languages.ZH_CN, 0.80)
        }

        var hanCount = 0
        var kanaCount = 0
        var hangulCount = 0
        var cyrillicCount = 0
        var latinCount = 0
        var tradHits = 0
        var simpHits = 0

        for (ch in text) {
            val code = ch.code
            when {
                code in 0x3040..0x30FF || code in 0x31F0..0x31FF -> kanaCount++
                code in 0xAC00..0xD7AF || code in 0x1100..0x11FF || code in 0x3130..0x318F -> hangulCount++
                code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF -> {
                    hanCount++
                    if (ch in TRADITIONAL_MARKERS) tradHits++
                    if (ch in SIMPLIFIED_MARKERS) simpHits++
                }
                code in 0x0400..0x04FF -> cyrillicCount++
                ch in 'A'..'Z' || ch in 'a'..'z' || code in 0x00C0..0x024F -> latinCount++
            }
        }

        val totalLetters = hanCount + kanaCount + hangulCount + cyrillicCount + latinCount
        if (totalLetters == 0) return LanguageDetection(Languages.UNKNOWN, 0.0)

        if (kanaCount > 0 && (kanaCount + hanCount).toDouble() / totalLetters >= 0.35) {
            val conf = min(0.99, 0.75 + kanaCount * 0.06)
            return LanguageDetection(Languages.JA, conf)
        }

        if (hangulCount > 0 && hangulCount.toDouble() / totalLetters >= 0.40) {
            val conf = min(0.99, 0.78 + hangulCount * 0.05)
            return LanguageDetection(Languages.KO, conf)
        }

        if (hanCount > 0 && hanCount.toDouble() / totalLetters >= 0.30) {
            val conf = min(0.98, 0.72 + hanCount * 0.05)
            val variant = if (tradHits > simpHits) Languages.ZH_TW else Languages.ZH_CN
            return LanguageDetection(variant, conf)
        }

        if (cyrillicCount > 0 && cyrillicCount.toDouble() / totalLetters >= 0.45) {
            val conf = min(0.98, 0.75 + cyrillicCount * 0.04)
            return LanguageDetection(Languages.RU, conf)
        }

        if (latinCount > 0) {
            return classifyLatinWithTrigrams(text, latinCount)
        }

        return LanguageDetection(Languages.UNKNOWN, 0.0)
    }

    private fun classifyLatinWithTrigrams(text: String, latinCount: Int): LanguageDetection {
        val lower = text.lowercase()
        val tokens = lower.split(WORD_SPLIT_REGEX).filter { it.length >= 2 }
        if (tokens.isEmpty()) {
            return LanguageDetection(Languages.UNKNOWN, 0.2)
        }
        if (tokens.all { it in NEUTRAL_SLANG_OR_KAOMOJI }) {
            return LanguageDetection(Languages.UNKNOWN, 0.90)
        }

        var enScore = 0.0
        var esScore = 0.0
        var frScore = 0.0
        var deScore = 0.0
        var ptScore = 0.0

        for (token in tokens) {
            if (token in EN_WORDS) enScore += 1.6
            if (token in ES_WORDS) esScore += 1.9
            if (token in FR_WORDS) frScore += 1.9
            if (token in DE_WORDS) deScore += 1.9
            if (token in PT_WORDS) ptScore += 2.0

            if (token.endsWith("ing") || token.endsWith("tion") || token.endsWith("ness")) enScore += 0.9
            if (token.contains('ñ') || token.endsWith("ción")) esScore += 2.2
            if (token.contains('ç') || token.contains('œ') || token.endsWith("eux")) frScore += 2.1
            if (token.contains('ß') || token.contains('ä') || token.contains('ö') || token.contains('ü')) deScore += 2.2
            if (token.contains('ã') || token.contains('õ') || token.endsWith("ção")) ptScore += 2.4
        }

        // Character 3-gram scoring for short multi-character runs
        if (lower.length >= 4) {
            for (idx in 0..lower.length - 3) {
                val tri = lower.substring(idx, idx + 3)
                if (tri in EN_TRIGRAMS) enScore += 0.35
                if (tri in ES_TRIGRAMS) esScore += 0.40
                if (tri in FR_TRIGRAMS) frScore += 0.40
                if (tri in DE_TRIGRAMS) deScore += 0.45
            }
        }

        val asciiOnly = text.all { it.code < 128 }
        if (asciiOnly && latinCount >= 3) {
            enScore += 0.85 + min(1.4, tokens.size * 0.22)
        }

        val candidates = listOf(
            Languages.EN to enScore,
            Languages.ES to esScore,
            Languages.FR to frScore,
            Languages.DE to deScore,
            Languages.PT to ptScore,
        )
        val best = candidates.maxBy { it.second }
        if (best.second <= 0.4) {
            return LanguageDetection(Languages.UNKNOWN, 0.3)
        }
        val confidence = min(0.97, 0.54 + best.second * 0.11)
        return LanguageDetection(best.first, confidence)
    }
}
