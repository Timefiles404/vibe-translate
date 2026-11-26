package dev.vibetranslate.core.provider

import kotlin.math.min

/**
 * Half-open circuit breaker protecting individual [TranslationProvider] instances from cascading stalls.
 */
class CircuitBreaker(
    private val failureThreshold: Int = 3,
    private val openCooldownMillis: Long = 45_000L,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    enum class State {
        CLOSED,
        OPEN,
        HALF_OPEN,
    }

    private val lock = Any()
    private var currentState: State = State.CLOSED
    private var consecutiveFailures: Int = 0
    private var openedAtMillis: Long = 0L
    private var halfOpenProbeActive: Boolean = false

    val state: State
        get() = synchronized(lock) {
            refreshStateLocked()
            currentState
        }

    fun allowRequest(): Boolean = synchronized(lock) {
        refreshStateLocked()
        when (currentState) {
            State.CLOSED -> true
            State.OPEN -> false
            State.HALF_OPEN -> {
                if (!halfOpenProbeActive) {
                    halfOpenProbeActive = true
                    true
                } else {
                    false
                }
            }
        }
    }

    fun recordSuccess() = synchronized(lock) {
        consecutiveFailures = 0
        halfOpenProbeActive = false
        currentState = State.CLOSED
    }

    fun recordFailure() = synchronized(lock) {
        consecutiveFailures++
        halfOpenProbeActive = false
        if (currentState == State.HALF_OPEN || consecutiveFailures >= failureThreshold) {
            currentState = State.OPEN
            openedAtMillis = clockMillis()
        }
    }

    private fun refreshStateLocked() {
        if (currentState == State.OPEN && clockMillis() - openedAtMillis >= openCooldownMillis) {
            currentState = State.HALF_OPEN
            halfOpenProbeActive = false
        }
    }
}

/**
 * Non-blocking token-bucket rate limiter so rate-limited providers degrade immediately down the waterfall.
 */
class TokenBucketRateLimiter(
    private val capacity: Double,
    private val refillPerSecond: Double,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private var availableTokens: Double = capacity
    private var lastRefillMillis: Long = clockMillis()

    fun tryAcquire(cost: Double = 1.0): Boolean = synchronized(lock) {
        val now = clockMillis()
        val elapsedSeconds = ((now - lastRefillMillis).coerceAtLeast(0L)).toDouble() / 1000.0
        if (elapsedSeconds > 0.0) {
            availableTokens = min(capacity, availableTokens + elapsedSeconds * refillPerSecond)
            lastRefillMillis = now
        }
        if (availableTokens >= cost) {
            availableTokens -= cost
            true
        } else {
            false
        }
    }
}
