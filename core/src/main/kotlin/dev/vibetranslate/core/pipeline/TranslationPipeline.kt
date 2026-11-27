package dev.vibetranslate.core.pipeline

import dev.vibetranslate.core.boundary.BoundaryKey
import dev.vibetranslate.core.boundary.BoundaryState
import dev.vibetranslate.core.boundary.TranslationBoundary
import dev.vibetranslate.core.cache.L1TranslationCache
import dev.vibetranslate.core.cache.L2BoundaryStore
import dev.vibetranslate.core.cache.TranslationCacheKey
import dev.vibetranslate.core.diag.DiagnosticsEventCategory
import dev.vibetranslate.core.diag.DiagnosticsRecorder
import dev.vibetranslate.core.glossary.AnnotationKind
import dev.vibetranslate.core.model.BoundaryArchetype
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.TextImportance
import dev.vibetranslate.core.model.VibeTone
import dev.vibetranslate.core.provider.ProviderBatchRequest
import dev.vibetranslate.core.provider.WaterfallTranslationRouter
import dev.vibetranslate.core.vibe.BoundarySampleContext
import dev.vibetranslate.core.vibe.FastLanguageDetector
import dev.vibetranslate.core.vibe.QualityCheckContext
import dev.vibetranslate.core.vibe.UserLanguageProfiler
import dev.vibetranslate.core.vibe.VibeDecisionEngine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Monotonic session epoch preventing stale asynchronous callbacks from polluting a newly joined server/world.
 */
class SessionEpochManager {
    private val counter = AtomicLong(1L)

    fun currentEpoch(): Long = counter.get()

    fun advanceEpoch(): Long = counter.incrementAndGet()

    /**
     * Static modpack (`pack:`) translations remain valid across world switches;
     * `server:` and `world:` callbacks must match the current epoch.
     */
    fun isCallbackValid(capturedEpoch: Long, boundaryKey: BoundaryKey): Boolean {
        return boundaryKey.isStaticPack || capturedEpoch == counter.get()
    }
}

/**
 * 80-150ms sliding/tumbling micro-batch aggregator coalescing short strings by `(boundary, srcLang, tgtLang)`.
 */
class MicroBatchScheduler(
    private val scope: CoroutineScope,
    private val router: WaterfallTranslationRouter,
    private val windowMillis: Long = 100L,
    private val maxBatchSize: Int = 16,
) {
    init {
        require(windowMillis in 10L..1_000L) { "windowMillis out of bounds" }
        require(maxBatchSize >= 1) { "maxBatchSize must be >= 1" }
    }

    private data class BucketKey(
        val boundaryKey: BoundaryKey,
        val sourceLang: String,
        val targetLang: String,
    )

    private class PendingBucket(
        val archetype: BoundaryArchetype,
        val vibeTone: VibeTone,
        val glossarySnapshot: Map<String, String>,
    ) {
        val items = LinkedHashMap<String, CompletableDeferred<String>>() // template -> deferred
        var timerJob: Job? = null
    }

    private val mutex = Mutex()
    private val buckets = HashMap<BucketKey, PendingBucket>()

    suspend fun enqueue(
        boundaryKey: BoundaryKey,
        sourceLang: String,
        targetLang: String,
        normalizedTemplate: String,
        archetype: BoundaryArchetype = BoundaryArchetype.VANILLA_SURVIVAL,
        vibeTone: VibeTone = VibeTone.CASUAL_GAMER,
        glossaryHints: Map<String, String> = emptyMap(),
    ): String {
        var batchToFlushNow: Pair<BucketKey, PendingBucket>? = null
        val deferred = mutex.withLock {
            val key = BucketKey(boundaryKey, Languages.normalize(sourceLang), Languages.normalize(targetLang))
            val bucket = buckets.getOrPut(key) {
                PendingBucket(archetype, vibeTone, glossaryHints)
            }
            val existing = bucket.items[normalizedTemplate]
            if (existing != null) {
                return@withLock existing
            }

            val created = CompletableDeferred<String>()
            bucket.items[normalizedTemplate] = created

            if (bucket.items.size >= maxBatchSize) {
                bucket.timerJob?.cancel(null)
                buckets.remove(key)
                batchToFlushNow = key to bucket
            } else if (bucket.timerJob == null) {
                bucket.timerJob = scope.launch {
                    delay(windowMillis)
                    val ready = mutex.withLock { buckets.remove(key) }
                    if (ready != null) {
                        dispatchBucket(key, ready)
                    }
                }
            }
            created
        }

        batchToFlushNow?.let { (key, ready) ->
            scope.launch { dispatchBucket(key, ready) }
        }

        return deferred.await()
    }

    private suspend fun dispatchBucket(key: BucketKey, bucket: PendingBucket) {
        val templates = bucket.items.keys.toList()
        if (templates.isEmpty()) return
        try {
            val outcome = router.translateBatch(
                ProviderBatchRequest(
                    texts = templates,
                    sourceLang = key.sourceLang,
                    targetLang = key.targetLang,
                    archetype = bucket.archetype,
                    vibeTone = bucket.vibeTone,
                    glossaryHints = bucket.glossarySnapshot,
                ),
            )
            templates.forEachIndexed { idx, tpl ->
                bucket.items[tpl]?.complete(outcome.translations[idx])
            }
        } catch (t: Throwable) {
            bucket.items.values.forEach { it.completeExceptionally(t) }
        }
    }
}

