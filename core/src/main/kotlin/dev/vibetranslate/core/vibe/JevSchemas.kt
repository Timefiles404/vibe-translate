package dev.vibetranslate.core.vibe

import dev.vibetranslate.core.auth.AuthEndpoints
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * TypeSafe AI System One question definitions:
 * - `noul`: binary Bernoulli probability (`0..1`), no `criteria`
 * - `choice`: discrete categories, `criteria` is a JSON object (`Map<String, String>`)
 * - `score`: ordered scale (`0..N`), `criteria` is a JSON array (`List<String>`) per TokenDance SystemOne spec!
 */
@Serializable
data class JevQuestion(
    val type: String,
    val instructions: String,
    val criteria: JsonElement? = null,
) {
    companion object {
        fun noul(instructions: String): JevQuestion = JevQuestion(
            type = "noul",
            instructions = instructions,
            criteria = null,
        )

        fun choice(instructions: String, criteria: Map<String, String>): JevQuestion = JevQuestion(
            type = "choice",
            instructions = instructions,
            criteria = buildJsonObject {
                criteria.forEach { (k, v) -> put(k, v) }
            },
        )

        fun score(instructions: String, criteria: List<String>): JevQuestion = JevQuestion(
            type = "score",
            instructions = instructions,
            criteria = buildJsonArray {
                criteria.forEach { add(JsonPrimitive(it)) }
            },
        )
    }
}

@Serializable
data class JevSystemOneRequest(
    val model: String = AuthEndpoints.TOKENDANCE_JEV_MODEL,
    val state: JsonObject,
    val questions: Map<String, JevQuestion>,
)

/**
 * Prebuilt System One (`ateve-jev-v1` / `bocha-jev-v1`) question schemas.
 *
 * Prompt Rule (AGENTS.md): `state` carries raw multilingual Minecraft context, while ALL
 * `instructions` and `criteria` descriptions MUST be written in clear, unambiguous atomic English sentences.
 */
object JevQuestionBank {

    val OUTBOUND_QUESTIONS: Map<String, JevQuestion> = linkedMapOf(
        "should_translate" to JevQuestion.noul(
            instructions = "Should the player's outgoing chat draft be translated into the server's active conversation language so current participants can understand it?",
        ),
        "target_lang" to JevQuestion.choice(
            instructions = "Which target language should the player's outgoing chat draft be translated into?",
            criteria = linkedMapOf(
                "en" to "The active conversation participants are communicating in English.",
                "zh-CN" to "The active conversation participants are communicating in Simplified Chinese.",
                "zh-TW" to "The active conversation participants are communicating in Traditional Chinese.",
                "ja" to "The active conversation participants are communicating in Japanese.",
                "ko" to "The active conversation participants are communicating in Korean.",
                "ru" to "The active conversation participants are communicating in Russian.",
                "es" to "The active conversation participants are communicating in Spanish.",
                "fr" to "The active conversation participants are communicating in French.",
                "de" to "The active conversation participants are communicating in German.",
            ),
        ),
        "vibe_tone" to JevQuestion.choice(
            instructions = "Which conversational tone best matches the current Minecraft chat atmosphere?",
            criteria = linkedMapOf(
                "casual_gamer" to "Informal multiplayer gamer slang, concise abbreviations, and natural chat flow.",
                "roleplay_lore" to "Immersive fantasy or medieval roleplay speech matching an RPG server.",
                "polite_neutral" to "Clear, polite, and neutral phrasing suitable for general public lobbies.",
            ),
        ),
    )

    val TERM_CLASSIFICATION_QUESTIONS: Map<String, JevQuestion> = linkedMapOf(
        "term_category" to JevQuestion.choice(
            instructions = "Classify how this short Minecraft UI or item text should be handled by a localization system.",
            criteria = linkedMapOf(
                "natural_sentence" to "A complete phrase, description, dialogue line, or quest sentence that should be translated naturally.",
                "translatable_game_term" to "A descriptive item, skill, block, or mob name that should be translated as a concise game term.",
                "proper_noun_keep" to "A unique player nickname, guild tag, server brand name, or coined proper noun that must remain untranslated.",
                "ui_noise_or_code" to "An internal identifier, formatting artifact, keystroke hint, or corrupted token that must not be translated.",
            ),
        ),
    )

