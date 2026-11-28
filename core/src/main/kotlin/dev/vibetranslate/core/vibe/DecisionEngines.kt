package dev.vibetranslate.core.vibe

import dev.vibetranslate.core.auth.AuthEndpoints
import dev.vibetranslate.core.diag.DiagnosticsRecorder
import dev.vibetranslate.core.model.BoundaryArchetype
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.TermCategory
import dev.vibetranslate.core.model.VibeTone
import dev.vibetranslate.core.net.HttpRequestSpec
import dev.vibetranslate.core.net.HttpTransport
import dev.vibetranslate.core.pipeline.DoNotTranslateGuard
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Default zero-configuration offline System 1 implementation using System 0 confidence and game heuristics.
 */
class LocalHeuristicDecisionEngine(
    private val guard: DoNotTranslateGuard = DoNotTranslateGuard(),
) : VibeDecisionEngine {

    private val universalChatTokens = setOf(
        "gg", "gf", "gl", "glhf", "wp", "lol", "lmao", "rofl", "afk", "brb",
        "ty", "thx", "np", "rip", "wtf", "omg", "idk", "nvm", "pls", "plz",
        "xd", "o/", "\\o", ":)", ":(", ":d", "<3", "666", "233", "2333",
    )

    private val techKeywords = listOf(
        "rf/t", "fe/t", "eu/t", "voltage", "turbine", "circuit", "ingot", "fluid", "cable", "crusher", "reactor",
    )
    private val magicRpgKeywords = listOf(
        "mana", "spell", "quest", "dungeon", "arcane", "scroll", "boss", "guild", "stamina", "blessing",
    )
    private val minigameKeywords = listOf(
        "bedwars", "skywars", "skyblock", "lobby", "kills", "coins", "winstreak", "spectator", "kit",
    )

    private val placeholderRegex = Regex("""⟦\d+⟧|\{\d+\}|§[PCM]\d+§""")

    override suspend fun evaluateOutbound(ctx: OutboundContext): OutboundDecision {
        val trimmed = ctx.draft.trim()
        val normalizedDominant = Languages.normalize(ctx.boundaryDominantLang)
            .takeIf { it != Languages.UNKNOWN } ?: Languages.EN

        val tone = when (ctx.boundaryArchetype) {
            BoundaryArchetype.MAGIC_RPG_LORE -> VibeTone.ROLEPLAY_LORE
            BoundaryArchetype.VANILLA_SURVIVAL, BoundaryArchetype.MINIGAME_LOBBY -> VibeTone.CASUAL_GAMER
            BoundaryArchetype.TECH_MODPACK -> VibeTone.POLITE_NEUTRAL
        }

        if (trimmed.isEmpty() || trimmed.lowercase() in universalChatTokens) {
            return OutboundDecision(
                action = OutboundAction.SEND_AS_IS,
                shouldTranslateProbability = 0.05,
                targetLanguage = normalizedDominant,
                vibeTone = tone,
                confidence = 0.95,
                evaluatedByJev = false,
            )
        }

        val draftDetection = FastLanguageDetector.detect(trimmed)
        if (draftDetection.language == Languages.UNKNOWN ||
            Languages.isSameLanguageFamily(draftDetection.language, normalizedDominant)
        ) {
            return OutboundDecision(
                action = OutboundAction.SEND_AS_IS,
                shouldTranslateProbability = 0.08,
                targetLanguage = normalizedDominant,
                vibeTone = tone,
                confidence = 0.90,
                evaluatedByJev = false,
            )
        }

        // Check whether recent public chat already has speakers using the same language as the draft
        val recentLangs = ctx.recentChatMessages.takeLast(5).map { FastLanguageDetector.detect(it).language }
        val sameAsDraftInRecent = recentLangs.count { Languages.isSameLanguageFamily(it, draftDetection.language) }
        val dominantInRecent = recentLangs.count { Languages.isSameLanguageFamily(it, normalizedDominant) }

        val probability = when {
            sameAsDraftInRecent >= 2 -> 0.45 // Mixed-language chat -> ask user via capsule
            recentLangs.isNotEmpty() && dominantInRecent == 0 -> 0.50 // Ambiguous lobby -> ask user
            draftDetection.confidence >= 0.72 -> 0.90 // Clear foreign draft in dominant-lang chat -> auto translate
            else -> 0.60 // Moderate certainty -> ask user
        }

        return OutboundDecision(
            action = OutboundDecision.routeByProbability(probability),
            shouldTranslateProbability = probability,
            targetLanguage = normalizedDominant,
            vibeTone = tone,
            confidence = draftDetection.confidence,
            evaluatedByJev = false,
        )
    }

    override suspend fun classifyTerm(ctx: TermContext): TermDecision {
        val text = ctx.term.trim()
        val guardResult = guard.inspect(text)
        if (guardResult is DoNotTranslateGuard.GuardDecision.Skip) {
            val cat = if (guardResult.reason == DoNotTranslateGuard.SkipReason.ONLY_PLAYER_NAMES) {
                TermCategory.PROPER_NOUN_KEEP
            } else {
                TermCategory.UI_NOISE_OR_CODE
            }
            return TermDecision(cat, confidence = 0.95, evaluatedByJev = false)
        }

        val words = text.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        // Single-token CamelCase or Alphanumeric tag (e.g. "Hypixel", "MekanismV10") -> proper noun
        if (words.size == 1) {
            val w = words[0]
            val internalUpper = w.drop(1).any { it.isUpperCase() } && w.any { it.isLowerCase() }
            val hasDigits = w.any { it.isDigit() }
            if (internalUpper || hasDigits) {
                return TermDecision(TermCategory.PROPER_NOUN_KEEP, confidence = 0.80, evaluatedByJev = false)
            }
        }

        val category = if (words.size >= 5 || text.endsWith('.') || text.endsWith('!') || text.endsWith('?')) {
            TermCategory.NATURAL_SENTENCE
        } else {
            TermCategory.TRANSLATABLE_GAME_TERM
        }
        return TermDecision(category, confidence = 0.78, evaluatedByJev = false)
    }

    override suspend fun profileBoundary(ctx: BoundarySampleContext): BoundaryVibeDecision {
        val joined = ctx.sampledTexts.joinToString(" ").lowercase()
        val techHits = techKeywords.count { joined.contains(it) }
        val magicHits = magicRpgKeywords.count { joined.contains(it) }
        val miniHits = minigameKeywords.count { joined.contains(it) }

        val archetype = when {
            techHits >= 2 && techHits >= magicHits && techHits >= miniHits -> BoundaryArchetype.TECH_MODPACK
            magicHits >= 2 && magicHits >= miniHits -> BoundaryArchetype.MAGIC_RPG_LORE
            miniHits >= 2 -> BoundaryArchetype.MINIGAME_LOBBY
            else -> BoundaryArchetype.VANILLA_SURVIVAL
        }

        val foreignCount = ctx.sampledTexts.count { sample ->
            val det = FastLanguageDetector.detect(sample)
            det.language != Languages.UNKNOWN && !Languages.isSameLanguageFamily(det.language, ctx.userPrimaryLang)
        }
        val ratio = if (ctx.sampledTexts.isEmpty()) 0.0 else foreignCount.toDouble() / ctx.sampledTexts.size
        val score = (ratio * 3.0).coerceIn(0.0, 3.0)

        return BoundaryVibeDecision(
            necessityScore = score,
            archetype = archetype,
            confidence = 0.75,
            evaluatedByJev = false,
        )
    }

    override suspend fun inspectQuality(ctx: QualityCheckContext): QualityDecision {
        val src = ctx.sourceText.trim()
        val tgt = ctx.translatedText.trim()
        if (tgt.isEmpty()) {
            return QualityDecision(isCleanAndFaithful = false, probability = 0.0, evaluatedByJev = false)
        }

        val expectedPlaceholders = placeholderRegex.findAll(src).map { it.value }.toSet()
        for (ph in expectedPlaceholders) {
            if (!tgt.contains(ph)) {
                return QualityDecision(isCleanAndFaithful = false, probability = 0.05, evaluatedByJev = false)
            }
        }

        if (src.length >= 8 && tgt.length > src.length * 3.5 + 32) {
            return QualityDecision(isCleanAndFaithful = false, probability = 0.15, evaluatedByJev = false)
        }

        return QualityDecision(isCleanAndFaithful = true, probability = 0.90, evaluatedByJev = false)
    }

    override suspend fun routeCommandIntent(ctx: CommandIntentContext): CommandIntentDecision {
        val q = ctx.userQuery.trim().lowercase()
        if (q.isEmpty()) return CommandIntentDecision(emptyList(), evaluatedByJev = false)

        val rules: List<Pair<String, List<String>>> = listOf(
            "policy_never" to listOf("关闭翻译", "关翻译", "不要翻译", "不翻译", "停止翻译", "禁用翻译", "关掉翻译", "原文发", "disable", "turn off", "stop translat", "never"),
            "policy_always" to listOf("全部翻译", "总是翻译", "都翻译", "开启翻译", "打开翻译", "自动翻译", "always", "translate all"),
            "policy_contextual" to listOf("看情况", "自动判断", "智能翻译", "语境", "context", "smart", "auto"),
            "alt_peek_translation" to listOf(
                "默认原文", "平时原文", "平时看原文", "平时显示原文", "默认显示原文", "原文模式",
                "alt看译文", "alt看翻译", "alt再看译文", "alt再看翻译", "alt才看译文", "alt才看翻译",
                "alt才翻译", "alt翻译", "按alt翻译", "按住alt翻译", "alt显示翻译", "alt显示译文",
                "peek translation", "hold alt to translate", "original by default",
            ),
            "alt_peek_original" to listOf(
                "默认译文", "默认翻译", "默认显示翻译", "默认显示译文", "平时翻译", "平时看译文",
                "alt看原文", "按alt看原文", "alt显示原文", "alt透视原文", "恢复默认",
                "peek original", "translated by default",
            ),
            "toggle_p2p" to listOf("p2p", "共享", "同步", "协作", "联机", "同伴", "share", "sync", "mesh"),
            "export_diag" to listOf("导出", "诊断", "日志", "报告", "报错", "bug", "export", "report", "log"),
            "probe_net" to listOf("探测", "测速", "延迟", "网络", "代理", "连通", "ping", "probe", "proxy", "network"),
            "dev_panel" to listOf("开发者", "控制台", "调试", "面板", "debug", "console", "panel", "dev"),
            "toggle_trace" to listOf("追踪", "详细日志", "trace", "verbose"),
            "show_status" to listOf("状态", "信息", "当前", "查看", "status", "info"),
            "login_tokendance" to listOf("词元", "jev", "登录", "连接", "授权", "tokendance", "login"),
            "login_openrouter" to listOf("openrouter", "润色", "模型"),
            "logout_auth" to listOf("退出", "注销", "解绑", "清除凭证", "logout", "signout"),
            "clear_cache" to listOf("清缓存", "清除缓存", "清空缓存", "重翻", "刷新缓存", "clear", "flush", "cache"),
        )

        val scored = ArrayList<CommandIntentCandidate>()
        for ((actionKey, keywords) in rules) {
            var hits = keywords.count { q.contains(it) }
            if (actionKey == "alt_peek_translation" && q.contains("alt") &&
                (q.contains("看翻译") || q.contains("看译文") || q.contains("才翻译") || q.contains("再翻译"))
            ) {
                hits += 2
            } else if (actionKey == "alt_peek_original" && q.contains("alt") &&
                (q.contains("看原文") || q.contains("alt显示原文") || q.contains("透视"))
            ) {
                hits += 2
            }
            if (hits > 0) {
                val prob = (0.48 + hits * 0.18).coerceAtMost(0.95)
                scored.add(CommandIntentCandidate(actionKey, prob))
            }
        }
        return CommandIntentDecision(
            candidates = scored.sortedByDescending { it.probability }.take(3),
            evaluatedByJev = false,
        )
    }
}

