package dev.vibetranslate.core.boundary

import dev.vibetranslate.core.model.BoundaryArchetype
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.OutboundPolicy
import dev.vibetranslate.core.pipeline.DoNotTranslateGuard
import dev.vibetranslate.core.vibe.FastLanguageDetector

/**
 * Per-environment TranslationBoundary state machine:
 * PROBING (15-30 valid samples, zero remote requests) -> DORMANT (>=75% match user language) | ACTIVE.
 */
class TranslationBoundary(
    val key: BoundaryKey,
    initialProfile: BoundaryProfile? = null,
    val glossary: BoundaryGlossary = BoundaryGlossary(),
    private val guard: DoNotTranslateGuard = DoNotTranslateGuard(),
    private val minSamplesToSettle: Int = 15,
    private val standardSamplesToSettle: Int = 20,
    private val maxSamplesWindow: Int = 30,
    private val dormantMatchThreshold: Double = 0.75,
    private val earlySettleElapsedMs: Long = 12_000L,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    data class TransitionResult(
        val previousState: BoundaryState,
        val newState: BoundaryState,
        val dominantLanguage: String,
        val userMatchRatio: Double,
        val sampledTexts: List<String>,
    )

    private val lock = Any()
    private val createdAtMs: Long = clockMillis()
    private val collectedSamples = ArrayList<Pair<String, String>>(maxSamplesWindow) // rawText to detectedLang

    @Volatile
    var state: BoundaryState = initialProfile?.state ?: BoundaryState.PROBING
        private set

    @Volatile
    var dominantLanguage: String = initialProfile?.dominantLanguage ?: Languages.UNKNOWN
        private set

    @Volatile
    var archetype: BoundaryArchetype = initialProfile?.archetype ?: BoundaryArchetype.VANILLA_SURVIVAL
        private set

    @Volatile
    var outboundPolicy: OutboundPolicy = initialProfile?.outboundPolicy ?: OutboundPolicy.UNSET
        private set

    @Volatile
    var necessityScore: Double = initialProfile?.necessityScore ?: 0.0
        private set

    /**
     * Ultra-fast volatile check for render/main thread hooks.
     */
    val isDormant: Boolean
        get() = state == BoundaryState.DORMANT

    val sampleCount: Int
        get() = synchronized(lock) { collectedSamples.size }

    /**
     * Observes an incoming UI/chat/item string while in PROBING state without making any network calls.
     * Returns a non-null [TransitionResult] at the exact moment the boundary settles into DORMANT or ACTIVE.
     */
    fun observeSample(rawText: String, userPreferredLang: String): TransitionResult? {
        if (state != BoundaryState.PROBING) return null

        val guardDecision = guard.inspect(rawText)
        if (guardDecision !is DoNotTranslateGuard.GuardDecision.Proceed) return null

        val detection = FastLanguageDetector.detect(guardDecision.maskedText)
        if (detection.language == Languages.UNKNOWN || detection.confidence < 0.45) return null

        val normalizedUserLang = Languages.normalize(userPreferredLang)
        val now = clockMillis()

        synchronized(lock) {
            if (state != BoundaryState.PROBING) return null
            if (collectedSamples.size < maxSamplesWindow) {
                collectedSamples.add(rawText.trim() to detection.language)
            }

            val count = collectedSamples.size
            val elapsed = now - createdAtMs
            val readyToSettle = count >= standardSamplesToSettle ||
                (count >= minSamplesToSettle && elapsed >= earlySettleElapsedMs) ||
                count >= maxSamplesWindow

            if (!readyToSettle) return null

            val matchingCount = collectedSamples.count { (_, sampleLang) ->
                Languages.isSameLanguageFamily(sampleLang, normalizedUserLang)
            }
            val matchRatio = matchingCount.toDouble() / count.toDouble()

            val langCounts = collectedSamples.groupingBy { it.second }.eachCount()
            val topLang = langCounts.maxByOrNull { it.value }?.key ?: Languages.EN
            val topForeignLang = langCounts
                .filterKeys { !Languages.isSameLanguageFamily(it, normalizedUserLang) }
                .maxByOrNull { it.value }
                ?.key ?: topLang

            val prev = state
            if (matchRatio >= dormantMatchThreshold) {
                state = BoundaryState.DORMANT
                dominantLanguage = topLang
                necessityScore = 0.0
            } else {
                state = BoundaryState.ACTIVE
                dominantLanguage = topForeignLang
                necessityScore = (1.0 - matchRatio) * 3.0
            }

            return TransitionResult(
                previousState = prev,
                newState = state,
                dominantLanguage = dominantLanguage,
                userMatchRatio = matchRatio,
                sampledTexts = collectedSamples.map { it.first },
            )
        }
    }

    /**
     * Applies System 1 boundary vibe profiling results when asynchronous profiling finishes.
     */
    fun applyVibeProfile(archetype: BoundaryArchetype, necessityScore: Double) {
        synchronized(lock) {
            this.archetype = archetype
            this.necessityScore = necessityScore.coerceIn(0.0, 3.0)
        }
    }

    /**
     * Updates the outbound chat translation policy (e.g. from capsule bar or Triple-Space).
     * Selecting ALWAYS or CONTEXTUAL wakes up a DORMANT boundary.
     */
    fun updateOutboundPolicy(policy: OutboundPolicy) {
        synchronized(lock) {
            outboundPolicy = policy
            if (state == BoundaryState.DORMANT && (policy == OutboundPolicy.ALWAYS || policy == OutboundPolicy.CONTEXTUAL)) {
                state = BoundaryState.ACTIVE
            }
        }
    }

    fun toProfile(): BoundaryProfile = BoundaryProfile(
        boundaryId = key.id,
        state = state,
        dominantLanguage = dominantLanguage,
        archetype = archetype,
        outboundPolicy = outboundPolicy,
        necessityScore = necessityScore,
        updatedAtEpochMs = clockMillis(),
    )
}
