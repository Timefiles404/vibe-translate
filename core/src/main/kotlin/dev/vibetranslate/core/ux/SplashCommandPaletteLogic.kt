package dev.vibetranslate.core.ux

enum class SplashCommandCategory(val label: String) {
    POLICY("策略"),
    MESH("协作"),
    AUTH("升舱"),
    DEV("排障"),
}

enum class SplashCommandId(val actionKey: String) {
    POLICY_ALWAYS("policy_always"),
    POLICY_CONTEXTUAL("policy_contextual"),
    POLICY_NEVER("policy_never"),
    ALT_PEEK_ORIGINAL("alt_peek_original"),
    ALT_PEEK_TRANSLATION("alt_peek_translation"),
    TOGGLE_P2P("toggle_p2p"),
    LOGIN_TOKENDANCE("login_tokendance"),
    LOGIN_OPENROUTER("login_openrouter"),
    LOGOUT_AUTH("logout_auth"),
    EXPORT_DIAG("export_diag"),
    PROBE_NET("probe_net"),
    DEV_PANEL("dev_panel"),
    TOGGLE_TRACE("toggle_trace"),
    SHOW_STATUS("show_status"),
    CLEAR_CACHE("clear_cache"),
}

data class SplashCommandEntry(
    val id: SplashCommandId,
    val keyword: String,
    val aliases: List<String>,
    val category: SplashCommandCategory,
    val glyph: String,
    val title: String,
    val subtitle: String,
)

/**
 * Pure-Kotlin state machine for the Triple-Space Splash Command Panel in ChatScreen.
 *
 * Interaction contract:
 * 1. Opening via `Space × 3`:
 *    - If the chat text before cursor matches a command token (e.g. `diag` + `Space × 3`),
 *      opens directly in [Mode.FOCUSED] with `filterQuery = token` and that command highlighted
 *      so pressing `Enter` immediately executes it.
 *    - Otherwise (empty input or regular chat draft), opens in [Mode.PEEKING]:
 *      - If the user continues typing normal non-space text within [idlePromoteMillis],
 *        immediately hides the panel and lets the keystroke pass to chat undisturbed.
 *      - If the user pauses (>= [idlePromoteMillis]), taps `Space` again, or presses `Up`/`Down`,
 *        promotes to [Mode.FOCUSED] and stays open.
 * 2. While [Mode.FOCUSED]:
 *    - Typing filters commands in real time; `Backspace` deletes from filter query.
 *    - `Up` / `Down` wrap-navigate the filtered list.
 *    - `Enter` executes the highlighted command and closes the panel.
 *    - `Esc` cancels and hides the panel without closing ChatScreen.
 */
