package dev.vibetranslate.core.vibe

import dev.vibetranslate.core.model.BoundaryArchetype
import dev.vibetranslate.core.model.TermCategory
import dev.vibetranslate.core.model.VibeTone

enum class OutboundAction {
    AUTO_TRANSLATE,
    SEND_AS_IS,
    ASK_USER_CAPSULE,
}

data class OutboundContext(
    val draft: String,
    val recentChatMessages: List<String>,
    val boundaryDominantLang: String,
    val boundaryArchetype: BoundaryArchetype,
    val userPrimaryLang: String,
)

data class OutboundDecision(
    val action: OutboundAction,
    val shouldTranslateProbability: Double,
    val targetLanguage: String,
    val vibeTone: VibeTone,
    val confidence: Double,
    val evaluatedByJev: Boolean,
) {
    companion object {
        const val AUTO_TRANSLATE_THRESHOLD = 0.85
        const val SEND_AS_IS_THRESHOLD = 0.25

        fun routeByProbability(probability: Double): OutboundAction = when {
            probability > AUTO_TRANSLATE_THRESHOLD -> OutboundAction.AUTO_TRANSLATE
            probability < SEND_AS_IS_THRESHOLD -> OutboundAction.SEND_AS_IS
            else -> OutboundAction.ASK_USER_CAPSULE
        }
    }
}

data class TermContext(
    val term: String,
    val contextHint: String = "",
    val boundaryArchetype: BoundaryArchetype = BoundaryArchetype.VANILLA_SURVIVAL,
    val userPrimaryLang: String,
)

data class TermDecision(
    val category: TermCategory,
    val confidence: Double,
    val evaluatedByJev: Boolean,
)

data class BoundarySampleContext(
    val sampledTexts: List<String>,
    val userPrimaryLang: String,
)

data class BoundaryVibeDecision(
    val necessityScore: Double,
    val archetype: BoundaryArchetype,
    val confidence: Double,
    val evaluatedByJev: Boolean,
)

data class QualityCheckContext(
    val sourceText: String,
    val translatedText: String,
    val sourceLang: String,
    val targetLang: String,
)

data class QualityDecision(
    val isCleanAndFaithful: Boolean,
    val probability: Double,
    val evaluatedByJev: Boolean,
)

data class CommandIntentContext(
    val userQuery: String,
    val currentPolicy: String = "unset",
    val altDisplayMode: String = "default_translated_alt_original",
    val p2pEnabled: Boolean = true,
    val traceEnabled: Boolean = false,
    val jevConnected: Boolean = false,
)

data class CommandIntentCandidate(
    val actionKey: String,
    val probability: Double,
)

data class CommandIntentDecision(
    val candidates: List<CommandIntentCandidate>,
    val evaluatedByJev: Boolean,
)

/**
 * System 1 unified decision engine contract supporting seamless fallback between
 * Jev (`ateve-jev-v1` / `bocha-jev-v1`) and offline heuristics.
 */
interface VibeDecisionEngine {
    suspend fun evaluateOutbound(ctx: OutboundContext): OutboundDecision
    suspend fun classifyTerm(ctx: TermContext): TermDecision
    suspend fun profileBoundary(ctx: BoundarySampleContext): BoundaryVibeDecision
    suspend fun inspectQuality(ctx: QualityCheckContext): QualityDecision
    suspend fun routeCommandIntent(ctx: CommandIntentContext): CommandIntentDecision =
        CommandIntentDecision(emptyList(), evaluatedByJev = false)
}
