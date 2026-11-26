package dev.vibetranslate.core.provider

import dev.vibetranslate.core.auth.AuthEndpoints
import dev.vibetranslate.core.auth.AuthProviderId
import dev.vibetranslate.core.auth.CredentialStore
import dev.vibetranslate.core.model.BoundaryArchetype
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.VibeTone
import dev.vibetranslate.core.net.HttpRequestSpec
import dev.vibetranslate.core.net.HttpTransport
import java.net.URLEncoder
import java.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

data class ProviderBatchRequest(
    val texts: List<String>,
    val sourceLang: String,
    val targetLang: String,
    val archetype: BoundaryArchetype = BoundaryArchetype.VANILLA_SURVIVAL,
    val vibeTone: VibeTone = VibeTone.CASUAL_GAMER,
    val glossaryHints: Map<String, String> = emptyMap(),
)

class ProviderException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

interface TranslationProvider {
    val id: String
    val tier: Int
    fun isAvailable(): Boolean = true
    suspend fun translateBatch(request: ProviderBatchRequest): List<String>
}

/**
 * Tier 1 Priority 1: Bilibili `Index-Translate` OpenAI-compatible keyless endpoint with mandatory output sanitizer.
 */
class BilibiliIndexTranslateProvider(
    private val httpTransport: HttpTransport,
    private val baseUrl: String = "https://index-translate.bilibili.com/v1",
    private val modelName: String = "Index-Translate",
) : TranslationProvider {

    override val id: String = "bilibili_index_translate"
    override val tier: Int = 1

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun translateBatch(request: ProviderBatchRequest): List<String> {
        if (request.texts.isEmpty()) return emptyList()
        return request.texts.map { singleText ->
            translateSingleChecked(singleText, request.sourceLang, request.targetLang)
        }
    }

    private suspend fun translateSingleChecked(
        sourceText: String,
        sourceLang: String,
        targetLang: String,
    ): String {
        val systemPrompt = buildString {
            append("Translate the following Minecraft text from ")
            append(sourceLang.ifBlank { "auto" })
            append(" into ")
            append(targetLang)
            append(". Preserve every ⟦0⟧, {0}, and §P0§ placeholder exactly as written. Output ONLY the translated text.")
        }

        val payload = buildJsonObject {
            put("model", modelName)
            put("temperature", 0.1)
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject { put("role", "system"); put("content", systemPrompt) })
                    add(buildJsonObject { put("role", "user"); put("content", sourceText) })
                },
            )
        }.toString()

        val response = httpTransport.execute(
            HttpRequestSpec(
                method = "POST",
                url = "${baseUrl.trimEnd('/')}/chat/completions",
                headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                body = payload,
                timeoutMillis = 7_500L,
            ),
        )
        if (!response.isSuccess) {
            throw ProviderException("Bilibili Index-Translate HTTP ${response.statusCode}")
        }

        val rawContent = extractOpenAiMessageContent(json, response.body)
        return when (val sanitized = BilibiliOutputSanitizer.sanitize(sourceText, rawContent)) {
            is BilibiliOutputSanitizer.SanitizeResult.Clean -> sanitized.text
            is BilibiliOutputSanitizer.SanitizeResult.Rejected -> {
                throw ProviderException("Bilibili output rejected (${sanitized.reason}): ${sanitized.detail}")
            }
        }
    }
}

/**
 * Tier 1 Priority 2: Microsoft Edge anonymous JWT batch translator.
 */
