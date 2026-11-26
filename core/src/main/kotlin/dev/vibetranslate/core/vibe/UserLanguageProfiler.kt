package dev.vibetranslate.core.vibe

import dev.vibetranslate.core.model.Languages
import kotlin.math.exp
import kotlin.math.ln

/**
 * System 0 weighted user language profiler:
 * W(L) = 0.15 * OS_Locale + 0.30 * MC_Locale + 0.55 * TimeDecayedChatWindow
 */
class UserLanguageProfiler(
    osLocaleRaw: String,
    mcLocaleRaw: String,
    private val maxHistorySize: Int = 25,
    private val halfLifeMillis: Double = 15.0 * 60.0 * 1000.0,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    private data class ChatSample(
        val language: String,
        val confidence: Double,
        val timestampMillis: Long,
    )

    @Volatile
    private var osLanguage: String = Languages.normalize(osLocaleRaw)

    @Volatile
    private var mcLanguage: String = Languages.normalize(mcLocaleRaw)

    private val chatWindow = ArrayDeque<ChatSample>()
    private val lock = Any()
    private val decayLambda: Double = ln(2.0) / halfLifeMillis

    fun updateLocales(osLocaleRaw: String? = null, mcLocaleRaw: String? = null) {
        if (osLocaleRaw != null) osLanguage = Languages.normalize(osLocaleRaw)
        if (mcLocaleRaw != null) mcLanguage = Languages.normalize(mcLocaleRaw)
    }

    /**
     * Records a non-command outgoing chat message from the local player.
     */
    fun recordPlayerChatInput(rawDraft: String) {
        val trimmed = rawDraft.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/")) return
        val detection = FastLanguageDetector.detect(trimmed)
        if (detection.language == Languages.UNKNOWN || detection.confidence < 0.45) return

        val now = clockMillis()
        synchronized(lock) {
            if (chatWindow.size >= maxHistorySize) {
                chatWindow.removeFirst()
            }
            chatWindow.addLast(ChatSample(detection.language, detection.confidence, now))
        }
    }

    /**
     * Computes normalized confidence weights across candidate languages.
     */
    fun computeLanguageDistribution(): Map<String, Double> {
        val scores = mutableMapOf<String, Double>()
        val osLang = osLanguage
        val mcLang = mcLanguage

        if (osLang != Languages.UNKNOWN) {
            scores[osLang] = (scores[osLang] ?: 0.0) + 0.15
        }
        if (mcLang != Languages.UNKNOWN) {
            scores[mcLang] = (scores[mcLang] ?: 0.0) + 0.30
        }

        val samples = synchronized(lock) { chatWindow.toList() }
        if (samples.isNotEmpty()) {
            val now = clockMillis()
            var weightSum = 0.0
            val chatAccum = mutableMapOf<String, Double>()
            for (sample in samples) {
                val age = (now - sample.timestampMillis).coerceAtLeast(0L).toDouble()
                val decay = exp(-decayLambda * age)
                weightSum += decay
                chatAccum[sample.language] = (chatAccum[sample.language] ?: 0.0) + decay * sample.confidence
            }
            if (weightSum > 0.0) {
                for ((lang, weightedVal) in chatAccum) {
                    scores[lang] = (scores[lang] ?: 0.0) + 0.55 * (weightedVal / weightSum)
                }
            }
        }

        val total = scores.values.sum()
        if (total <= 0.0) {
            return mapOf(Languages.EN to 1.0)
        }
        return scores.mapValues { (_, v) -> v / total }
    }

    fun preferredLanguage(): String {
        return computeLanguageDistribution().maxByOrNull { it.value }?.key ?: Languages.EN
    }
}
