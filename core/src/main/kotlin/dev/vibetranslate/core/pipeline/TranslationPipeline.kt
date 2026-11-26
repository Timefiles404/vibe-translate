package dev.vibetranslate.core.pipeline

import dev.vibetranslate.core.boundary.BoundaryKey
import dev.vibetranslate.core.boundary.BoundaryState
import dev.vibetranslate.core.boundary.TranslationBoundary
import dev.vibetranslate.core.cache.L1TranslationCache
import dev.vibetranslate.core.cache.L2BoundaryStore
import dev.vibetranslate.core.cache.TranslationCacheKey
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
                bucket.timerJob?.cancel()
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
) {
    sealed interface SyncResolution<out T> {
        data class Bypassed<T>(val original: T) : SyncResolution<T>
        data class Hit<T>(val translated: T) : SyncResolution<T>
        data class MissPending<T>(val fallbackOriginal: T) : SyncResolution<T>
    }

    private val inFlightKeys = ConcurrentHashMap.newKeySet<TranslationCacheKey>()

    fun resolveSyncOrEnqueue(
        boundary: TranslationBoundary,
        rawText: String,
        importance: TextImportance = TextImportance.STANDARD_UI,
        onTranslatedReady: ((String) -> Unit)? = null,
    ): SyncResolution<String> {
        // 1. DORMANT fast-path short-circuit (0 allocations)
        if (boundary.isDormant) {
            return SyncResolution.Bypassed(rawText)
        }

        val targetLang = profiler.preferredLanguage()

        // 2. PROBING silent local observation (zero remote calls)
        if (boundary.state == BoundaryState.PROBING) {
            val transition = boundary.observeSample(rawText, targetLang)
            if (transition != null) {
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
            return SyncResolution.Bypassed(rawText)
        }

        // 4. Glossary immediate checks
        if (boundary.glossary.shouldKeepOriginal(rawText)) {
            return SyncResolution.Bypassed(rawText)
        }
        boundary.glossary.findLockedTranslation(rawText)?.let { locked ->
            return SyncResolution.Hit(locked)
        }

        // 5. Language check: skip if text is already in user's preferred language
        val detection = FastLanguageDetector.detect(guardDecision.maskedText)
        if (detection.language != Languages.UNKNOWN &&
            detection.confidence >= 0.65 &&
            Languages.isSameLanguageFamily(detection.language, targetLang)
        ) {
            return SyncResolution.Bypassed(rawText)
        }

        val sourceLang = detection.language.takeIf { it != Languages.UNKNOWN }
            ?: boundary.dominantLanguage.takeIf { it != Languages.UNKNOWN }
            ?: Languages.EN

        // 6. System 0 Dynamic Template Normalization + L1 LRU lookup
        val normalized = TemplateNormalizer.normalize(guardDecision.maskedText)
        val cacheKey = TranslationCacheKey(
            boundaryKey = boundary.key,
            sourceLang = Languages.normalize(sourceLang),
            targetLang = Languages.normalize(targetLang),
            normalizedTemplate = normalized.template,
        )

        l1Cache.get(cacheKey)?.let { cachedTemplateTranslation ->
            val withArgs = TemplateNormalizer.restore(cachedTemplateTranslation, normalized.arguments)
            val fullyRestored = guard.restorePlayers(withArgs, guardDecision.shieldedPlayers)
            return SyncResolution.Hit(fullyRestored)
        }

        // 7. Non-blocking background enqueue (deduplicated per CacheKey)
        val capturedEpoch = epochManager.currentEpoch()
        if (inFlightKeys.add(cacheKey)) {
            scope.launch {
                try {
                    processMissAsync(
                        boundary = boundary,
                        cacheKey = cacheKey,
                        normalized = normalized,
                        shieldedPlayers = guardDecision.shieldedPlayers,
                        importance = importance,
                        capturedEpoch = capturedEpoch,
                        onTranslatedReady = onTranslatedReady,
                    )
                } finally {
                    inFlightKeys.remove(cacheKey)
                }
            }
        }

        return SyncResolution.MissPending(rawText)
    }

    /**
     * Lossless Component AST synchronous lookup or async enqueue.
     */
    fun <S> resolveAstOrEnqueue(
        boundary: TranslationBoundary,
        rootNode: ComponentAstProjector.AstNode<S>,
        emptyStyle: S,
        mergeStyle: (S, S) -> S,
        importance: TextImportance = TextImportance.STANDARD_UI,
        onAstReady: ((ComponentAstProjector.AstNode<S>) -> Unit)? = null,
    ): SyncResolution<ComponentAstProjector.AstNode<S>> {
        if (boundary.isDormant) return SyncResolution.Bypassed(rootNode)

        val projected = ComponentAstProjector.project(rootNode, emptyStyle, mergeStyle)
        if (!projected.hasTranslatableSlots) {
            return SyncResolution.Bypassed(rootNode)
        }

        return when (
            val textRes = resolveSyncOrEnqueue(
                boundary = boundary,
                rawText = projected.encodedText,
                importance = importance,
                onTranslatedReady = if (onAstReady != null) {
                    { translatedEncoded ->
                        onAstReady(ComponentAstProjector.reassemble(projected, translatedEncoded))
                    }
                } else {
                    null
                },
            )
        ) {
            is SyncResolution.Bypassed -> SyncResolution.Bypassed(rootNode)
            is SyncResolution.MissPending -> SyncResolution.MissPending(rootNode)
            is SyncResolution.Hit -> SyncResolution.Hit(
                ComponentAstProjector.reassemble(projected, textRes.translated),
            )
        }
    }

    private suspend fun processMissAsync(
        boundary: TranslationBoundary,
        cacheKey: TranslationCacheKey,
        normalized: TemplateNormalizer.NormalizedTemplate,
        shieldedPlayers: List<String>,
        importance: TextImportance,
        capturedEpoch: Long,
        onTranslatedReady: ((String) -> Unit)?,
    ) {
        val l2Store = l2StoreProvider(boundary.key)

        // Check L2 persistent shard before hitting remote network
        val fromL2 = l2Store.get(cacheKey.sourceLang, cacheKey.targetLang, cacheKey.normalizedTemplate)
        if (fromL2 != null) {
            l1Cache.put(cacheKey, fromL2)
            if (onTranslatedReady != null && epochManager.isCallbackValid(capturedEpoch, boundary.key)) {
                val withArgs = TemplateNormalizer.restore(fromL2, normalized.arguments)
                onTranslatedReady(guard.restorePlayers(withArgs, shieldedPlayers))
            }
            return
        }

        val glossaryHints = boundary.glossary.matchingEntriesForPrompt(listOf(normalized.template))
        val translatedTemplate = runCatching {
            batchScheduler.enqueue(
                boundaryKey = boundary.key,
                sourceLang = cacheKey.sourceLang,
                targetLang = cacheKey.targetLang,
                normalizedTemplate = normalized.template,
                archetype = boundary.archetype,
                vibeTone = VibeTone.CASUAL_GAMER,
                glossaryHints = glossaryHints,
            )
        }.getOrNull() ?: return

        // High-value lore/book/quest quality check before persisting to L2
        val allowPersistL2 = if (importance == TextImportance.HIGH_VALUE_LORE) {
            val qc = decisionEngine.inspectQuality(
                QualityCheckContext(
                    sourceText = normalized.template,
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
        if (importance != TextImportance.EPHEMERAL_HUD) {
            l2Store.put(cacheKey.sourceLang, cacheKey.targetLang, cacheKey.normalizedTemplate, translatedTemplate)
        }

        if (onTranslatedReady != null && epochManager.isCallbackValid(capturedEpoch, boundary.key)) {
            val withArgs = TemplateNormalizer.restore(translatedTemplate, normalized.arguments)
            onTranslatedReady(guard.restorePlayers(withArgs, shieldedPlayers))
        }
    }
}
