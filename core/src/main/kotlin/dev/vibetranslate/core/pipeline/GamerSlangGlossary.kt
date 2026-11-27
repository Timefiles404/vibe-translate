package dev.vibetranslate.core.pipeline

import dev.vibetranslate.core.model.Languages

/**
 * Two-Layer Hybrid Gamer Slang & Minecraft Terminology Engine:
 *
 * **Layer 1 — Safe Unambiguous Abbreviation Expansion (`expandUnambiguousAbbreviations`)**:
 * Expands high-certainty English internet/chat abbreviations (`yk -> you know`, `ty -> thank you`,
 * `tf -> what the heck`, `wdym -> what do you mean`, `brb -> be right back`, etc.) BEFORE remote
 * translation. Because expansion stays in the source language, it improves translation fluency across
 * **ALL target languages** (zh/ja/ko/ru/es...) and **ALL providers** (including prompt-less Edge/Google/MyMemory).
 *
 * **Layer 2 — Contextual Disambiguation + MC Terminology Glossary (`matchHints`)**:
 * Ambiguous abbreviations (`uk`, `br`, `op`, `dc`, `cap`, `bet`, `alt`, `mod`, `cd`) are NEVER blindly
 * string-replaced (preventing `"UK server"` from turning into `"you know server"`). Instead, concise
 * disambiguation hints and MC game terminology (`BedWars`, `Nether`, `Relic`, `Delver`, etc.) are
 * injected into LLM System Prompts (Bilibili Index-Translate 9B/2B, OpenRouter :free).
 */
object GamerSlangGlossary {

    private data class GlossaryRule(
        val key: String,
        val regex: Regex,
        val target: String,
    )

    private val PROTECTED_TOKEN_REGEX = Regex("""⟦\d+⟧|§[PCMG]\d+§|\{\d+\}|§[0-9a-fk-orxA-FK-ORX]""")

    /**
     * Layer 1: Unambiguous English chat abbreviations safe to expand in-place before sending to any translator.
     */
    private val UNAMBIGUOUS_EN_EXPANSIONS: LinkedHashMap<String, String> = linkedMapOf(
        "yk" to "you know",
        "ykwim" to "you know what I mean",
        "ty" to "thank you",
        "tyty" to "thank you very much",
        "tysm" to "thank you so much",
        "tyvm" to "thank you very much",
        "thx" to "thanks",
        "tnx" to "thanks",
        "yw" to "you're welcome",
        "np" to "no problem",
        "wb" to "welcome back",
        "wbb" to "welcome back",
        "wbbb" to "welcome back",
        "wbbbb" to "welcome back",
        "brb" to "be right back",
        "gtg" to "got to go",
        "g2g" to "got to go",
        "ttyl" to "talk to you later",
        "omw" to "on my way",
        "lmk" to "let me know",
        "hmu" to "hit me up",
        "idk" to "I don't know",
        "idc" to "I don't care",
        "idgaf" to "I don't care at all",
        "nvm" to "never mind",
        "tbh" to "to be honest",
        "ngl" to "not gonna lie",
        "imo" to "in my opinion",
        "imho" to "in my humble opinion",
        "btw" to "by the way",
        "fyi" to "for your information",
        "wdym" to "what do you mean",
        "wyd" to "what are you doing",
        "wya" to "where are you at",
        "smh" to "shaking my head",
        "ikr" to "I know right",
        "ik" to "I know",
        "ic" to "I see",
        "sry" to "sorry",
        "pls" to "please",
        "plz" to "please",
        "rn" to "right now",
        "fr" to "for real",
        "frfr" to "for real",
        "fs" to "for sure",
        "jk" to "just kidding",
        "irl" to "in real life",
        "tf" to "what the heck",
        "wtf" to "what the heck",
        "wth" to "what the heck",
        "omg" to "oh my god",
        "omfg" to "oh my god",
        "lmao" to "laughing my head off",
        "lmfao" to "laughing my head off",
        "rofl" to "rolling on the floor laughing",
        "prolly" to "probably",
        "dunno" to "don't know",
        "bc" to "because",
        "cuz" to "because",
        "tho" to "though",
        "thru" to "through",
        "abt" to "about",
        "wtb" to "want to buy",
        "wts" to "want to sell",
        "wtt" to "want to trade",
        "lfg" to "looking for group",
        "lfp" to "looking for party",
        "afk" to "away from keyboard",
        "glhf" to "good luck have fun",
        "ggwp" to "good game well played",
        "tpa" to "teleport request",
        "vc" to "voice chat",
        "dm" to "direct message",
        "pm" to "private message",
    )

