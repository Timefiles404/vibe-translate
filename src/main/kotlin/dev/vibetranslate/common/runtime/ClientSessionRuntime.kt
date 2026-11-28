package dev.vibetranslate.common.runtime

import dev.vibetranslate.common.VibeTranslateClient
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.hook.ClientLanguageHook
import dev.vibetranslate.common.hook.InboundChatHook
import dev.vibetranslate.common.ux.HudCompanionOverlay
import dev.vibetranslate.common.ux.InlineAnnotationOverlay
import dev.vibetranslate.core.VibeTranslateCore
import dev.vibetranslate.core.ux.AltDisplayMode
import dev.vibetranslate.core.ux.UxPreferences
import dev.vibetranslate.core.ux.UxPreferencesStore
import dev.vibetranslate.core.auth.AuthEndpoints
import dev.vibetranslate.core.auth.AuthProviderId
import dev.vibetranslate.core.auth.CredentialStore
import dev.vibetranslate.core.auth.LoopbackPkceAuthenticator
import dev.vibetranslate.core.boundary.BoundaryKey
import dev.vibetranslate.core.boundary.TranslationBoundary
import dev.vibetranslate.core.cache.L1TranslationCache
import dev.vibetranslate.core.cache.L2BoundaryStore
import dev.vibetranslate.core.diag.BoundaryDiagnosticSnapshot
import dev.vibetranslate.core.diag.DiagnosticsEventCategory
import dev.vibetranslate.core.diag.DiagnosticsRecorder
import dev.vibetranslate.core.diag.EnvironmentDiagnosticSnapshot
import dev.vibetranslate.core.diag.ProbeResult
import dev.vibetranslate.core.glossary.BoundaryCrowdsourcedStore
import dev.vibetranslate.core.model.BoundaryArchetype
import dev.vibetranslate.core.net.HttpRequestSpec
import dev.vibetranslate.core.net.JdkHttpClientTransport
import dev.vibetranslate.core.p2p.BoundaryP2pMeshService
import dev.vibetranslate.core.p2p.P2pSigningIdentity
import dev.vibetranslate.core.pipeline.DoNotTranslateGuard
import dev.vibetranslate.core.pipeline.MicroBatchScheduler
import dev.vibetranslate.core.pipeline.SessionEpochManager
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import dev.vibetranslate.core.provider.AuthenticatedLlmTranslateProvider
import dev.vibetranslate.core.provider.BilibiliIndexTranslateProvider
import dev.vibetranslate.core.provider.CircuitBreaker
import dev.vibetranslate.core.provider.GoogleGtxTranslateProvider
import dev.vibetranslate.core.provider.ManagedProviderSlot
import dev.vibetranslate.core.provider.MicrosoftEdgeTranslateProvider
import dev.vibetranslate.core.provider.MyMemoryTranslateProvider
import dev.vibetranslate.core.provider.ProviderBatchRequest
import dev.vibetranslate.core.provider.TokenBucketRateLimiter
import dev.vibetranslate.core.provider.WaterfallTranslationRouter
import dev.vibetranslate.core.vibe.AdaptiveVibeDecisionEngine
import dev.vibetranslate.core.vibe.JevDecisionEngine
import dev.vibetranslate.core.vibe.LocalHeuristicDecisionEngine
import dev.vibetranslate.core.vibe.OutboundContext
import dev.vibetranslate.core.vibe.UserLanguageProfiler
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import net.minecraft.ChatFormatting
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
//? if fabric {
import net.fabricmc.loader.api.FabricLoader
//?}
//? if neoforge {
/*import net.neoforged.fml.ModList
*///?}
//? if forge {
/*import net.minecraftforge.fml.ModList
*///?}

/**
 * Central client-side translation session runtime managing `:core` instances,
 * environment boundary transitions (`server:` / `world:` / `pack:`), online player shielding,
 * `sessionEpoch` invalidation, and developer diagnostics telemetry.
 */
object ClientSessionRuntime {

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val l2Stores = ConcurrentHashMap<BoundaryKey, L2BoundaryStore>()

    val diagnostics = DiagnosticsRecorder(
        maxEvents = 160,
        traceSink = { line -> VibeTranslateClient.logger.info(line) },
    )

    @Volatile
    var developerModeEnabled: Boolean = false

    @Volatile
    var probeInProgress: Boolean = false
        private set

    @Volatile
    private var bootCompleted = false