/**
 * End-to-end Zero-Blocking Translation Coordinator bridging System 0, Boundary L1/L2, System 1, and System 2.
 *
 * Guarantee (Iron Rule #5): [resolveSyncOrEnqueue] performs ONLY local memory operations (<0.05ms)
 * and immediately returns the original string on cache miss while scheduling background translation.
 */
class TranslationCoordinator(
    private val scope: CoroutineScope,
    val profiler: UserLanguageProfiler,
    val guard: DoNotTranslateGuard,
    val l1Cache: L1TranslationCache,
    private val l2StoreProvider: (BoundaryKey) -> L2BoundaryStore,
    val decisionEngine: VibeDecisionEngine,
    private val batchScheduler: MicroBatchScheduler,
    val epochManager: SessionEpochManager = SessionEpochManager(),
    private val onBoundaryTransition: ((BoundaryKey, BoundaryState, String) -> Unit)? = null,
    private val diagnostics: DiagnosticsRecorder? = null,
) {
    companion object {
        private val AST_MARKER_REGEX = Regex("""⟦\d+⟧""")
        private val LEADING_AST_MARKER_REGEX = Regex("""^(⟦\d+⟧)""")
        private val TOKEN_STRIP_REGEX = Regex("""⟦\d+⟧|§[PCMG]\d+§|§[0-9a-fk-orxA-FK-ORX]""")
    }

    sealed interface SyncResolution<out T> {
        data class Bypassed<T>(val original: T) : SyncResolution<T>
        data class Hit<T>(val translated: T) : SyncResolution<T>
        data class MissPending<T>(val fallbackOriginal: T) : SyncResolution<T>
    }

    private val inFlightWaiters = ConcurrentHashMap<TranslationCacheKey, CopyOnWriteArrayList<(String) -> Unit>>()

    fun resolveSyncOrEnqueue(
        boundary: TranslationBoundary,
        rawText: String,
        importance: TextImportance = TextImportance.STANDARD_UI,
        allowBoundaryProbing: Boolean = true,
        onTranslatedReady: ((String) -> Unit)? = null,
    ): SyncResolution<String> {
        val targetLang = profiler.preferredLanguage()

        // 1. DORMANT fast-path short-circuit (with passive foreign wake-up for server-authored text)
        if (boundary.isDormant) {
            if (!allowBoundaryProbing) {
                return SyncResolution.Bypassed(rawText)
            }
            val woke = boundary.observeForeignWakeUpWhileDormant(rawText, targetLang)
                ?: return SyncResolution.Bypassed(rawText)
            onBoundaryTransition?.invoke(boundary.key, woke.newState, woke.dominantLanguage)
            val store = l2StoreProvider(boundary.key)
            scope.launch {
                store.saveProfile(boundary.toProfile())
            }
            // Fall through to translate this foreign text immediately!
        }

        // 2. PROBING silent local observation (zero remote calls; ignores vanilla client-localized UI when allowBoundaryProbing=false)
        if (boundary.state == BoundaryState.PROBING) {
            if (!allowBoundaryProbing) {
                return SyncResolution.Bypassed(rawText)
            }
            val transition = boundary.observeSample(rawText, targetLang)
            if (transition != null) {
                onBoundaryTransition?.invoke(boundary.key, transition.newState, transition.dominantLanguage)
                val store = l2StoreProvider(boundary.key)
                val capturedEpoch = epochManager.currentEpoch()
                scope.launch {
                    store.saveProfile(boundary.toProfile())
                    if (transition.newState == BoundaryState.ACTIVE) {
                        runCatching {
                            val vibe = decisionEngine.profileBoundary(
                                BoundarySampleContext(transition.sampledTexts, targetLang),
                            )
                            if (epochManager.isCallbackValid(capturedEpoch, boundary.key)) {
                                boundary.applyVibeProfile(vibe.archetype, vibe.necessityScore)
                                store.saveProfile(boundary.toProfile())
                            }
                        }
                    }
                }
            }
            return SyncResolution.Bypassed(rawText)
        }

        // 3. System 0 Do-Not-Translate Guard + Player Name Shielding
        val guardDecision = guard.inspect(rawText)
        if (guardDecision !is DoNotTranslateGuard.GuardDecision.Proceed) {
            diagnostics?.recordBypassed()
            return SyncResolution.Bypassed(rawText)
        }

        // 4. Glossary immediate checks (per-boundary legacy glossary + personal/consensus crowdsourced annotations)
        if (boundary.glossary.shouldKeepOriginal(rawText) ||
            boundary.glossary.shouldKeepOriginal(guardDecision.maskedText)
        ) {
            diagnostics?.recordBypassed()
            return SyncResolution.Bypassed(rawText)
        }
        (boundary.glossary.findLockedTranslation(rawText)
            ?: boundary.glossary.findLockedTranslation(guardDecision.maskedText))?.let { locked ->
            diagnostics?.recordL1Hit()
            return SyncResolution.Hit(locked)
        }
        val cleanForExactCrowd = AST_MARKER_REGEX.replace(guardDecision.maskedText, "").trim()
        boundary.crowdsourced.findExactLockedTranslation(cleanForExactCrowd, targetLang)?.let { (kind, value) ->
            return when (kind) {
                AnnotationKind.KEEP_ORIGINAL -> {
                    diagnostics?.recordBypassed()
                    SyncResolution.Bypassed(rawText)
                }
                AnnotationKind.TERM_TRANSLATION -> {
                    diagnostics?.recordL1Hit()
                    // Preserve leading AST marker if present (e.g. "⟦0⟧Fixate" -> "⟦0⟧凝视")
                    val prefixMarker = LEADING_AST_MARKER_REGEX.find(guardDecision.maskedText)?.value.orEmpty()
                    val markerCount = AST_MARKER_REGEX.findAll(guardDecision.maskedText).count()
                    if (markerCount <= 1) {
                        SyncResolution.Hit(prefixMarker + value)
                    } else {
                        SyncResolution.Hit(value)
                    }
                }
                AnnotationKind.SOURCE_EXPANSION -> SyncResolution.Bypassed(rawText)
            }
        }

        // 4.5 Deterministic §G0§ shielding for PERSONAL_LOCKED & CONSENSUS crowdsourced terms:
        // guarantees 100% adherence across ALL providers (including prompt-less Edge/Google/MyMemory) with zero L2 race!
        val (glossaryMaskedText, shieldedGlossaryTerms) = boundary.crowdsourced.shieldLockedTerms(
            guardDecision.maskedText,
            targetLang,
        )
        if (shieldedGlossaryTerms.isNotEmpty()) {
            val remainingOutsideTokens = TOKEN_STRIP_REGEX.replace(glossaryMaskedText, "").trim()
            if (remainingOutsideTokens.isEmpty() || !FancyFontNormalizer.containsTranslatableLetter(remainingOutsideTokens)) {
                diagnostics?.recordL1Hit()
                val restoredGlossary = boundary.crowdsourced.restoreLockedTerms(glossaryMaskedText, shieldedGlossaryTerms)
                val fullyRestored = guard.restoreAll(
                    restoredGlossary,
                    guardDecision.shieldedPlayers,
                    guardDecision.shieldedCommands,
                )
                return SyncResolution.Hit(fullyRestored)
            }
        }

        // 5. Language check: skip if text is already in user's preferred language
        val detection = FastLanguageDetector.detect(glossaryMaskedText)
        if (detection.language != Languages.UNKNOWN &&
            detection.confidence >= 0.65 &&
            Languages.isSameLanguageFamily(detection.language, targetLang)
        ) {
            if (shieldedGlossaryTerms.isNotEmpty()) {
                diagnostics?.recordL1Hit()
                val restoredGlossary = boundary.crowdsourced.restoreLockedTerms(glossaryMaskedText, shieldedGlossaryTerms)
                val fullyRestored = guard.restoreAll(
                    restoredGlossary,
                    guardDecision.shieldedPlayers,
                    guardDecision.shieldedCommands,
                )
                return SyncResolution.Hit(fullyRestored)
            }
            diagnostics?.recordBypassed()
            return SyncResolution.Bypassed(rawText)
        }

        val sourceLang = detection.language.takeIf { it != Languages.UNKNOWN }
            ?: boundary.dominantLanguage.takeIf { it != Languages.UNKNOWN }
            ?: Languages.EN

        // 6. Layer 1 Unambiguous Abbreviation Expansion (e.g. `ty` -> `thank you`, `yk` -> `you know`)
        //    + Boundary Source Expansions BEFORE cache lookup so stale mistranslated entries (e.g. `ty -> 型`)
        //    are automatically bypassed and clean expanded templates are shared in L1/L2!
        val expandedBuiltin = GamerSlangGlossary.expandUnambiguousAbbreviations(glossaryMaskedText, sourceLang)
        val expandedText = boundary.crowdsourced.applySourceExpansions(expandedBuiltin, targetLang)

        // System 0 Dynamic Template Normalization + L1 LRU lookup
        val normalized = TemplateNormalizer.normalize(expandedText)
        val cacheKey = TranslationCacheKey(
            boundaryKey = boundary.key,
            sourceLang = Languages.normalize(sourceLang),
            targetLang = Languages.normalize(targetLang),
            normalizedTemplate = normalized.template,
        )

        l1Cache.get(cacheKey)?.let { cachedTemplateTranslation ->
            diagnostics?.recordL1Hit()
            val withArgs = TemplateNormalizer.restore(cachedTemplateTranslation, normalized.arguments)
            val withGlossary = boundary.crowdsourced.restoreLockedTerms(withArgs, shieldedGlossaryTerms)
            val fullyRestored = guard.restoreAll(withGlossary, guardDecision.shieldedPlayers, guardDecision.shieldedCommands)
            return SyncResolution.Hit(fullyRestored)
        }
        diagnostics?.recordL1Miss()

        // 7. Non-blocking background enqueue (deduplicated per CacheKey, fanning out to all callers)
        val capturedEpoch = epochManager.currentEpoch()
        val waiterCallback: ((String) -> Unit)? = if (onTranslatedReady != null) {
            { translatedTemplate ->
                if (epochManager.isCallbackValid(capturedEpoch, boundary.key)) {
                    val withArgs = TemplateNormalizer.restore(translatedTemplate, normalized.arguments)
                    val withGlossary = boundary.crowdsourced.restoreLockedTerms(withArgs, shieldedGlossaryTerms)
                    onTranslatedReady(
                        guard.restoreAll(withGlossary, guardDecision.shieldedPlayers, guardDecision.shieldedCommands),
                    )
                }
            }
        } else {
            null
        }

        var isFirstInitiator = false
        val waiterList = inFlightWaiters.compute(cacheKey) { _, existing ->
            if (existing == null) {
                isFirstInitiator = true
                CopyOnWriteArrayList<((String) -> Unit)>().apply {
                    if (waiterCallback != null) add(waiterCallback)
                }
            } else {
                if (waiterCallback != null) existing.add(waiterCallback)
                existing
            }
        }!!

        if (isFirstInitiator) {
            scope.launch {
                try {
                    processMissAsync(
                        boundary = boundary,
                        cacheKey = cacheKey,
                        normalizedTemplate = normalized.template,
                        importance = importance,
                        waiterList = waiterList,
                    )
                } finally {
                    inFlightWaiters.remove(cacheKey, waiterList)
                }
            }
        }

        return SyncResolution.MissPending(rawText)
    }

    /**
     * Lossless Component AST synchronous lookup or async enqueue (supports per-character RGB gradient coalescing).
     */
    fun <S> resolveAstOrEnqueue(
        boundary: TranslationBoundary,
        rootNode: ComponentAstProjector.AstNode<S>,
        emptyStyle: S,
        mergeStyle: (S, S) -> S,
        gradientAdapter: ComponentAstProjector.GradientAdapter<S>? = null,
        importance: TextImportance = TextImportance.STANDARD_UI,
        allowBoundaryProbing: Boolean = true,
        onAstReady: ((ComponentAstProjector.AstNode<S>) -> Unit)? = null,
    ): SyncResolution<ComponentAstProjector.AstNode<S>> {
        if (boundary.isDormant && !allowBoundaryProbing) return SyncResolution.Bypassed(rootNode)

        val projected = ComponentAstProjector.project(rootNode, emptyStyle, mergeStyle, gradientAdapter)
        if (!projected.hasTranslatableSlots) {
            return SyncResolution.Bypassed(rootNode)
        }

        return when (
            val textRes = resolveSyncOrEnqueue(
                boundary = boundary,
                rawText = projected.encodedText,
                importance = importance,
                allowBoundaryProbing = allowBoundaryProbing,
                onTranslatedReady = if (onAstReady != null) {
                    { translatedEncoded ->
                        onAstReady(ComponentAstProjector.reassemble(projected, translatedEncoded, gradientAdapter))
                    }
                } else {
                    null
                },
            )
        ) {
            is SyncResolution.Bypassed -> SyncResolution.Bypassed(rootNode)
            is SyncResolution.MissPending -> SyncResolution.MissPending(rootNode)
            is SyncResolution.Hit -> SyncResolution.Hit(
                ComponentAstProjector.reassemble(projected, textRes.translated, gradientAdapter),
            )
        }
    }

    private suspend fun processMissAsync(
        boundary: TranslationBoundary,
        cacheKey: TranslationCacheKey,
        normalizedTemplate: String,
        importance: TextImportance,
        waiterList: CopyOnWriteArrayList<(String) -> Unit>,
    ) {
        val l2Store = l2StoreProvider(boundary.key)

        // Check L2 persistent shard before hitting remote network
        val fromL2 = l2Store.get(cacheKey.sourceLang, cacheKey.targetLang, cacheKey.normalizedTemplate)
        if (fromL2 != null) {
            diagnostics?.recordL2Hit()
            l1Cache.put(cacheKey, fromL2)
            for (cb in waiterList) {
                runCatching { cb(fromL2) }
            }
            return
        }

        // Layer 1 expansions already applied prior to cache lookup; collect Layer 2 contextual & glossary hints
        val crowdHints = boundary.crowdsourced.matchingPromptHints(
            texts = listOf(normalizedTemplate),
            targetLang = cacheKey.targetLang,
        )
        val legacyHints = boundary.glossary.matchingEntriesForPrompt(listOf(normalizedTemplate))
        val boundaryHints = LinkedHashMap<String, String>(crowdHints).apply {
            for ((k, v) in legacyHints) putIfAbsent(k, v)
        }
        val glossaryHints = GamerSlangGlossary.matchHints(
            texts = listOf(normalizedTemplate),
            sourceLang = cacheKey.sourceLang,
            targetLang = cacheKey.targetLang,
            boundaryHints = boundaryHints,
        )
        val translatedTemplate = runCatching {
            batchScheduler.enqueue(
                boundaryKey = boundary.key,
                sourceLang = cacheKey.sourceLang,
                targetLang = cacheKey.targetLang,
                normalizedTemplate = normalizedTemplate,
                archetype = boundary.archetype,
                vibeTone = VibeTone.CASUAL_GAMER,
                glossaryHints = glossaryHints,
            )
        }.onFailure { err ->
            diagnostics?.recordEvent(
                category = DiagnosticsEventCategory.PIPELINE,
                level = "WARN",
                summary = "Remote translate failed (${cacheKey.sourceLang}->${cacheKey.targetLang})",
                detail = err.message ?: err::class.java.simpleName,
            )
        }.getOrNull() ?: return

        // High-value lore/book/quest quality check before persisting to L2
        val allowPersistL2 = if (importance == TextImportance.HIGH_VALUE_LORE) {
            val qc = decisionEngine.inspectQuality(
                QualityCheckContext(
                    sourceText = normalizedTemplate,
                    translatedText = translatedTemplate,
                    sourceLang = cacheKey.sourceLang,
                    targetLang = cacheKey.targetLang,
                ),
            )
            qc.isCleanAndFaithful
        } else {
            true
        }

        if (!allowPersistL2) return

        l1Cache.put(cacheKey, translatedTemplate)
        diagnostics?.recordTranslatedSample(normalizedTemplate, translatedTemplate)
        if (importance != TextImportance.EPHEMERAL_HUD) {
            l2Store.put(cacheKey.sourceLang, cacheKey.targetLang, cacheKey.normalizedTemplate, translatedTemplate)
        }

        for (cb in waiterList) {
            runCatching { cb(translatedTemplate) }
        }
    }
}