    val BOUNDARY_PROFILING_QUESTIONS: Map<String, JevQuestion> = linkedMapOf(
        "translation_necessity" to JevQuestion.score(
            instructions = "Rate how strongly the player needs automatic translation in this Minecraft environment based on the sampled texts and user language profile.",
            criteria = listOf(
                "No translation is needed because texts already match the player's preferred language.",
                "Minimal translation is needed with only occasional foreign proper nouns.",
                "Moderate translation is needed for mixed-language UI or multilingual chat.",
                "Essential full translation is needed because almost all content is in a foreign language.",
            ),
        ),
        "boundary_vibe" to JevQuestion.choice(
            instructions = "Which Minecraft gameplay archetype best describes the sampled texts from this environment?",
            criteria = linkedMapOf(
                "vanilla_survival" to "Standard survival gameplay, casual player chat, and vanilla item or advancement text.",
                "tech_modpack" to "Industrial machinery, energy units, fluid logistics, automation, and engineering terminology.",
                "magic_rpg_lore" to "Fantasy quests, arcane spells, dungeon bosses, NPC dialogues, and narrative lore.",
                "minigame_lobby" to "Competitive PvP, BedWars, or SkyBlock scoreboards, countdown timers, kits, and lobby announcements.",
            ),
        ),
    )

    val QUALITY_CHECK_QUESTIONS: Map<String, JevQuestion> = linkedMapOf(
        "is_clean_and_faithful" to JevQuestion.noul(
            instructions = "Is the translated text faithful to the source meaning, free of hallucinated explanations or repetition loops, and preserving all ⟦index⟧, {slot}, and §Pi§ placeholders?",
        ),
    )

    val COMMAND_INTENT_QUESTIONS: Map<String, JevQuestion> = linkedMapOf(
        "command_intent" to JevQuestion.choice(
            instructions = "Which single Vibe Translate setting or command best matches the player's natural-language request in user_query?",
            criteria = linkedMapOf(
                "policy_always" to "The player wants all outgoing chat messages in this server to be automatically translated.",
                "policy_contextual" to "The player wants smart or contextual automatic outgoing chat translation depending on conversation.",
                "policy_never" to "The player wants to disable, turn off, or stop outgoing chat translation and send original text.",
                "alt_peek_original" to "The player wants translated text displayed by default and holding Alt to peek original text.",
                "alt_peek_translation" to "The player wants original text displayed by default and holding Alt to peek translated text on demand.",
                "toggle_p2p" to "The player wants to enable or disable P2P shared glossary sync with other players on the server.",
                "export_diag" to "The player wants to export diagnostics logs or a troubleshooting report file.",
                "probe_net" to "The player wants to test network connectivity, proxy routing, or translation provider latency.",
                "dev_panel" to "The player wants to open the developer console, debug panel, or advanced diagnostics screen.",
                "toggle_trace" to "The player wants to turn on or off live verbose trace logging in latest.log.",
                "show_status" to "The player wants to check current translation boundary status, language, cache, or P2P info.",
                "login_tokendance" to "The player wants to connect or sign in to TokenDance for free Jev AI decision features.",
                "login_openrouter" to "The player wants to connect or sign in to OpenRouter free models.",
                "logout_auth" to "The player wants to log out or clear saved TokenDance or OpenRouter login credentials.",
                "clear_cache" to "The player wants to clear or reset the in-memory translation cache to retranslate texts.",
                "none" to "The query is unrelated to any available Vibe Translate setting or command.",
            ),
        ),
    )

    fun buildCommandIntentRequest(ctx: CommandIntentContext): JevSystemOneRequest = JevSystemOneRequest(
        state = buildJsonObject {
            put("user_query", ctx.userQuery)
            put("current_outbound_policy", ctx.currentPolicy)
            put("alt_display_mode", ctx.altDisplayMode)
            put("p2p_sync_enabled", ctx.p2pEnabled)
            put("live_trace_enabled", ctx.traceEnabled)
            put("jev_connected", ctx.jevConnected)
        },
        questions = COMMAND_INTENT_QUESTIONS,
    )