/**
 * TypeSafe AI System One (`ateve-jev-v1` primary -> `bocha-jev-v1` fallback) HTTP client routed through TokenDance gateway.
 */
class JevDecisionEngine(
    private val httpTransport: HttpTransport,
    private val bearerTokenProvider: () -> String?,
    private val endpointUrl: String = AuthEndpoints.TOKENDANCE_SYSTEM_ONE_URL,
    private val requestTimeoutMillis: Long = 1_800L,
    private val appUrl: String = AuthEndpoints.TOKENDANCE_APP_URL,
    private val models: List<String> = AuthEndpoints.TOKENDANCE_JEV_MODELS,
    private val onRecoveryAction: ((String) -> Unit)? = null,
    private val diagnostics: DiagnosticsRecorder? = null,
    maxConcurrentRequests: Int = 4,
) : VibeDecisionEngine {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    // TokenDance enforces a per-user concurrency ceiling (10). Keeping client concurrency <= 4
    // guarantees bursty tooltips/books never trigger HTTP 429 rate_limit_exceeded.
    private val concurrencyGate = Semaphore(maxConcurrentRequests.coerceIn(1, 8))

    override suspend fun evaluateOutbound(ctx: OutboundContext): OutboundDecision {
        val answers = postSystemOne("evaluateOutbound", JevQuestionBank.buildOutboundRequest(ctx), bestEffortOnly = false)
        val prob = JevResponseParser.readNoul(answers, "should_translate")
        val langChoice = JevResponseParser.readChoice(answers, "target_lang")
        val toneChoice = JevResponseParser.readChoice(answers, "vibe_tone")

        val tone = when (toneChoice.selected) {
            "roleplay_lore" -> VibeTone.ROLEPLAY_LORE
            "polite_neutral" -> VibeTone.POLITE_NEUTRAL
            else -> VibeTone.CASUAL_GAMER
        }

        return OutboundDecision(
            action = OutboundDecision.routeByProbability(prob),
            shouldTranslateProbability = prob,
            targetLanguage = Languages.normalize(langChoice.selected),
            vibeTone = tone,
            confidence = minOf(langChoice.confidence, toneChoice.confidence),
            evaluatedByJev = true,
        )
    }

    override suspend fun classifyTerm(ctx: TermContext): TermDecision {
        val answers = postSystemOne("classifyTerm", JevQuestionBank.buildTermRequest(ctx), bestEffortOnly = true)
        val choice = JevResponseParser.readChoice(answers, "term_category")
        val category = when (choice.selected) {
            "natural_sentence" -> TermCategory.NATURAL_SENTENCE
            "proper_noun_keep" -> TermCategory.PROPER_NOUN_KEEP
            "ui_noise_or_code" -> TermCategory.UI_NOISE_OR_CODE
            else -> TermCategory.TRANSLATABLE_GAME_TERM
        }
        return TermDecision(category = category, confidence = choice.confidence, evaluatedByJev = true)
    }

    override suspend fun profileBoundary(ctx: BoundarySampleContext): BoundaryVibeDecision {
        val answers = postSystemOne("profileBoundary", JevQuestionBank.buildBoundaryProfileRequest(ctx), bestEffortOnly = false)
        val necessity = JevResponseParser.readScore(answers, "translation_necessity")
        val vibe = JevResponseParser.readChoice(answers, "boundary_vibe")
        val archetype = when (vibe.selected) {
            "tech_modpack" -> BoundaryArchetype.TECH_MODPACK
            "magic_rpg_lore" -> BoundaryArchetype.MAGIC_RPG_LORE
            "minigame_lobby" -> BoundaryArchetype.MINIGAME_LOBBY
            else -> BoundaryArchetype.VANILLA_SURVIVAL
        }
        return BoundaryVibeDecision(
            necessityScore = necessity.score.coerceIn(0.0, 3.0),
            archetype = archetype,
            confidence = minOf(necessity.confidence, vibe.confidence),
            evaluatedByJev = true,
        )
    }

    override suspend fun inspectQuality(ctx: QualityCheckContext): QualityDecision {
        val answers = postSystemOne("inspectQuality", JevQuestionBank.buildQualityRequest(ctx), bestEffortOnly = true)
        val prob = JevResponseParser.readNoul(answers, "is_clean_and_faithful")
        return QualityDecision(
            isCleanAndFaithful = prob >= 0.70,
            probability = prob,
            evaluatedByJev = true,
        )
    }

    override suspend fun routeCommandIntent(ctx: CommandIntentContext): CommandIntentDecision {
        val answers = postSystemOne(
            operation = "routeCommandIntent",
            payload = JevQuestionBank.buildCommandIntentRequest(ctx),
            bestEffortOnly = false,
        )
        val choice = JevResponseParser.readChoice(answers, "command_intent")
        val ranked = if (choice.probabilities.isNotEmpty()) {
            choice.probabilities.entries
                .asSequence()
                .filter { (k, p) -> k != "none" && p >= 0.14 }
                .sortedByDescending { it.value }
                .take(3)
                .map { (k, p) -> CommandIntentCandidate(actionKey = k, probability = p.coerceIn(0.0, 1.0)) }
                .toList()
        } else if (choice.selected != "none" && choice.confidence >= 0.25) {
            listOf(CommandIntentCandidate(choice.selected, choice.confidence))
        } else {
            emptyList()
        }
        return CommandIntentDecision(candidates = ranked, evaluatedByJev = true)
    }

    private suspend fun postSystemOne(
        operation: String,
        payload: JevSystemOneRequest,
        bestEffortOnly: Boolean,
    ) = withTimeout(requestTimeoutMillis) {
        val token = bearerTokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing TokenDance Bearer token for JevDecisionEngine")

        val acquired = if (bestEffortOnly) {
            if (!concurrencyGate.tryAcquire()) {
                // Concurrency slots are busy; fail fast to local heuristic without hitting remote 429!
                throw IllegalStateException("Jev local concurrency gate busy (fallback to local heuristic)")
            }
            true
        } else {
            concurrencyGate.acquire()
            true
        }

        try {
            val candidateModels = models.ifEmpty { listOf(payload.model) }
            var lastError: Throwable? = null
            val startNs = System.nanoTime()

            for (candidateModel in candidateModels) {
                val reqForModel = if (payload.model == candidateModel) payload else payload.copy(model = candidateModel)
                val response = try {
                    httpTransport.execute(
                        HttpRequestSpec(
                            method = "POST",
                            url = endpointUrl,
                            headers = mapOf(
                                "Authorization" to "Bearer $token",
                                "Content-Type" to "application/json",
                                "Accept" to "application/json",
                                "X-App-URL" to appUrl,
                            ),
                            body = json.encodeToString(reqForModel),
                            timeoutMillis = requestTimeoutMillis,
                        ),
                    )
                } catch (t: Throwable) {
                    lastError = t
                    continue
                }

                if (response.isSuccess) {
                    val latencyMs = (System.nanoTime() - startNs) / 1_000_000L
                    val parsed = JevResponseParser.extractAnswersObject(json.parseToJsonElement(response.body))
                    diagnostics?.recordJevCall(
                        operation = operation,
                        modelUsed = candidateModel,
                        success = true,
                        latencyMs = latencyMs,
                    )
                    return@withTimeout parsed
                }

                val recoveryAction = response.headers.entries
                    .firstOrNull { it.key.equals("TokenDance-Recovery-Action", ignoreCase = true) }
                    ?.value
                    ?.firstOrNull()
                    ?.trim()
                if (!recoveryAction.isNullOrEmpty()) {
                    val latencyMs = (System.nanoTime() - startNs) / 1_000_000L
                    diagnostics?.recordJevCall(
                        operation = operation,
                        modelUsed = candidateModel,
                        success = false,
                        latencyMs = latencyMs,
                        recoveryAction = recoveryAction,
                        error = "HTTP ${response.statusCode}: ${response.body.take(120)}",
                    )
                    runCatching { onRecoveryAction?.invoke(recoveryAction) }
                    // Account-level auth/balance/quota failures apply to all models; stop immediately.
                    throw IllegalStateException("Jev HTTP ${response.statusCode} ($recoveryAction): ${response.body.take(200)}")
                }

                // HTTP 429 is user-level concurrency/rate-limit: never amplify by trying a second model!
                if (response.statusCode == 429) {
                    val latencyMs = (System.nanoTime() - startNs) / 1_000_000L
                    val msg = "Jev $candidateModel HTTP 429: ${response.body.take(160)}"
                    diagnostics?.recordJevCall(
                        operation = operation,
                        modelUsed = candidateModel,
                        success = false,
                        latencyMs = latencyMs,
                        error = msg,
                    )
                    throw IllegalStateException(msg)
                }

                lastError = IllegalStateException("Jev $candidateModel HTTP ${response.statusCode}: ${response.body.take(200)}")
            }

            val latencyMs = (System.nanoTime() - startNs) / 1_000_000L
            diagnostics?.recordJevCall(
                operation = operation,
                modelUsed = candidateModels.lastOrNull(),
                success = false,
                latencyMs = latencyMs,
                error = lastError?.message ?: "All Jev models failed",
            )
            throw lastError ?: IllegalStateException("All Jev models failed")
        } finally {
            if (acquired) {
                concurrencyGate.release()
            }
        }
    }
}

