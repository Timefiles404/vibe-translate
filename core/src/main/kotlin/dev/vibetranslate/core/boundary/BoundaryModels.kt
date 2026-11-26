package dev.vibetranslate.core.boundary

import dev.vibetranslate.core.model.BoundaryArchetype
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.OutboundPolicy
import dev.vibetranslate.core.model.TermCategory
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable

@Serializable
enum class BoundaryState {
    PROBING,
    DORMANT,
    ACTIVE,
}

@Serializable
data class BoundaryProfile(
    val boundaryId: String,
    val state: BoundaryState = BoundaryState.PROBING,
    val dominantLanguage: String = Languages.UNKNOWN,
    val archetype: BoundaryArchetype = BoundaryArchetype.VANILLA_SURVIVAL,
    val outboundPolicy: OutboundPolicy = OutboundPolicy.UNSET,
    val necessityScore: Double = 0.0,
    val updatedAtEpochMs: Long = 0L,
)

@Serializable
data class GlossarySnapshot(
    val lockedTranslations: Map<String, String> = emptyMap(),
    val keepUntranslated: Set<String> = emptySet(),
    val termCategories: Map<String, TermCategory> = emptyMap(),
)

/**
 * Per-boundary isolated glossary storing locked terminology translations and proper nouns.
 */
class BoundaryGlossary(initial: GlossarySnapshot = GlossarySnapshot()) {
    private val locked = ConcurrentHashMap<String, String>(initial.lockedTranslations)
    private val keepSet = ConcurrentHashMap.newKeySet<String>().apply { addAll(initial.keepUntranslated) }
    private val categories = ConcurrentHashMap<String, TermCategory>(initial.termCategories)

    fun lockTranslation(sourceTerm: String, translatedTerm: String) {
        val key = sourceTerm.trim()
        if (key.isNotEmpty() && translatedTerm.isNotBlank()) {
            locked[key] = translatedTerm.trim()
        }
    }

    fun markKeepUntranslated(term: String) {
        val key = term.trim()
        if (key.isNotEmpty()) {
            keepSet.add(key)
            categories[key] = TermCategory.PROPER_NOUN_KEEP
        }
    }

    fun recordCategory(term: String, category: TermCategory) {
        val key = term.trim()
        if (key.isNotEmpty()) {
            categories[key] = category
            if (category == TermCategory.PROPER_NOUN_KEEP || category == TermCategory.UI_NOISE_OR_CODE) {
                keepSet.add(key)
            }
        }
    }

    fun getCategory(term: String): TermCategory? = categories[term.trim()]

    fun shouldKeepOriginal(term: String): Boolean = keepSet.contains(term.trim())

    fun findLockedTranslation(term: String): String? = locked[term.trim()]

    /**
     * Returns relevant glossary entries appearing in the given batch text so Tier 2 LLMs maintain consistency.
     */
    fun matchingEntriesForPrompt(texts: Collection<String>, limit: Int = 20): Map<String, String> {
        if (locked.isEmpty() && keepSet.isEmpty()) return emptyMap()
        val combined = texts.joinToString("\n")
        val result = LinkedHashMap<String, String>()
        for ((src, tgt) in locked) {
            if (combined.contains(src, ignoreCase = true)) {
                result[src] = tgt
                if (result.size >= limit) return result
            }
        }
        for (keep in keepSet) {
            if (combined.contains(keep, ignoreCase = true)) {
                result[keep] = keep
                if (result.size >= limit) return result
            }
        }
        return result
    }

    fun snapshot(): GlossarySnapshot = GlossarySnapshot(
        lockedTranslations = HashMap(locked),
        keepUntranslated = HashSet(keepSet),
        termCategories = HashMap(categories),
    )
}