class MicrosoftEdgeTranslateProvider(
    private val httpTransport: HttpTransport,
    private val authUrl: String = "https://edge.microsoft.com/translate/auth",
    private val translateBaseUrl: String = "https://api-edge.cognitive.microsofttranslator.com/translate",
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) : TranslationProvider {

    override val id: String = "microsoft_edge"
    override val tier: Int = 1

    private val json = Json { ignoreUnknownKeys = true }
    private val tokenMutex = Mutex()
    private var cachedJwt: String? = null
    private var jwtExpiresAtMs: Long = 0L

    override suspend fun translateBatch(request: ProviderBatchRequest): List<String> {
        if (request.texts.isEmpty()) return emptyList()
        val token = getOrRefreshJwt()
        val fromParam = toEdgeLang(request.sourceLang)?.let { "from=${urlEncode(it)}&" } ?: ""
        val toParam = "to=${urlEncode(toEdgeLang(request.targetLang) ?: "en")}"
        val url = "$translateBaseUrl?${fromParam}${toParam}&api-version=3.0"

        val bodyJson = buildJsonArray {
            for (t in request.texts) {
                add(buildJsonObject { put("Text", t) })
            }
        }.toString()

        val response = httpTransport.execute(
            HttpRequestSpec(
                method = "POST",
                url = url,
                headers = mapOf(
                    "Authorization" to "Bearer $token",
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                ),
                body = bodyJson,
                timeoutMillis = 6_500L,
            ),
        )
        if (!response.isSuccess) {
            throw ProviderException("Edge Translate HTTP ${response.statusCode}")
        }

        val rootArray = runCatching { json.parseToJsonElement(response.body).jsonArray }.getOrElse {
            throw ProviderException("Malformed Edge JSON array", it)
        }
        if (rootArray.size != request.texts.size) {
            throw ProviderException("Edge batch count mismatch: expected ${request.texts.size}, got ${rootArray.size}")
        }

        return rootArray.mapIndexed { idx, item ->
            val translated = item.jsonObject["translations"]
                ?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("text")
                ?.jsonPrimitive?.contentOrNull
                ?: throw ProviderException("Missing Edge translation text at index $idx")
            translated
        }
    }

    private suspend fun getOrRefreshJwt(): String = tokenMutex.withLock {
        val now = clockMillis()
        val existing = cachedJwt
        if (existing != null && now + 60_000L < jwtExpiresAtMs) {
            return existing
        }

        val resp = httpTransport.execute(
            HttpRequestSpec(
                method = "GET",
                url = authUrl,
                headers = mapOf("User-Agent" to "Mozilla/5.0 Edge/130.0"),
                timeoutMillis = 5_000L,
            ),
        )
        if (!resp.isSuccess || resp.body.isBlank()) {
            throw ProviderException("Edge JWT auth failed with HTTP ${resp.statusCode}")
        }
        val jwt = resp.body.trim()
        cachedJwt = jwt
        jwtExpiresAtMs = parseJwtExpMillis(jwt) ?: (now + 8 * 60_000L)
        jwt
    }

    private fun parseJwtExpMillis(jwt: String): Long? {
        val parts = jwt.split('.')
        if (parts.size < 2) return null
        return runCatching {
            val decoded = String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8)
            val expSec = json.parseToJsonElement(decoded).jsonObject["exp"]?.jsonPrimitive?.longOrNull
            expSec?.times(1000L)
        }.getOrNull()
    }

    private fun toEdgeLang(lang: String): String? = when (Languages.normalize(lang)) {
        Languages.UNKNOWN -> null
        Languages.ZH_CN -> "zh-Hans"
        Languages.ZH_TW -> "zh-Hant"
        else -> Languages.normalize(lang)
    }
}

/**
 * Tier 1 Priority 3: Google Translate GTX anonymous lightweight fallback.
 */
