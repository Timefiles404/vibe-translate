package dev.vibetranslate.core.provider

data class ManagedProviderSlot(
    val provider: TranslationProvider,
    val circuitBreaker: CircuitBreaker = CircuitBreaker(),
    val rateLimiter: TokenBucketRateLimiter = TokenBucketRateLimiter(capacity = 30.0, refillPerSecond = 8.0),
)

data class WaterfallTranslationResult(
    val translations: List<String>,
    val providerIdUsed: String,
    val tierUsed: Int,
)

/**
 * System 2 Waterfall Router:
 * Automatically prefers authenticated Tier 2 providers when available, degrading seamlessly
 * through Tier 1 (`Bilibili Index-Translate` -> `Edge` -> `Google GTX` -> `MyMemory`)
 * with per-provider circuit breaking and non-blocking token-bucket rate limiting.
 */
class WaterfallTranslationRouter(
    slots: List<ManagedProviderSlot>,
) {
    // Tier 2 (higher tier) evaluated first while preserving relative priority within each tier
    private val orderedSlots: List<ManagedProviderSlot> = slots.sortedByDescending { it.provider.tier }

    suspend fun translateBatch(request: ProviderBatchRequest): WaterfallTranslationResult {
        if (request.texts.isEmpty()) {
            return WaterfallTranslationResult(emptyList(), "noop", 0)
        }

        val errors = mutableListOf<String>()
        val cost = request.texts.size.toDouble().coerceAtMost(5.0)

        for (slot in orderedSlots) {
            val provider = slot.provider
            if (!provider.isAvailable()) continue
            if (!slot.circuitBreaker.allowRequest()) {
                errors.add("${provider.id}: circuit OPEN")
                continue
            }
            if (!slot.rateLimiter.tryAcquire(cost)) {
                errors.add("${provider.id}: rate limited")
                continue
            }

            try {
                val outputs = provider.translateBatch(request)
                if (outputs.size != request.texts.size) {
                    slot.circuitBreaker.recordFailure()
                    errors.add("${provider.id}: size mismatch")
                    continue
                }
                slot.circuitBreaker.recordSuccess()
                return WaterfallTranslationResult(
                    translations = outputs,
                    providerIdUsed = provider.id,
                    tierUsed = provider.tier,
                )
            } catch (t: Throwable) {
                slot.circuitBreaker.recordFailure()
                errors.add("${provider.id}: ${t.message}")
            }
        }

        throw ProviderException("All translation providers in waterfall failed: ${errors.joinToString(" | ")}")
    }
}