    fun buildOutboundRequest(ctx: OutboundContext): JevSystemOneRequest = JevSystemOneRequest(
        state = buildJsonObject {
            put("draft", ctx.draft)
            put("recent_chat", buildJsonArray { ctx.recentChatMessages.takeLast(5).forEach { add(JsonPrimitive(it)) } })
            put("boundary_dominant_lang", ctx.boundaryDominantLang)
            put("boundary_vibe", ctx.boundaryArchetype.name.lowercase())
            put("user_primary_lang", ctx.userPrimaryLang)
        },
        questions = OUTBOUND_QUESTIONS,
    )

    fun buildTermRequest(ctx: TermContext): JevSystemOneRequest = JevSystemOneRequest(
        state = buildJsonObject {
            put("term", ctx.term)
            put("context_hint", ctx.contextHint)
            put("boundary_vibe", ctx.boundaryArchetype.name.lowercase())
            put("user_primary_lang", ctx.userPrimaryLang)
        },
        questions = TERM_CLASSIFICATION_QUESTIONS,
    )

    fun buildBoundaryProfileRequest(ctx: BoundarySampleContext): JevSystemOneRequest = JevSystemOneRequest(
        state = buildJsonObject {
            put("sampled_texts", buildJsonArray { ctx.sampledTexts.take(30).forEach { add(JsonPrimitive(it)) } })
            put("user_primary_lang", ctx.userPrimaryLang)
        },
        questions = BOUNDARY_PROFILING_QUESTIONS,
    )

    fun buildQualityRequest(ctx: QualityCheckContext): JevSystemOneRequest = JevSystemOneRequest(
        state = buildJsonObject {
            put("source_text", ctx.sourceText)
            put("translated_text", ctx.translatedText)
            put("source_lang", ctx.sourceLang)
            put("target_lang", ctx.targetLang)
        },
        questions = QUALITY_CHECK_QUESTIONS,
    )
}

/**
 * Resilient parser for Jev `/v1/systemone` raw JSON answers (`noul`, `choice`, `score`).
 */
internal object JevResponseParser {
    data class ChoiceAnswer(val selected: String, val confidence: Double, val probabilities: Map<String, Double>)
    data class ScoreAnswer(val score: Double, val confidence: Double)

    fun extractAnswersObject(root: JsonElement): JsonObject {
        val obj = root.jsonObject
        return obj["answers"]?.jsonObject ?: error("Missing 'answers' object in Jev response")
    }

    fun readNoul(answers: JsonObject, key: String): Double {
        val item = answers[key]?.jsonObject ?: error("Missing noul answer '$key'")
        val raw = item["noul"]?.jsonPrimitive?.doubleOrNull
            ?: item["probability"]?.jsonPrimitive?.doubleOrNull
            ?: error("Missing 'noul' float in answer '$key'")
        return raw.coerceIn(0.0, 1.0)
    }

    fun readChoice(answers: JsonObject, key: String): ChoiceAnswer {
        val item = answers[key]?.jsonObject ?: error("Missing choice answer '$key'")
        val selected = item["choice"]?.jsonPrimitive?.contentOrNull
            ?: item["selected"]?.jsonPrimitive?.contentOrNull
            ?: error("Missing 'choice' key in answer '$key'")
        val confidence = (item["confidence"]?.jsonPrimitive?.doubleOrNull ?: 0.8).coerceIn(0.0, 1.0)
        val probsObj = item["probabilities"]?.jsonObject
        val probs = probsObj?.mapValues { (_, v) -> v.jsonPrimitive.doubleOrNull ?: 0.0 } ?: emptyMap()
        return ChoiceAnswer(selected, confidence, probs)
    }

    fun readScore(answers: JsonObject, key: String): ScoreAnswer {
        val item = answers[key]?.jsonObject ?: error("Missing score answer '$key'")
        val score = item["score"]?.jsonPrimitive?.doubleOrNull
            ?: error("Missing 'score' float in answer '$key'")
        val confidence = (item["confidence"]?.jsonPrimitive?.doubleOrNull ?: 0.8).coerceIn(0.0, 1.0)
        return ScoreAnswer(score, confidence)
    }
}
