package dev.vibetranslate.core.pipeline

import dev.vibetranslate.core.model.Languages

/**
 * Curated multiplayer Minecraft & gamer slang glossary supporting both `en -> zh` and `zh -> en`.
 *
 * Uses strict ASCII word-boundary matching so short abbreviations like `br`, `ty`, `tf`, `mb`, `rn`
 * never falsely match substrings inside ordinary words (e.g. `bread`, `city`, `outfit`, `zombie`).
 * Matched entries are injected directly into LLM system prompts (Bilibili Index-Translate 9B/2B,
 * OpenRouter :free) alongside per-boundary custom terminology.
 */
object GamerSlangGlossary {

    private data class GlossaryRule(
        val key: String,
        val regex: Regex,
        val target: String,
    )

    private val EN_TO_ZH_ENTRIES: LinkedHashMap<String, String> = linkedMapOf(
        // Greetings, gratitude & apologies
        "ty" to "谢谢",
        "tyty" to "非常感谢",
        "tysm" to "非常感谢",
        "tyvm" to "非常感谢",
        "thx" to "谢谢",
        "tnx" to "谢谢",
        "yw" to "不客气",
        "np" to "没事/不客气",
        "wb" to "欢迎回来",
        "wbb" to "欢迎回来",
        "wbbb" to "欢迎回来",
        "wbbbb" to "欢迎回来",
        "brb" to "马上回来",
        "br" to "稍等/兄弟(按语境)",
        "bro" to "兄弟/老哥",
        "bruh" to "老兄/无语",
        "mb" to "我的锅",
        "sry" to "抱歉",
        "pls" to "请/拜托",
        "plz" to "请/拜托",
        // Reactions & conversational slang
        "tf" to "什么鬼/搞什么",
        "wtf" to "什么鬼/卧槽",
        "wth" to "搞什么鬼",
        "omg" to "天呐/卧槽",
        "omfg" to "卧槽",
        "idk" to "不知道",
        "idc" to "无所谓",
        "nvm" to "算了/当我没说",
        "tbh" to "说实话",
        "ngl" to "说真的/不吹不黑",
        "imo" to "我觉得",
        "imho" to "依我看",
        "btw" to "顺便一提",
        "fyi" to "顺带说一下",
        "rn" to "现在",
        "fr" to "真的/确实",
        "frfr" to "真的确实",
        "no cap" to "不吹不黑/说真的",
        "wdym" to "你什么意思",
        "wyd" to "你在干嘛",
        "wya" to "你在哪",
        "smh" to "无语",
        "ikr" to "可不是嘛",
        "ik" to "我知道",
        "ic" to "懂了",
        "jk" to "开玩笑的",
        "irl" to "现实中",
        "fs" to "肯定/必须的",
        "lmao" to "笑死",
        "lmfao" to "笑死我了",
        "lol" to "哈哈/笑死",
        "rofl" to "笑翻了",
        "oof" to "惨/寄了",
        "rip" to "寄了/一路走好",
        "sus" to "可疑/不对劲",
        "cooked" to "完了/寄了",
        "goated" to "太强了/神了",
        "based" to "太硬核了/很懂",
        "skill issue" to "菜就多练",
        "clutch" to "极限翻盘",
        "carry" to "带飞",
        "ez" to "轻松拿下",
        // Social & trade
        "dm" to "私信",
        "pm" to "私信",
        "vc" to "语音",
        "dc" to "掉线/Discord",
        "afk" to "挂机",
        "wtb" to "求购",
        "wts" to "出售",
        "wtt" to "求换",
        "lfg" to "求组队",
        "lfp" to "求组队",
        "alt" to "小号",
        "grief" to "恶意破坏",
        "griefer" to "熊孩子/恶意破坏者",
        // Gameplay & Minecraft terms
        "gg" to "GG",
        "ggwp" to "打得好(GGWP)",
        "wp" to "打得好",
        "gl" to "祝好运",
        "glhf" to "祝好运玩得开心",
        "tp" to "传送",
        "tpa" to "请求传送",
        "op" to "超模/管理员",
        "nerf" to "削弱",
        "buff" to "加强/增益",
        "aggro" to "仇恨",
        "aoe" to "范围伤害(AOE)",
        "cd" to "冷却(CD)",
        "dps" to "输出(DPS)",
        "rng" to "随机掉落/看脸",
        "meta" to "版本答案",
        "grind" to "刷/肝",
        "loot" to "战利品",
        "mob" to "怪物",
        "mobs" to "怪物",
        "spawn" to "出生点/刷新",
        "lobby" to "大厅",
        "hub" to "主大厅",
        "ping" to "延迟",
        "lag" to "卡顿",
        "lagging" to "好卡",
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

    private val ZH_TO_EN_ENTRIES: LinkedHashMap<String, String> = linkedMapOf(
        "下界" to "Nether",
        "末地" to "The End",
        "附魔" to "enchant",
        "挂机" to "AFK",
        "带飞" to "carry",
        "我的锅" to "mb",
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

    private val enToZhRules: List<GlossaryRule> = EN_TO_ZH_ENTRIES.map { (src, tgt) ->
        val pattern = Regex("""(?<![A-Za-z0-9_])${Regex.escape(src)}(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE)
        GlossaryRule(src, pattern, tgt)
    }

    private val zhToEnRules: List<GlossaryRule> = ZH_TO_EN_ENTRIES.map { (src, tgt) ->
        GlossaryRule(src, Regex(Regex.escape(src)), tgt)
    }

    /**
     * Extracts matching terminology/slang hints for the given [texts] and `(sourceLang, targetLang)` pair.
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
        val rules = when {
            normSrc.startsWith("en") && normTgt.startsWith("zh") -> enToZhRules
            normSrc.startsWith("zh") && normTgt.startsWith("en") -> zhToEnRules
            else -> emptyList()
        }

        for (rule in rules) {
            if (merged.size >= maxEntries) break
            if (!merged.containsKey(rule.key) && rule.regex.containsMatchIn(combined)) {
                merged[rule.key] = rule.target
            }
        }
        return merged
    }
}