/**
 * Automatic dual-engine switcher: delegates to [JevDecisionEngine] when authenticated,
 * seamlessly falling back to [LocalHeuristicDecisionEngine] when offline, unauthenticated, or timed out.
 */
class AdaptiveVibeDecisionEngine(
    private val jevEngine: JevDecisionEngine,
    private val fallbackEngine: LocalHeuristicDecisionEngine = LocalHeuristicDecisionEngine(),
    private val hasActiveToken: () -> Boolean,
) : VibeDecisionEngine {

    override suspend fun evaluateOutbound(ctx: OutboundContext): OutboundDecision {
        if (hasActiveToken()) {
            runCatching { return jevEngine.evaluateOutbound(ctx) }
        }
        return fallbackEngine.evaluateOutbound(ctx)
    }

    override suspend fun classifyTerm(ctx: TermContext): TermDecision {
        if (hasActiveToken()) {
            runCatching { return jevEngine.classifyTerm(ctx) }
        }
        return fallbackEngine.classifyTerm(ctx)
    }

    override suspend fun profileBoundary(ctx: BoundarySampleContext): BoundaryVibeDecision {
        if (hasActiveToken()) {
            runCatching { return jevEngine.profileBoundary(ctx) }
        }
        return fallbackEngine.profileBoundary(ctx)
    }

    override suspend fun inspectQuality(ctx: QualityCheckContext): QualityDecision {
        // Always run deterministic placeholder checks first before spending a remote call
        val localCheck = fallbackEngine.inspectQuality(ctx)
        if (!localCheck.isCleanAndFaithful) return localCheck

        if (hasActiveToken()) {
            runCatching { return jevEngine.inspectQuality(ctx) }
        }
        return localCheck
    }

    override suspend fun routeCommandIntent(ctx: CommandIntentContext): CommandIntentDecision {
        if (hasActiveToken()) {
            runCatching { return jevEngine.routeCommandIntent(ctx) }
        }
        return fallbackEngine.routeCommandIntent(ctx)
    }
}