    private val expansionWordRegex = Regex(
        """(?<![A-Za-z0-9_])(${UNAMBIGUOUS_EN_EXPANSIONS.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }})(?![A-Za-z0-9_])""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Layer 2A: Ambiguous slang/abbreviations resolved contextually by LLM via English disambiguation hints
     * (language-agnostic — works regardless of whether target language is zh, ja, ko, es, etc.).
     */
    private val AMBIGUOUS_EN_DISAMBIGUATION: LinkedHashMap<String, String> = linkedMapOf(
        "uk" to "\"you know\" in casual chat, or \"United Kingdom\" when referring to region/server/ping",
        "br" to "\"be right back\" or \"bro\" in casual chat, or \"Brazil\" / \"Battle Royale\" by context",
        "bro" to "friendly \"bro / buddy\" (兄弟/老哥)",
        "bruh" to "exasperated \"bro / seriously?\" (老兄/无语)",
        "mb" to "\"my bad / my fault\" in chat",
        "op" to "\"overpowered\" for items/skills, or \"server operator/admin\" for players",
        "dc" to "\"disconnected\" in gameplay, or \"Discord\" when talking about chat/voice",
        "cap" to "\"lie / bluff\" in slang (\"no cap\" = \"for real\"), or \"limit/hat\" literally",
        "bet" to "\"alright / deal / sounds good\" in casual reply, or \"wager\" literally",
        "alt" to "\"alternate account (小号)\" in multiplayer, or \"Alt key\" for controls",
        "cd" to "\"cooldown\" for abilities/skills",
        "gg" to "keep as \"GG\" (good game)",
        "wp" to "\"well played\"",
        "ez" to "\"easy win\"",
        "oof" to "playful \"ouch / rip\"",
        "rip" to "\"rest in peace / doomed\"",
        "sus" to "\"suspicious\"",
        "cooked" to "\"doomed / finished\" in slang, or literal \"cooked\" for food",
        "goated" to "\"legendary / amazingly good\"",
        "based" to "\"cool / respectable opinion\"",
        "skill issue" to "playful gamer taunt meaning \"lack of skill\"",
        "clutch" to "\"amazing last-second comeback\"",
        "carry" to "\"carry the team\"",
        "ping" to "\"network latency\"",
        "lag" to "\"network lag / stutter\"",
        "lagging" to "\"experiencing lag\"",
    )

    /**
     * Layer 2B: Minecraft / RPG domain terminology locked for Simplified Chinese consistency.
     */
    private val EN_TO_ZH_MC_TERMS: LinkedHashMap<String, String> = linkedMapOf(
        "aggro" to "仇恨",
        "aoe" to "范围伤害(AOE)",
        "dps" to "输出(DPS)",
        "rng" to "随机概率/看脸",
        "meta" to "版本强势玩法",
        "nerf" to "削弱",
        "buff" to "加强/增益",
        "grief" to "恶意破坏",
        "griefer" to "熊孩子/恶意破坏者",
        "grind" to "刷/肝材料",
        "loot" to "战利品",
        "mob" to "怪物",
        "mobs" to "怪物",
        "spawn" to "出生点/刷新",
        "lobby" to "大厅",
        "hub" to "主大厅",
        "relic" to "遗物",
        "quest" to "任务",
        "guild" to "公会",
        "party" to "小队",
        "dungeon" to "副本/地牢",
        "nether" to "下界",
        "bedwars" to "起床战争",
        "skywars" to "空岛战争",
        "skyblock" to "空岛生存",
        "blocking dead" to "行尸走肉",
        "delver" to "探窟家",
    )

    private val ZH_TO_EN_MC_TERMS: LinkedHashMap<String, String> = linkedMapOf(
        "下界" to "Nether",
        "末地" to "The End",
        "附魔" to "enchant",
        "挂机" to "AFK",
        "带飞" to "carry",
        "我的锅" to "my bad (mb)",
        "欢迎回来" to "wb",
        "马上回来" to "brb",
        "熊孩子" to "griefer",
        "小号" to "alt",
        "求购" to "WTB",
        "出售" to "WTS",
        "求组队" to "LFG",
        "副本" to "dungeon",
        "公会" to "guild",
        "冷却" to "CD",
        "仇恨" to "aggro",
        "传送" to "TP",
        "遗物" to "relic",
        "起床战争" to "BedWars",
        "空岛生存" to "SkyBlock",
        "空岛战争" to "SkyWars",
        "探窟家" to "Delver",
    )

    private val ambiguousEnRules: List<GlossaryRule> = AMBIGUOUS_EN_DISAMBIGUATION.map { (src, hint) ->
        GlossaryRule(src, Regex("""(?<![A-Za-z0-9_])${Regex.escape(src)}(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE), hint)
    }

    private val enToZhMcRules: List<GlossaryRule> = EN_TO_ZH_MC_TERMS.map { (src, tgt) ->
        GlossaryRule(src, Regex("""(?<![A-Za-z0-9_])${Regex.escape(src)}(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE), tgt)
    }

    private val zhToEnMcRules: List<GlossaryRule> = ZH_TO_EN_MC_TERMS.map { (src, tgt) ->
        GlossaryRule(src, Regex(Regex.escape(src)), tgt)
    }

    data class BuiltinLineMatch(
        val startIndex: Int,
        val endIndexExclusive: Int,
        val term: String,
        val value: String,
        val isExpansion: Boolean,
    )

    /**
     * Scans a plain display line for any built-in Layer 1 expansions (`yk`, `ty`, `tf`, `brb`...)
     * or Layer 2 disambiguation/MC terminology entries so the Alt-Inspect highlight overlay can
     * outline and explain them interactively.
     */
    fun findBuiltinMatchesInLine(line: String, targetLang: String): List<BuiltinLineMatch> {
        if (line.isBlank()) return emptyList()
        val out = ArrayList<BuiltinLineMatch>()
        val normTgt = Languages.normalize(targetLang)

        for (m in expansionWordRegex.findAll(line)) {
            val raw = m.value
            val expanded = UNAMBIGUOUS_EN_EXPANSIONS[raw.lowercase()] ?: continue
            out.add(
                BuiltinLineMatch(
                    startIndex = m.range.first,
                    endIndexExclusive = m.range.last + 1,
                    term = raw,
                    value = expanded,
                    isExpansion = true,
                ),
            )
        }

        for (rule in ambiguousEnRules) {
            for (m in rule.regex.findAll(line)) {
                out.add(
                    BuiltinLineMatch(
                        startIndex = m.range.first,
                        endIndexExclusive = m.range.last + 1,
                        term = rule.key,
                        value = rule.target,
                        isExpansion = false,
                    ),
                )
            }
        }

        if (normTgt.startsWith("zh")) {
            for (rule in enToZhMcRules) {
                for (m in rule.regex.findAll(line)) {
                    out.add(
                        BuiltinLineMatch(
                            startIndex = m.range.first,
                            endIndexExclusive = m.range.last + 1,
                            term = rule.key,
                            value = rule.target,
                            isExpansion = false,
                        ),
                    )
                }
            }
        }

        return out
    }

    /**
     * Layer 1: Safely expands unambiguous English chat abbreviations inside [text] while keeping
     * all protected AST/placeholder/formatting tokens (`⟦i⟧`, `§Pi§`, `§Ci§`, `§Mi§`, `{i}`, `§x`) intact.
     */
    fun expandUnambiguousAbbreviations(text: String, sourceLang: String): String {
        val norm = Languages.normalize(sourceLang)
        if (text.isEmpty() || (norm != Languages.UNKNOWN && !norm.startsWith("en"))) return text

        // Split around protected tokens so we NEVER alter tokens like `§P0§`, `§C0§`, `⟦0⟧`, `§a`
        val out = StringBuilder(text.length + 16)
        var lastIdx = 0
        for (tok in PROTECTED_TOKEN_REGEX.findAll(text)) {
            if (tok.range.first > lastIdx) {
                out.append(expandPlainSegment(text.substring(lastIdx, tok.range.first)))
            }
            out.append(tok.value)
            lastIdx = tok.range.last + 1
        }
        if (lastIdx < text.length) {
            out.append(expandPlainSegment(text.substring(lastIdx)))
        }
        return out.toString()
    }

    private fun expandPlainSegment(segment: String): String {
        if (segment.isBlank()) return segment
        return expansionWordRegex.replace(segment) { match ->
            val raw = match.value
            val expanded = UNAMBIGUOUS_EN_EXPANSIONS[raw.lowercase()] ?: return@replace raw
            // Preserve leading capitalization if the user capitalized the first letter (e.g. "Ty" -> "Thank you")
            if (raw[0].isUpperCase() && raw.drop(1).all { !it.isUpperCase() }) {
                expanded.replaceFirstChar { it.uppercaseChar() }
            } else {
                expanded
            }
        }
    }

    /**
     * Layer 2: Extracts matching contextual disambiguation & MC terminology hints for LLM System Prompts.
     * Per-boundary [boundaryHints] take priority over built-in defaults.
     */
    fun matchHints(
        texts: Collection<String>,
        sourceLang: String,
        targetLang: String,
        boundaryHints: Map<String, String> = emptyMap(),
        maxEntries: Int = 12,
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        for ((k, v) in boundaryHints) {
            merged[k] = v
            if (merged.size >= maxEntries) return merged
        }

        val combined = texts.joinToString("\n")
        if (combined.isBlank()) return merged

        val normSrc = Languages.normalize(sourceLang)
        val normTgt = Languages.normalize(targetLang)

        if (normSrc.startsWith("en")) {
            // Language-agnostic ambiguous slang disambiguation hints (works for ALL target languages!)
            for (rule in ambiguousEnRules) {
                if (merged.size >= maxEntries) return merged
                if (!merged.containsKey(rule.key) && rule.regex.containsMatchIn(combined)) {
                    merged[rule.key] = rule.target
                }
            }
            // Simplified/Traditional Chinese MC terminology locks
            if (normTgt.startsWith("zh")) {
                for (rule in enToZhMcRules) {
                    if (merged.size >= maxEntries) return merged
                    if (!merged.containsKey(rule.key) && rule.regex.containsMatchIn(combined)) {
                        merged[rule.key] = rule.target
                    }
                }
            }
        } else if (normSrc.startsWith("zh") && normTgt.startsWith("en")) {
            for (rule in zhToEnMcRules) {
                if (merged.size >= maxEntries) return merged
                if (!merged.containsKey(rule.key) && rule.regex.containsMatchIn(combined)) {
                    merged[rule.key] = rule.target
                }
            }
        }

        return merged
    }
}