class SplashCommandPaletteStateMachine(
    val catalog: List<SplashCommandEntry> = defaultCatalog(),
    private val idlePromoteMillis: Long = 380L,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    enum class Mode {
        CLOSED,
        PEEKING,
        FOCUSED,
    }

    data class OpenOutcome(
        val mode: Mode,
        val matchedPreTypedCommand: Boolean,
        val capturedToken: String,
    )

    enum class CharResult {
        NOT_OPEN,
        HIDE_AND_PASS_TO_CHAT,
        CONSUMED_BY_FILTER,
    }

    var mode: Mode = Mode.CLOSED
        private set

    var filterQuery: String = ""
        private set

    var selectedIndex: Int = 0
        private set

    var openedAtMillis: Long = 0L
        private set

    private var cachedFiltered: List<SplashCommandEntry> = catalog
    private var jevRecommendationScores: Map<SplashCommandId, Double> = emptyMap()

    val isOpen: Boolean
        get() = mode != Mode.CLOSED

    val filteredCommands: List<SplashCommandEntry>
        get() = cachedFiltered

    val isShowingJevRecommendations: Boolean
        get() = jevRecommendationScores.isNotEmpty()

    fun jevScoreFor(id: SplashCommandId): Double? = jevRecommendationScores[id]

    /**
     * Replaces the current filtered list with Jev / natural-language recommended settings
     * (sorted by confidence descending) so the player can immediately pick and execute.
     */
    fun applyJevRecommendations(recommendations: List<Pair<SplashCommandEntry, Double>>) {
        if (!isOpen) return
        mode = Mode.FOCUSED
        val map = LinkedHashMap<SplashCommandId, Double>()
        val entries = ArrayList<SplashCommandEntry>(recommendations.size)
        for ((entry, score) in recommendations) {
            map[entry.id] = score
            entries.add(entry)
        }
        jevRecommendationScores = map
        cachedFiltered = entries
        selectedIndex = 0
    }

    fun findByActionKey(actionKey: String): SplashCommandEntry? {
        return catalog.firstOrNull { it.id.actionKey == actionKey }
    }

    fun currentSelection(): SplashCommandEntry? {
        if (!isOpen || cachedFiltered.isEmpty()) return null
        return cachedFiltered[selectedIndex.coerceIn(0, cachedFiltered.lastIndex)]
    }

    /**
     * Promotes [Mode.PEEKING] -> [Mode.FOCUSED] once the user stops typing for [idlePromoteMillis].
     */
    fun tickAutoPromote(): Mode {
        if (mode == Mode.PEEKING && (clockMillis() - openedAtMillis) >= idlePromoteMillis) {
            mode = Mode.FOCUSED
        }
        return mode
    }

    /**
     * Invoked right after Triple-Space strips trailing spaces from the chat input.
     */
    fun openFromTripleSpace(cleanedText: String): OpenOutcome {
        val trimmed = cleanedText.trim()
        openedAtMillis = clockMillis()

        if (trimmed.isNotEmpty()) {
            val matches = rankMatches(trimmed)
            if (matches.isNotEmpty()) {
                mode = Mode.FOCUSED
                filterQuery = trimmed
                cachedFiltered = matches
                selectedIndex = 0
                return OpenOutcome(
                    mode = Mode.FOCUSED,
                    matchedPreTypedCommand = true,
                    capturedToken = trimmed,
                )
            }
        }

        mode = Mode.PEEKING
        filterQuery = ""
        cachedFiltered = catalog
        selectedIndex = 0
        return OpenOutcome(
            mode = Mode.PEEKING,
            matchedPreTypedCommand = false,
            capturedToken = "",
        )
    }

    /**
     * Handles an additional Space key while the panel is open.
     * In PEEKING mode, pressing Space keeps the panel open and locks it to FOCUSED.
     */
    fun onSpacePressed(): Boolean {
        if (!isOpen) return false
        tickAutoPromote()
        if (mode == Mode.PEEKING) {
            mode = Mode.FOCUSED
            return true
        }
        if (filterQuery.isNotEmpty() && !filterQuery.endsWith(' ')) {
            filterQuery += " "
            refreshFilter()
        }
        return true
    }

    /**
     * Handles printable character typing while the panel is open.
     */
    fun onCharTyped(ch: Char): CharResult {
        if (!isOpen) return CharResult.NOT_OPEN
        tickAutoPromote()

        if (ch == ' ') {
            onSpacePressed()
            return CharResult.CONSUMED_BY_FILTER
        }

        if (mode == Mode.PEEKING) {
            // User immediately continued typing normal chat text right after Space x 3 -> dismiss cleanly!
            close()
            return CharResult.HIDE_AND_PASS_TO_CHAT
        }

        if (!ch.isISOControl()) {
            filterQuery += ch
            refreshFilter()
        }
        return CharResult.CONSUMED_BY_FILTER
    }

    fun onNavigateUp(): Boolean {
        if (!isOpen) return false
        mode = Mode.FOCUSED
        if (cachedFiltered.isNotEmpty()) {
            selectedIndex = if (selectedIndex <= 0) cachedFiltered.lastIndex else selectedIndex - 1
        }
        return true
    }

    fun onNavigateDown(): Boolean {
        if (!isOpen) return false
        mode = Mode.FOCUSED
        if (cachedFiltered.isNotEmpty()) {
            selectedIndex = if (selectedIndex >= cachedFiltered.lastIndex) 0 else selectedIndex + 1
        }
        return true
    }

    fun onHoverIndex(index: Int) {
        if (!isOpen || cachedFiltered.isEmpty()) return
        if (index in cachedFiltered.indices) {
            selectedIndex = index
        }
    }

    fun onBackspacePressed(): Boolean {
        if (!isOpen) return false
        tickAutoPromote()
        if (mode == Mode.PEEKING) {
            close()
            return false
        }
        if (filterQuery.isNotEmpty()) {
            filterQuery = filterQuery.dropLast(1)
            refreshFilter()
        }
        return true
    }

    fun onEscapePressed(): Boolean {
        if (!isOpen) return false
        close()
        return true
    }

    fun confirmSelection(): SplashCommandEntry? {
        if (!isOpen) return null
        val chosen = currentSelection()
        close()
        return chosen
    }

    fun close() {
        mode = Mode.CLOSED
        filterQuery = ""
        selectedIndex = 0
        jevRecommendationScores = emptyMap()
        cachedFiltered = catalog
    }

    private fun refreshFilter() {
        jevRecommendationScores = emptyMap()
        val q = filterQuery.trim()
        cachedFiltered = if (q.isEmpty()) catalog else rankMatches(q)
        selectedIndex = 0
    }

    private fun rankMatches(rawQuery: String): List<SplashCommandEntry> {
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return catalog

        val tokens = q.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val scored = ArrayList<Pair<SplashCommandEntry, Int>>()

        for (entry in catalog) {
            val score = scoreEntry(entry, q, tokens)
            if (score > 0) {
                scored.add(entry to score)
            }
        }
        return scored.sortedByDescending { it.second }.map { it.first }
    }

    private fun scoreEntry(entry: SplashCommandEntry, fullQuery: String, tokens: List<String>): Int {
        val kw = entry.keyword.lowercase()
        val aliases = entry.aliases.map { it.lowercase() }
        val title = entry.title.lowercase()
        val subtitle = entry.subtitle.lowercase()
        val searchable = "$kw ${aliases.joinToString(" ")} $title $subtitle"

        if (kw == fullQuery || aliases.any { it == fullQuery }) return 1000
        if (kw.startsWith(fullQuery) || aliases.any { it.startsWith(fullQuery) }) return 750
        if (title.contains(fullQuery)) return 500
        if (tokens.all { tok -> searchable.contains(tok) }) return 300
        return 0
    }

    companion object {
        fun defaultCatalog(): List<SplashCommandEntry> = listOf(
            SplashCommandEntry(
                id = SplashCommandId.POLICY_ALWAYS,
                keyword = "always",
                aliases = listOf("always", "all", "都翻译", "全翻译"),
                category = SplashCommandCategory.POLICY,
                glyph = "▸",
                title = "全部翻译发言",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.POLICY_CONTEXTUAL,
                keyword = "ctx",
                aliases = listOf("contextual", "ctx", "auto", "看情况", "语境"),
                category = SplashCommandCategory.POLICY,
                glyph = "✦",
                title = "语境智能翻译",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.POLICY_NEVER,
                keyword = "never",
                aliases = listOf("never", "off", "不翻译", "关闭翻译"),
                category = SplashCommandCategory.POLICY,
                glyph = "✕",
                title = "关闭发言翻译",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.ALT_PEEK_ORIGINAL,
                keyword = "altorig",
                aliases = listOf("alt", "altorig", "默认翻译", "alt看原文", "按alt看原文"),
                category = SplashCommandCategory.POLICY,
                glyph = "◐",
                title = "默认译文 · Alt看原文",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.ALT_PEEK_TRANSLATION,
                keyword = "alttrans",
                aliases = listOf("alt", "alttrans", "默认原文", "alt看译文", "alt看翻译", "按alt翻译"),
                category = SplashCommandCategory.POLICY,
                glyph = "◑",
                title = "默认原文 · Alt看译文",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.TOGGLE_P2P,
                keyword = "p2p",
                aliases = listOf("p2p", "mesh", "sync", "共享", "同步", "协作"),
                category = SplashCommandCategory.MESH,
                glyph = "⇄",
                title = "P2P 术语协作",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.LOGIN_TOKENDANCE,
                keyword = "td",
                aliases = listOf("login", "login td", "td", "tokendance", "jev", "词元跳动", "升舱"),
                category = SplashCommandCategory.AUTH,
                glyph = "★",
                title = "连接 词元跳动",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.LOGIN_OPENROUTER,
                keyword = "or",
                aliases = listOf("login or", "openrouter", "or", "free"),
                category = SplashCommandCategory.AUTH,
                glyph = "☆",
                title = "连接 OpenRouter",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.LOGOUT_AUTH,
                keyword = "logout",
                aliases = listOf("logout", "signout", "退出登录"),
                category = SplashCommandCategory.AUTH,
                glyph = "⏻",
                title = "注销本地授权",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.EXPORT_DIAG,
                keyword = "diag",
                aliases = listOf("diag", "report", "诊断", "报告", "log"),
                category = SplashCommandCategory.DEV,
                glyph = "📄",
                title = "导出诊断报告",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.PROBE_NET,
                keyword = "probe",
                aliases = listOf("probe", "ping", "net", "test", "探测"),
                category = SplashCommandCategory.DEV,
                glyph = "⚡",
                title = "网络连通探测",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.DEV_PANEL,
                keyword = "dev",
                aliases = listOf("dev", "debug", "panel", "console", "开发者", "排障"),
                category = SplashCommandCategory.DEV,
                glyph = "⌘",
                title = "开发者控制台",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.TOGGLE_TRACE,
                keyword = "trace",
                aliases = listOf("trace", "verbose", "追踪"),
                category = SplashCommandCategory.DEV,
                glyph = "◉",
                title = "链路 Trace 日志",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.SHOW_STATUS,
                keyword = "status",
                aliases = listOf("status", "stat", "info", "状态"),
                category = SplashCommandCategory.DEV,
                glyph = "◈",
                title = "查看运行状态",
                subtitle = "",
            ),
            SplashCommandEntry(
                id = SplashCommandId.CLEAR_CACHE,
                keyword = "clear",
                aliases = listOf("clear", "clearcache", "flush", "清缓存"),
                category = SplashCommandCategory.DEV,
                glyph = "↺",
                title = "清空内存缓存",
                subtitle = "",
            ),
        )
    }
}