class GoogleGtxTranslateProvider(
    private val httpTransport: HttpTransport,
    private val endpointUrl: String = "https://translate.googleapis.com/translate_a/single",
) : TranslationProvider {

    override val id: String = "google_gtx"
    override val tier: Int = 1

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun translateBatch(request: ProviderBatchRequest): List<String> {
        if (request.texts.isEmpty()) return emptyList()
        val sl = Languages.normalize(request.sourceLang).takeIf { it != Languages.UNKNOWN } ?: "auto"
        val tl = Languages.normalize(request.targetLang).takeIf { it != Languages.UNKNOWN } ?: "en"

        return request.texts.map { text ->
            val url = "$endpointUrl?client=gtx&sl=${urlEncode(sl)}&tl=${urlEncode(tl)}&dt=t&q=${urlEncode(text)}"
            val resp = httpTransport.execute(
                HttpRequestSpec(method = "GET", url = url, timeoutMillis = 6_000L),
            )
            if (!resp.isSuccess) {
                throw ProviderException("Google GTX HTTP ${resp.statusCode}")
            }
            val outer = runCatching { json.parseToJsonElement(resp.body).jsonArray }.getOrElse {
                throw ProviderException("Malformed Google GTX payload", it)
            }
            val sentences = outer.firstOrNull() as? JsonArray
                ?: throw ProviderException("Missing sentence array in Google GTX response")
            buildString {
                for (seg in sentences) {
                    val piece = (seg as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull
                    if (piece != null) append(piece)
                }
            }.ifBlank { throw ProviderException("Blank translation from Google GTX") }
        }
    }
}

/**
 * Tier 1 Priority 4: MyMemory public translation API last-resort fallback.
 */
class MyMemoryTranslateProvider(
    private val httpTransport: HttpTransport,
    private val endpointUrl: String = "https://api.mymemory.translated.net/get",
) : TranslationProvider {

    override val id: String = "mymemory_public"
    override val tier: Int = 1

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun translateBatch(request: ProviderBatchRequest): List<String> {
        if (request.texts.isEmpty()) return emptyList()
        val sl = Languages.normalize(request.sourceLang).takeIf { it != Languages.UNKNOWN } ?: "en"
        val tl = Languages.normalize(request.targetLang).takeIf { it != Languages.UNKNOWN } ?: "zh-CN"
        val langPair = "$sl|$tl"

        return request.texts.map { text ->
            val url = "$endpointUrl?q=${urlEncode(text)}&langpair=${urlEncode(langPair)}"
            val resp = httpTransport.execute(
                HttpRequestSpec(method = "GET", url = url, timeoutMillis = 6_500L),
            )
            if (!resp.isSuccess) {
                throw ProviderException("MyMemory HTTP ${resp.statusCode}")
            }
            val obj = runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrElse {
                throw ProviderException("Malformed MyMemory JSON", it)
            }
            obj["responseData"]?.jsonObject?.get("translatedText")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: throw ProviderException("Empty MyMemory translatedText")
        }
    }
}

/**
 * Tier 2 PKCE-authenticated LLM provider (TokenDance / OpenRouter `:free` pool),
 * injecting boundary glossary locks and System 1 vibe tone for immersive polishing.
 */
class AuthenticatedLlmTranslateProvider(
    override val id: String,
    private val authProviderId: AuthProviderId,
    private val credentialStore: CredentialStore,
    private val httpTransport: HttpTransport,
    private val completionsUrl: String,
    private val modelName: String,
) : TranslationProvider {

    override val tier: Int = 2
    private val json = Json { ignoreUnknownKeys = true }

    override fun isAvailable(): Boolean = credentialStore.getValidToken(authProviderId) != null

    override suspend fun translateBatch(request: ProviderBatchRequest): List<String> {
        if (request.texts.isEmpty()) return emptyList()
        val token = credentialStore.getValidToken(authProviderId)
            ?: throw ProviderException("No valid token for $authProviderId")

        val glossarySection = if (request.glossaryHints.isNotEmpty()) {
            val rules = request.glossaryHints.entries.joinToString("; ") { "${it.key} -> ${it.value}" }
            " Strictly follow these glossary terms: [$rules]."
        } else {
            ""
        }

        val systemPrompt = buildString {
            append("You are an immersive Minecraft localization engine. ")
            append("Environment style: ${request.archetype.name.lowercase()}. ")
            append("Tone: ${request.vibeTone.name.lowercase()}. ")
            append("Translate each JSON array item from ${request.sourceLang.ifBlank { "auto" }} to ${request.targetLang}.")
            append(glossarySection)
            append(" Preserve all ⟦0⟧, {0}, and §P0§ placeholders verbatim. ")
            append("Return ONLY a valid JSON array of translated strings with the exact same length.")
        }

        val userJsonArray = buildJsonArray {
            request.texts.forEach { add(JsonPrimitive(it)) }
        }.toString()

        val payload = buildJsonObject {
            put("model", modelName)
            put("temperature", 0.2)
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject { put("role", "system"); put("content", systemPrompt) })
                    add(buildJsonObject { put("role", "user"); put("content", userJsonArray) })
                },
            )
        }.toString()

        val resp = httpTransport.execute(
            HttpRequestSpec(
                method = "POST",
                url = completionsUrl,
                headers = mapOf(
                    "Authorization" to "Bearer $token",
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                ),
                body = payload,
                timeoutMillis = 9_000L,
            ),
        )
        if (!resp.isSuccess) {
            throw ProviderException("Tier 2 provider $id HTTP ${resp.statusCode}")
        }

        val rawContent = extractOpenAiMessageContent(json, resp.body)
        val cleanedJson = rawContent.trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()

        val parsedArray = runCatching { json.parseToJsonElement(cleanedJson).jsonArray }.getOrElse {
            throw ProviderException("Tier 2 provider $id did not return a JSON array", it)
        }
        if (parsedArray.size != request.texts.size) {
            throw ProviderException("Tier 2 batch size mismatch: expected ${request.texts.size}, got ${parsedArray.size}")
        }

        return parsedArray.mapIndexed { idx, elem ->
            val rawOut = elem.jsonPrimitive.contentOrNull ?: throw ProviderException("Null element at $idx")
            when (val sanitized = BilibiliOutputSanitizer.sanitize(request.texts[idx], rawOut)) {
                is BilibiliOutputSanitizer.SanitizeResult.Clean -> sanitized.text
                is BilibiliOutputSanitizer.SanitizeResult.Rejected -> {
                    throw ProviderException("Tier 2 output failed check (${sanitized.reason}): ${sanitized.detail}")
                }
            }
        }
    }

    companion object {
        fun tokenDance(credentialStore: CredentialStore, httpTransport: HttpTransport, model: String = "deepseek-v3") =
            AuthenticatedLlmTranslateProvider(
                id = "tokendance_tier2",
                authProviderId = AuthProviderId.TOKENDANCE,
                credentialStore = credentialStore,
                httpTransport = httpTransport,
                completionsUrl = AuthEndpoints.TOKENDANCE_CHAT_COMPLETIONS_URL,
                modelName = model,
            )

        fun openRouterFree(credentialStore: CredentialStore, httpTransport: HttpTransport, model: String = "openrouter/free") =
            AuthenticatedLlmTranslateProvider(
                id = "openrouter_free_tier2",
                authProviderId = AuthProviderId.OPENROUTER,
                credentialStore = credentialStore,
                httpTransport = httpTransport,
                completionsUrl = AuthEndpoints.OPENROUTER_CHAT_COMPLETIONS_URL,
                modelName = model,
            )
    }
}

private fun extractOpenAiMessageContent(json: Json, rawBody: String): String {
    val root = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrElse {
        throw ProviderException("Malformed OpenAI-compatible JSON response", it)
    }
    return root["choices"]
        ?.jsonArray?.firstOrNull()
        ?.jsonObject?.get("message")
        ?.jsonObject?.get("content")
        ?.jsonPrimitive?.contentOrNull
        ?: throw ProviderException("Missing choices[0].message.content")
}

private fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)