    @Volatile
    private var bootErrorLogged = false

    lateinit var configRoot: Path
        private set
    private lateinit var uxPreferencesStore: UxPreferencesStore

    @Volatile
    var uxPreferences: UxPreferences = UxPreferences.DEFAULT
        private set

    /**
     * Single source of truth for whether translated text should currently be displayed on screen:
     * - [AltDisplayMode.DEFAULT_TRANSLATED_ALT_ORIGINAL]: translated normally, original when holding Alt.
     * - [AltDisplayMode.DEFAULT_ORIGINAL_ALT_TRANSLATED]: original normally, translated when holding Alt.
     */
    @JvmOverloads
    fun shouldDisplayTranslation(
        altDown: Boolean = PlatformInputBridge.isAltDown(),
        keepOriginalPeek: Boolean = InlineAnnotationOverlay.isKeepOriginalPeekActive(),
    ): Boolean {
        if (keepOriginalPeek || dev.vibetranslate.common.ux.HudAltInspectController.isInspectScreenOpen()) return false
        return when (uxPreferences.altDisplayMode) {
            AltDisplayMode.DEFAULT_TRANSLATED_ALT_ORIGINAL -> !altDown
            AltDisplayMode.DEFAULT_ORIGINAL_ALT_TRANSLATED -> altDown
        }
    }

    /**
     * Single source of truth for whether original text is currently displayed & directly draggable
     * for word annotation in ChatScreen without needing to hold Alt.
     */
    fun isOriginalAnnotationActive(altDown: Boolean = PlatformInputBridge.isAltDown()): Boolean {
        return !shouldDisplayTranslation(altDown = altDown)
    }

    fun updateUxPreferences(updated: UxPreferences) {
        val clamped = updated.clamped()
        uxPreferences = clamped
        if (::uxPreferencesStore.isInitialized) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                uxPreferencesStore.save(clamped)
            }
        }
        InboundChatHook.syncChatAltPeek()
    }
    lateinit var p2pIdentity: P2pSigningIdentity
        private set
    lateinit var localPeerId: String
        private set
    lateinit var p2pMesh: BoundaryP2pMeshService
        private set
    lateinit var credentialStore: CredentialStore
        private set
    lateinit var httpTransport: JdkHttpClientTransport
        private set
    lateinit var pkceAuthenticator: LoopbackPkceAuthenticator
        private set
    lateinit var profiler: UserLanguageProfiler
        private set
    lateinit var guard: DoNotTranslateGuard
        private set
    lateinit var l1Cache: L1TranslationCache
        private set
    lateinit var decisionEngine: AdaptiveVibeDecisionEngine
        private set
    lateinit var jevEngine: JevDecisionEngine
        private set
    lateinit var waterfallRouter: WaterfallTranslationRouter
        private set
    lateinit var coordinator: TranslationCoordinator
        private set
    lateinit var packBoundary: TranslationBoundary
        private set

    val epochManager = SessionEpochManager()

    @Volatile
    private var currentWorldBoundary: TranslationBoundary? = null

    @Volatile
    private var lastLevelRef: Any? = null

    @Volatile
    private var lastSyncedEnvToken: String = ""

    @Volatile
    private var lastPlayerSyncMs: Long = 0L

    @Volatile
    private var lastLocaleCode: String = ""

    fun ensureBootstrapped() {
        if (bootCompleted) return
        synchronized(this) {
            if (bootCompleted) return
            try {
                bootstrapInternal()
            } catch (t: Throwable) {
                diagnostics.recordHookError("RuntimeBootstrap", t)
                if (!bootErrorLogged) {
                    bootErrorLogged = true
                    VibeTranslateClient.logger.error("[Vibe Translate] Failed to bootstrap ClientSessionRuntime", t)
                }
                throw t
            }
        }
    }

    fun recordHookErrorSafely(surface: String, throwable: Throwable) {
        runCatching { diagnostics.recordHookError(surface, throwable) }
    }

    fun layoutDiagnosticsPathOrNull(): Path? {
        return if (::configRoot.isInitialized) {
            configRoot.resolve("layout-diagnostics.log")
        } else {
            null
        }
    }

    private fun bootstrapInternal() {
        val mc = Minecraft.getInstance()
        val gameDir = mc?.gameDirectory?.toPath() ?: Path.of(".")
        configRoot = gameDir.resolve("config").resolve(VibeTranslateCore.MOD_ID)
        uxPreferencesStore = UxPreferencesStore(configRoot)
        uxPreferences = uxPreferencesStore.load()
        p2pIdentity = P2pSigningIdentity.loadOrCreate(configRoot)
        localPeerId = p2pIdentity.peerId
        p2pMesh = BoundaryP2pMeshService(
            scope = scope,
            identity = p2pIdentity,
            diagnostics = diagnostics,
            onRemoteTermMerged = { boundary, term ->
                l1Cache.invalidateMatchingTerm(boundary.key, term)
                val store = getOrCreateL2Store(boundary.key)
                val crowdSnap = boundary.crowdsourced.snapshot()
                scope.launchIo {
                    store.saveCrowdsourcedGlossary(crowdSnap)
                    store.invalidateMatchingTerm(term)
                }
                InboundChatHook.retranslateMatchingTerm(term)
            },
        )

        credentialStore = CredentialStore(configRoot)
        httpTransport = JdkHttpClientTransport()
        pkceAuthenticator = LoopbackPkceAuthenticator(httpTransport, credentialStore)

        val initialMcLang = runCatching { mc?.languageManager?.selected }.getOrNull() ?: "en_us"
        lastLocaleCode = initialMcLang
        profiler = UserLanguageProfiler(
            osLocaleRaw = Locale.getDefault().toLanguageTag(),
            mcLocaleRaw = initialMcLang,
        )
        guard = DoNotTranslateGuard()
        l1Cache = L1TranslationCache(maxEntries = 12_288)

        val localHeuristic = LocalHeuristicDecisionEngine(guard)
        val recoveryNotified = ConcurrentHashMap.newKeySet<String>()
        jevEngine = JevDecisionEngine(
            httpTransport = httpTransport,
            bearerTokenProvider = { credentialStore.getValidToken(AuthProviderId.TOKENDANCE) },
            onRecoveryAction = { action ->
                if (action == "reauthorize_api_key") {
                    credentialStore.removeCredential(AuthProviderId.TOKENDANCE)
                }
                if (recoveryNotified.add(action)) {
                    val notice = when (action) {
                        "reauthorize_api_key" ->
                            "[Vibe] 词元跳动 Key 已失效或过期，已自动回退至本地决策引擎，可在三空格面板选择「连接词元跳动」重新授权。"
                        "top_up_balance" ->
                            "[Vibe] 词元跳动账户余额不足，已无感回退至本地离线决策（免费翻译不受影响）。"
                        "api_key_quota" ->
                            "[Vibe] 词元跳动 Key 已达额度上限，已无感回退至本地离线决策（免费翻译不受影响）。"
                        else -> null
                    }
                    if (notice != null) {
                        InboundChatHook.postInternalSystemNotice(
                            Component.literal(notice).withStyle(ChatFormatting.YELLOW),
                        )
                    }
                }
            },
            diagnostics = diagnostics,
        )
        decisionEngine = AdaptiveVibeDecisionEngine(
            jevEngine = jevEngine,
            fallbackEngine = localHeuristic,
            hasActiveToken = { credentialStore.getValidToken(AuthProviderId.TOKENDANCE) != null },
        )

        // Bulk text translation stays 100% free (OpenRouter :free pool + keyless Tier 1 waterfall).
        // TokenDance PKCE intentionally powers ONLY free System 1 (`ateve-jev-v1` / `bocha-jev-v1`).
        waterfallRouter = WaterfallTranslationRouter(
            slots = listOf(
                ManagedProviderSlot(
                    provider = AuthenticatedLlmTranslateProvider.openRouterFree(credentialStore, httpTransport),
                    circuitBreaker = CircuitBreaker(failureThreshold = 3, openCooldownMillis = 30_000L),
                    rateLimiter = TokenBucketRateLimiter(capacity = 25.0, refillPerSecond = 6.0),
                ),
                ManagedProviderSlot(
                    provider = BilibiliIndexTranslateProvider(
                        httpTransport = httpTransport,
                        modelName = BilibiliIndexTranslateProvider.DEFAULT_MODEL_9B,
                        id = "bilibili_index_9b",
                    ),
                    circuitBreaker = CircuitBreaker(failureThreshold = 3, openCooldownMillis = 45_000L),
                    rateLimiter = TokenBucketRateLimiter(capacity = 32.0, refillPerSecond = 8.0),
                ),
                ManagedProviderSlot(
                    provider = BilibiliIndexTranslateProvider(
                        httpTransport = httpTransport,
                        modelName = BilibiliIndexTranslateProvider.FAST_MODEL_2B,
                        id = "bilibili_index_2b",
                    ),
                    circuitBreaker = CircuitBreaker(failureThreshold = 3, openCooldownMillis = 45_000L),
                    rateLimiter = TokenBucketRateLimiter(capacity = 40.0, refillPerSecond = 12.0),
                ),
                ManagedProviderSlot(
                    provider = MicrosoftEdgeTranslateProvider(httpTransport),
                    circuitBreaker = CircuitBreaker(failureThreshold = 3, openCooldownMillis = 45_000L),
                    rateLimiter = TokenBucketRateLimiter(capacity = 40.0, refillPerSecond = 12.0),
                ),
                ManagedProviderSlot(
                    provider = GoogleGtxTranslateProvider(httpTransport),
                    circuitBreaker = CircuitBreaker(failureThreshold = 3, openCooldownMillis = 60_000L),
                    rateLimiter = TokenBucketRateLimiter(capacity = 25.0, refillPerSecond = 6.0),
                ),
                ManagedProviderSlot(
                    provider = MyMemoryTranslateProvider(httpTransport),
                    circuitBreaker = CircuitBreaker(failureThreshold = 2, openCooldownMillis = 90_000L),
                    rateLimiter = TokenBucketRateLimiter(capacity = 10.0, refillPerSecond = 1.5),
                ),
            ),
            diagnostics = diagnostics,
        )

        val scheduler = MicroBatchScheduler(
            scope = scope,
            router = waterfallRouter,
            windowMillis = 95L,
            maxBatchSize = 16,
        )

        coordinator = TranslationCoordinator(
            scope = scope,
            profiler = profiler,
            guard = guard,
            l1Cache = l1Cache,
            l2StoreProvider = ::getOrCreateL2Store,
            decisionEngine = decisionEngine,
            batchScheduler = scheduler,
            epochManager = epochManager,
            onBoundaryTransition = { key, newState, dominant ->
                diagnostics.recordEvent(
                    category = DiagnosticsEventCategory.BOUNDARY,
                    level = "INFO",
                    summary = "${key.id} PROBING -> $newState (dominant=$dominant)",
                )
                VibeTranslateClient.logger.info(
                    "[Vibe Translate] Boundary {} transitioned PROBING -> {} (dominant={})",
                    key.id,
                    newState,
                    dominant,
                )
            },
            diagnostics = diagnostics,
        )

        val packKey = BoundaryKey.forModpack(collectLoadedModSignatures())
        packBoundary = loadBoundary(packKey)

        bootCompleted = true
        diagnostics.recordEvent(
            category = DiagnosticsEventCategory.BOUNDARY,
            level = "INFO",
            summary = "Runtime bootstrapped (${packKey.id}, state=${packBoundary.state})",
            detail = "route=${httpTransport.describeRoutingSummary()}",
        )
        VibeTranslateClient.logger.info(
            "[Vibe Translate] Session runtime ready (modpack boundary: {}, configRoot: {})",
            packKey.id,
            configRoot.toAbsolutePath(),
        )
    }

    /**
     * Zero-allocation hot-path accessor for active world/server boundary.
     * Periodic locale/player syncing runs at 20Hz via [onClientTickSync], keeping per-frame calls ~3ns.
     */
    fun activeDynamicBoundary(): TranslationBoundary {
        if (bootCompleted) {
            val mc = Minecraft.getInstance()
            val level = mc?.level
            if (level != null && level === lastLevelRef) {
                currentWorldBoundary?.let { return it }
            }
        }
        return syncActiveDynamicBoundaryFull()
    }

    /**
     * Called once per client tick (20Hz) from `HudOverlayMixin#tick` to detect locale changes,
     * server/world transitions, and refresh online player name shields every 3 seconds.
     */
    fun onClientTickSync() {
        if (!bootCompleted) return
        syncActiveDynamicBoundaryFull()
    }

    private fun syncActiveDynamicBoundaryFull(): TranslationBoundary {
        ensureBootstrapped()
        val mc = Minecraft.getInstance() ?: return packBoundary

        // 1. Sync MC language change if user switched resource language
        val selectedLang = mc.languageManager?.selected
        if (!selectedLang.isNullOrBlank() && selectedLang != lastLocaleCode) {
            lastLocaleCode = selectedLang
            profiler.updateLocales(mcLocaleRaw = selectedLang)
            ClientLanguageHook.clearDynamicOverrides()
            diagnostics.recordEvent(
                category = DiagnosticsEventCategory.BOUNDARY,
                level = "INFO",
                summary = "MC locale changed -> $selectedLang (preferred=${profiler.preferredLanguage()})",
            )
        }

        // 2. Determine current environment signature
        val level = mc.level
        if (level == null) {
            lastLevelRef = null
            if (lastSyncedEnvToken.isNotEmpty()) {
                onSessionDisconnected()
            }
            return packBoundary
        }

        val serverData = mc.currentServer
        val singleplayerSrv = mc.singleplayerServer
        val envToken = when {
            serverData != null -> "mp:${serverData.ip}"
            singleplayerSrv != null -> "sp:${singleplayerSrv.worldData.levelName}"
            else -> "local:client_world"
        }

        if (envToken != lastSyncedEnvToken) {
            val prevBoundary = currentWorldBoundary
            if (prevBoundary != null) {
                persistBoundaryStateAsync(prevBoundary)
            }
            epochManager.advanceEpoch()
            val newKey = when {
                serverData != null -> BoundaryKey.forServer(serverData.ip)
                singleplayerSrv != null -> BoundaryKey.forSingleplayerWorld(singleplayerSrv.worldData.levelName)
                else -> BoundaryKey.forSingleplayerWorld("client_world")
            }
            val loaded = loadBoundary(newKey)
            currentWorldBoundary = loaded
            lastSyncedEnvToken = envToken
            lastPlayerSyncMs = 0L
            p2pMesh.attachToBoundary(loaded)
            diagnostics.recordEvent(
                category = DiagnosticsEventCategory.BOUNDARY,
                level = "INFO",
                summary = "Switched boundary -> ${newKey.id} (${loaded.state}, dom=${loaded.dominantLanguage})",
            )
            VibeTranslateClient.logger.info("[Vibe Translate] Switched active boundary -> {}", newKey.id)
        }
        lastLevelRef = level

        // 3. Refresh online player list at most once every 3 seconds
        val now = System.currentTimeMillis()
        if (now - lastPlayerSyncMs >= 3_000L) {
            lastPlayerSyncMs = now
            syncOnlinePlayers(mc)
        }

        return currentWorldBoundary ?: packBoundary
    }

    fun getOrCreateL2Store(key: BoundaryKey): L2BoundaryStore {
        if (!::configRoot.isInitialized) {
            ensureBootstrapped()
        }
        return l2Stores.computeIfAbsent(key) { L2BoundaryStore(configRoot, it) }
    }

    fun persistBoundaryStateAsync(boundary: TranslationBoundary) {
        val store = getOrCreateL2Store(boundary.key)
        val profileSnap = boundary.toProfile()
        val crowdSnap = boundary.crowdsourced.snapshot()
        scope.launchIo {
            store.saveProfile(profileSnap)
            store.saveGlossary(boundary.glossary)
            store.saveCrowdsourcedGlossary(crowdSnap)
        }
    }

    /**
     * Called immediately after a user submits, votes on, or hides an inline annotation:
     * invalidates matching L1/L2 cache entries, persists crowdsourced glossary asynchronously,
     * and refreshes matching visible chat lines on the spot!
     */
    fun onAnnotationMutated(boundary: TranslationBoundary, term: String) {
        val l1Evicted = l1Cache.invalidateMatchingTerm(boundary.key, term)
        val store = getOrCreateL2Store(boundary.key)
        val crowdSnap = boundary.crowdsourced.snapshot()
        scope.launchIo {
            store.saveCrowdsourcedGlossary(crowdSnap)
            store.invalidateMatchingTerm(term)
        }
        p2pMesh.broadcastTermEntry(boundary, term)
        InboundChatHook.retranslateMatchingTerm(term)
        diagnostics.recordEvent(
            category = DiagnosticsEventCategory.UX,
            level = "INFO",
            summary = "Annotation updated for '$term' (evicted $l1Evicted L1 entries)",
        )
    }

    fun clearAllVolatileCaches() {
        ensureBootstrapped()
        l1Cache.clear()
        ClientLanguageHook.clearDynamicOverrides()
        diagnostics.recordEvent(
            category = DiagnosticsEventCategory.UX,
            level = "INFO",
            summary = "Cleared L1 memory cache & ClientLanguage overlay",
        )
    }

    fun resetActiveBoundaryToProbing(): String {
        ensureBootstrapped()
        val current = currentWorldBoundary ?: packBoundary
        val fresh = TranslationBoundary(
            key = current.key,
            initialProfile = null,
            glossary = current.glossary,
            crowdsourced = current.crowdsourced,
            guard = guard,
        )
        if (currentWorldBoundary != null) {
            currentWorldBoundary = fresh
        } else {
            packBoundary = fresh
        }
        l1Cache.invalidateBoundary(current.key)
        persistBoundaryStateAsync(fresh)
        diagnostics.recordEvent(
            category = DiagnosticsEventCategory.BOUNDARY,
            level = "INFO",
            summary = "Reset boundary ${current.key.id} -> PROBING",
        )
        return current.key.id
    }

    fun forceActivateCurrentBoundary(): String {
        ensureBootstrapped()
        val current = currentWorldBoundary ?: packBoundary
        val userLang = profiler.preferredLanguage()
        current.forceActivate(userPreferredLang = userLang)
        persistBoundaryStateAsync(current)
        diagnostics.recordEvent(
            category = DiagnosticsEventCategory.BOUNDARY,
            level = "INFO",
            summary = "Force-activated ${current.key.id} -> ACTIVE (dominant=${current.dominantLanguage})",
        )
        return "${current.key.id} (dominant=${current.dominantLanguage})"
    }

    fun buildEnvironmentSnapshot(): EnvironmentDiagnosticSnapshot {
        ensureBootstrapped()
        val active = currentWorldBoundary ?: packBoundary
        val activeStore = getOrCreateL2Store(active.key)
        val packStore = getOrCreateL2Store(packBoundary.key)

        return EnvironmentDiagnosticSnapshot(
            modVersion = resolveModVersion(),
            platformName = VibeTranslateClient.activePlatformName,
            mcVersion = resolveMcVersion(),
            javaVersion = "${System.getProperty("java.version")} (${System.getProperty("java.vendor")})",
            osName = "${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})",
            osLocale = Locale.getDefault().toLanguageTag(),
            mcLocale = lastLocaleCode.ifBlank { "unknown" },
            preferredLanguage = profiler.preferredLanguage(),
            detectedProxy = httpTransport.describeRoutingSummary(),
            sessionEpoch = epochManager.currentEpoch(),
            l1Entries = l1Cache.size(),
            l1Hits = diagnostics.l1Hits.get(),
            l1Misses = diagnostics.l1Misses.get(),
            l2Hits = diagnostics.l2Hits.get(),
            bypassedCount = diagnostics.bypassedCount.get(),
            tokenDanceConnected = credentialStore.getValidToken(AuthProviderId.TOKENDANCE) != null,
            openRouterConnected = credentialStore.getValidToken(AuthProviderId.OPENROUTER) != null,
            developerMode = developerModeEnabled,
            liveTraceEnabled = diagnostics.liveTraceEnabled,
            activeBoundary = BoundaryDiagnosticSnapshot(
                boundaryId = active.key.id,
                state = active.state.name,
                dominantLanguage = active.dominantLanguage,
                archetype = active.archetype.name,
                outboundPolicy = active.outboundPolicy.name,
                sampleCount = active.sampleCount,
                necessityScore = active.necessityScore,
                l2EntryCount = runCatching { activeStore.entryCount() }.getOrDefault(0),
                directoryPath = activeStore.directory.toAbsolutePath().toString(),
            ),
            packBoundary = BoundaryDiagnosticSnapshot(
                boundaryId = packBoundary.key.id,
                state = packBoundary.state.name,
                dominantLanguage = packBoundary.dominantLanguage,
                archetype = packBoundary.archetype.name,
                outboundPolicy = packBoundary.outboundPolicy.name,
                sampleCount = packBoundary.sampleCount,
                necessityScore = packBoundary.necessityScore,
                l2EntryCount = runCatching { packStore.entryCount() }.getOrDefault(0),
                directoryPath = packStore.directory.toAbsolutePath().toString(),
            ),
        )
    }

    /**
     * Generates a sanitized Markdown diagnostics report on Dispatchers.IO and reveals it
     * highlighted in Windows File Explorer / macOS Finder / Linux file manager.
     */
    fun exportDiagnosticsReportAsync(
        revealInOs: Boolean = true,
        onComplete: ((Path?, Boolean, String?) -> Unit)? = null,
    ) {
        ensureBootstrapped()
        scope.launch(Dispatchers.IO) {
            try {
                val env = buildEnvironmentSnapshot()
                val providers = diagnostics.snapshotProviders(waterfallRouter.orderedSlots)
                val reportFile = diagnostics.writeMarkdownReport(configRoot, env, providers)
                val revealed = if (revealInOs) DiagnosticsRecorder.revealFileInOsExplorer(reportFile) else false
                onComplete?.invoke(reportFile, revealed, null)
            } catch (t: Throwable) {
                diagnostics.recordHookError("DiagnosticsExport", t)
                onComplete?.invoke(null, false, t.message ?: t::class.java.simpleName)
            }
        }
    }

    /**
     * Runs a live asynchronous connectivity & latency probe against Proxy, Bilibili 9B,
     * Edge Translate, Google GTX, and (when authenticated) TokenDance Jev (`ateve-jev-v1`).
     */
    fun runConnectivityProbeAsync(
        onComplete: ((List<ProbeResult>) -> Unit)? = null,
    ) {
        ensureBootstrapped()
        if (probeInProgress) return
        probeInProgress = true

        scope.launch(Dispatchers.IO) {
            try {
                val results = ArrayList<ProbeResult>()

                // 1. Proxy routing mode
                val proxyDesc = httpTransport.describeRoutingSummary()
                results.add(ProbeResult("Proxy Route", true, 0L, proxyDesc))

                // 2. Bilibili Index-Translate-9B live test
                results.add(
                    probeStep("Bilibili 9B") {
                        val provider = BilibiliIndexTranslateProvider(
                            httpTransport = httpTransport,
                            modelName = BilibiliIndexTranslateProvider.DEFAULT_MODEL_9B,
                            id = "probe_bilibili_9b",
                        )
                        val out = withTimeout(7_000L) {
                            provider.translateBatch(
                                ProviderBatchRequest(
                                    texts = listOf("Hello world"),
                                    sourceLang = "en",
                                    targetLang = "zh",
                                ),
                            )
                        }
                        "OK -> ${out.firstOrNull().orEmpty().take(32)}"
                    },
                )

                // 3. Microsoft Edge Translate auth+request
                results.add(
                    probeStep("Edge Translate") {
                        val resp = httpTransport.execute(
                            HttpRequestSpec(
                                method = "GET",
                                url = "https://edge.microsoft.com/translate/auth",
                                timeoutMillis = 5_000L,
                            ),
                        )
                        if (!resp.isSuccess) error("HTTP ${resp.statusCode}")
                        "Auth JWT HTTP ${resp.statusCode}"
                    },
                )

                // 4. Google GTX reachability
                results.add(
                    probeStep("Google GTX") {
                        val resp = httpTransport.execute(
                            HttpRequestSpec(
                                method = "GET",
                                url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=zh-CN&dt=t&q=Hello",
                                timeoutMillis = 5_000L,
                            ),
                        )
                        if (!resp.isSuccess) error("HTTP ${resp.statusCode}")
                        "HTTP ${resp.statusCode}"
                    },
                )

                // 5. TokenDance Jev (if connected)
                val hasTd = credentialStore.getValidToken(AuthProviderId.TOKENDANCE) != null
                if (hasTd) {
                    results.add(
                        probeStep("TokenDance Jev") {
                            val dec = jevEngine.evaluateOutbound(
                                OutboundContext(
                                    draft = "你好，一起打龙吗",
                                    recentChatMessages = listOf("Anyone want to fight the dragon?"),
                                    boundaryDominantLang = "en",
                                    boundaryArchetype = BoundaryArchetype.VANILLA_SURVIVAL,
                                    userPrimaryLang = "zh",
                                ),
                            )
                            "OK action=${dec.action} prob=${"%.2f".format(dec.shouldTranslateProbability)}"
                        },
                    )
                } else {
                    results.add(ProbeResult("TokenDance Jev", true, 0L, "未连接（当前使用离线本地决策）"))
                }

                diagnostics.updateProbeResults(results)
                onComplete?.invoke(results)
            } finally {
                probeInProgress = false
            }
        }
    }

    private suspend fun probeStep(target: String, block: suspend () -> String): ProbeResult {
        val startNs = System.nanoTime()
        return try {
            val detail = block()
            val ms = (System.nanoTime() - startNs) / 1_000_000L
            ProbeResult(target = target, ok = true, latencyMs = ms, detail = detail)
        } catch (t: Throwable) {
            val ms = (System.nanoTime() - startNs) / 1_000_000L
            ProbeResult(
                target = target,
                ok = false,
                latencyMs = ms,
                detail = t.message ?: t::class.java.simpleName,
            )
        }
    }

    private fun resolveMcVersion(): String {
        return runCatching {
            //? if >=1.21.11 {
            SharedConstants.getCurrentVersion().name()
            //?}
            //? if <=1.21.4 {
            /*SharedConstants.getCurrentVersion().name
            *///?}
        }.getOrDefault("unknown")
    }

    private fun resolveModVersion(): String {
        return runCatching {
            //? if fabric {
            FabricLoader.getInstance().getModContainer(VibeTranslateCore.MOD_ID)
                .map { it.metadata.version.friendlyString }
                .orElse("0.1.0")
            //?}
            //? if neoforge {
            /*ModList.get().getModContainerById(VibeTranslateCore.MOD_ID)
                .map { it.modInfo.version.toString() }
                .orElse("0.1.0")
            *///?}
            //? if forge {
            /*ModList.get().getModContainerById(VibeTranslateCore.MOD_ID)
                .map { it.modInfo.version.toString() }
                .orElse("0.1.0")
            *///?}
        }.getOrDefault("0.1.0")
    }

    private fun onSessionDisconnected() {
        val prev = currentWorldBoundary
        currentWorldBoundary = null
        lastSyncedEnvToken = ""
        epochManager.advanceEpoch()
        HudCompanionOverlay.clearIfActive()
        guard.updateOnlinePlayers(emptyList())
        if (::p2pMesh.isInitialized) {
            p2pMesh.attachToBoundary(null)
        }
        if (prev != null) {
            persistBoundaryStateAsync(prev)
        }
    }

    private fun loadBoundary(key: BoundaryKey): TranslationBoundary {
        val store = getOrCreateL2Store(key)
        val savedProfile = store.loadProfile()
        val savedGlossary = store.loadGlossary()
        val savedCrowdsourced = store.loadCrowdsourcedGlossary()
        val peerId = if (::localPeerId.isInitialized) localPeerId else P2pSigningIdentity.generateEphemeral().peerId
        return TranslationBoundary(
            key = key,
            initialProfile = savedProfile,
            glossary = savedGlossary,
            crowdsourced = BoundaryCrowdsourcedStore(localPeerId = peerId, initialSnapshot = savedCrowdsourced),
            guard = guard,
        )
    }

    private fun syncOnlinePlayers(mc: Minecraft) {
        val names = LinkedHashSet<String>()
        runCatching { mc.user?.name }.getOrNull()?.takeIf { it.isNotBlank() }?.let { names.add(it) }
        mc.player?.gameProfile?.let { profile ->
            //? if >=1.21.11 {
            val selfName = profile.name()
            //?}
            //? if <=1.21.4 {
            /*val selfName = profile.name
            *///?}
            if (!selfName.isNullOrBlank()) names.add(selfName)
        }
        val conn = mc.connection
        if (conn != null) {
            for (info in conn.onlinePlayers) {
                val profile = info.profile ?: continue
                //? if >=1.21.11 {
                val name = profile.name()
                //?}
                //? if <=1.21.4 {
                /*val name = profile.name
                *///?}
                if (!name.isNullOrBlank()) {
                    names.add(name)
                }
            }
        }
        if (names.isNotEmpty()) {
            guard.updateOnlinePlayers(names.toList())
        }
    }

    private fun collectLoadedModSignatures(): List<String> {
        return runCatching {
            //? if fabric {
            FabricLoader.getInstance().allMods.map { mod ->
                "${mod.metadata.id}@${mod.metadata.version.friendlyString}"
            }
            //?}
            //? if neoforge {
            /*ModList.get().mods.map { mod ->
                "${mod.modId}@${mod.version}"
            }
            *///?}
            //? if forge {
            /*ModList.get().mods.map { mod ->
                "${mod.modId}@${mod.version}"
            }
            *///?}
        }.getOrDefault(listOf("minecraft"))
    }

    private fun CoroutineScope.launchIo(block: suspend () -> Unit) {
        this.launch(Dispatchers.IO) {
            runCatching { block() }
        }
    }
}
