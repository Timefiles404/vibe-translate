package dev.vibetranslate.core.vibe

import dev.vibetranslate.core.model.BoundaryArchetype
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.TermCategory
import dev.vibetranslate.core.model.VibeTone
import dev.vibetranslate.core.net.HttpRequestSpec
import dev.vibetranslate.core.net.HttpResponseData
import dev.vibetranslate.core.net.HttpTransport
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class System1VibeDecisionTest {

    @Test
    fun `jev question bank strictly uses ASCII English instructions and criteria`() {
        val allGroups = listOf(
            JevQuestionBank.OUTBOUND_QUESTIONS,
            JevQuestionBank.TERM_CLASSIFICATION_QUESTIONS,
            JevQuestionBank.BOUNDARY_PROFILING_QUESTIONS,
            JevQuestionBank.QUALITY_CHECK_QUESTIONS,
        )

        for (group in allGroups) {
            for ((name, question) in group) {
                assertTrue(question.type in setOf("noul", "choice", "score"), "Invalid primitive on $name")
                assertTrue(question.instructions.isNotBlank(), "Empty instructions on $name")
                // Instructions & criteria must be pure English (no CJK characters)
                assertFalse(
                    question.instructions.any { it.code in 0x4E00..0x9FFF },
                    "Non-English CJK found in instructions of $name",
                )
                when (question.type) {
                    "score" -> {
                        val arr = question.criteria as? JsonArray
                            ?: error("Score question '$name' criteria must be a JsonArray")
                        assertTrue(arr.size >= 2)
                        for (el in arr) {
                            val desc = el.jsonPrimitive.content
                            assertTrue(desc.endsWith('.'), "Criteria '$desc' in '$name' should be a complete atomic sentence")
                            assertFalse(desc.any { it.code in 0x4E00..0x9FFF }, "CJK found in criteria '$desc'")
                        }
                    }
                    "choice" -> {
                        val obj = question.criteria as? JsonObject
                            ?: error("Choice question '$name' criteria must be a JsonObject")
                        assertTrue(obj.isNotEmpty())
                        for ((k, el) in obj) {
                            val desc = el.jsonPrimitive.content
                            assertTrue(desc.endsWith('.'), "Criteria '$k' in '$name' should be a complete atomic sentence")
                            assertFalse(desc.any { it.code in 0x4E00..0x9FFF }, "CJK found in criteria '$k'")
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `jev decision engine parses noul, choice, and score responses across all 4 scenarios`() = runTest {
        var nextBody = ""
        val mockTransport = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
                assertEquals("Bearer test-td-token", request.headers["Authorization"])
                assertEquals("app://vibetranslate", request.headers["X-App-URL"])
                assertTrue(request.body!!.contains("\"model\":\"ateve-jev-v1\""))
                return HttpResponseData(statusCode = 200, body = nextBody)
            }
        }

        val engine = JevDecisionEngine(
            httpTransport = mockTransport,
            bearerTokenProvider = { "test-td-token" },
        )

        // 1. Outbound fuzzy band (0.25..0.85 -> ASK_USER_CAPSULE)
        nextBody = """
            {
              "model": "bocha-jev-v1",
              "answers": {
                "should_translate": { "type": "noul", "noul": 0.58 },
                "target_lang": { "type": "choice", "choice": "en", "confidence": 0.91 },
                "vibe_tone": { "type": "choice", "choice": "roleplay_lore", "confidence": 0.84 }
              }
            }
        """.trimIndent()
        val outbound = engine.evaluateOutbound(
            OutboundContext(
                draft = "有人交易附魔书吗",
                recentChatMessages = listOf("[Knight] Selling enchanted tomes", "[小明] 我也在找"),
                boundaryDominantLang = Languages.EN,
                boundaryArchetype = BoundaryArchetype.MAGIC_RPG_LORE,
                userPrimaryLang = Languages.ZH_CN,
            ),
        )
        assertTrue(outbound.evaluatedByJev)
        assertEquals(OutboundAction.ASK_USER_CAPSULE, outbound.action)
        assertEquals(VibeTone.ROLEPLAY_LORE, outbound.vibeTone)

        // 2. Term classification
        nextBody = """
            {
              "model": "bocha-jev-v1",
              "answers": {
                "term_category": { "type": "choice", "choice": "proper_noun_keep", "confidence": 0.93 }
              }
            }
        """.trimIndent()
        val term = engine.classifyTerm(TermContext("Wynncraft", userPrimaryLang = Languages.ZH_CN))
        assertEquals(TermCategory.PROPER_NOUN_KEEP, term.category)

        // 3. Boundary vibe profiling
        nextBody = """
            {
              "model": "bocha-jev-v1",
              "answers": {
                "translation_necessity": { "type": "score", "score": 2.75, "confidence": 0.89 },
                "boundary_vibe": { "type": "choice", "choice": "tech_modpack", "confidence": 0.94 }
              }
            }
        """.trimIndent()
        val profile = engine.profileBoundary(
            BoundarySampleContext(listOf("High Voltage Transformer", "4096 FE/t"), Languages.ZH_CN),
        )
        assertEquals(BoundaryArchetype.TECH_MODPACK, profile.archetype)
        assertEquals(2.75, profile.necessityScore, 1e-4)

        // 4. L2 quality check
        nextBody = """
            {
              "model": "bocha-jev-v1",
              "answers": {
                "is_clean_and_faithful": { "type": "noul", "noul": 0.95 }
              }
            }
        """.trimIndent()
        val qc = engine.inspectQuality(QualityCheckContext("⟦0⟧Ancient Tome", "⟦0⟧远古法典", "en", "zh-CN"))
        assertTrue(qc.isCleanAndFaithful)
    }

    @Test
    fun `adaptive decision engine seamlessly falls back to local heuristics on timeout or missing token`() = runTest {
        val stallingTransport = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
                delay(5_000L)
                return HttpResponseData(500, "{}")
            }
        }
        val jev = JevDecisionEngine(
            httpTransport = stallingTransport,
            bearerTokenProvider = { "valid-token" },
            requestTimeoutMillis = 100L,
        )
        val adaptive = AdaptiveVibeDecisionEngine(
            jevEngine = jev,
            hasActiveToken = { true },
        )

        val res = adaptive.evaluateOutbound(
            OutboundContext(
                draft = "有人一起去下界要塞吗",
                recentChatMessages = listOf("anyone going to nether fortress?", "need blaze rods"),
                boundaryDominantLang = Languages.EN,
                boundaryArchetype = BoundaryArchetype.VANILLA_SURVIVAL,
                userPrimaryLang = Languages.ZH_CN,
            ),
        )
        assertFalse(res.evaluatedByJev)
        assertEquals(OutboundAction.AUTO_TRANSLATE, res.action)
        assertEquals(Languages.EN, res.targetLanguage)
    }

    @Test
    fun `jev decision engine surfaces TokenDance-Recovery-Action header and falls back to local engine`() = runTest {
        var receivedRecoveryAction: String? = null
        val expiredKeyTransport = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
                return HttpResponseData(
                    statusCode = 401,
                    body = """{"error":"invalid_api_key"}""",
                    headers = mapOf("TokenDance-Recovery-Action" to listOf("reauthorize_api_key")),
                )
            }
        }
        val jev = JevDecisionEngine(
            httpTransport = expiredKeyTransport,
            bearerTokenProvider = { "expired-token" },
            onRecoveryAction = { receivedRecoveryAction = it },
        )
        val adaptive = AdaptiveVibeDecisionEngine(jevEngine = jev, hasActiveToken = { true })

        val res = adaptive.classifyTerm(TermContext("Diamond Pickaxe", userPrimaryLang = Languages.ZH_CN))
        assertEquals("reauthorize_api_key", receivedRecoveryAction)
        assertFalse(res.evaluatedByJev)
        assertEquals(TermCategory.TRANSLATABLE_GAME_TERM, res.category)
    }

    @Test
    fun `jev decision engine fails over from primary ateve-jev-v1 to bocha-jev-v1 on transient error`() = runTest {
        val triedModels = mutableListOf<String>()
        val failoverTransport = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
                val model = Regex(""""model"\s*:\s*"([^"]+)"""").find(request.body.orEmpty())?.groupValues?.get(1).orEmpty()
                triedModels.add(model)
                return if (model == "ateve-jev-v1") {
                    HttpResponseData(statusCode = 503, body = """{"error":"temporarily overloaded"}""")
                } else {
                    HttpResponseData(
                        statusCode = 200,
                        body = """{"model":"bocha-jev-v1","answers":{"is_clean_and_faithful":{"type":"noul","noul":0.92}}}""",
                    )
                }
            }
        }
        val engine = JevDecisionEngine(
            httpTransport = failoverTransport,
            bearerTokenProvider = { "td-key" },
        )
        val qc = engine.inspectQuality(QualityCheckContext("Slayer Sword", "屠戮之剑", "en", "zh-CN"))
        assertEquals(listOf("ateve-jev-v1", "bocha-jev-v1"), triedModels)
        assertTrue(qc.evaluatedByJev)
        assertTrue(qc.isCleanAndFaithful)
    }

    @Test
    fun `jev decision engine stops immediately on HTTP 429 without amplifying to secondary model`() = runTest {
        val triedModels = mutableListOf<String>()
        val rateLimitedTransport = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
                val model = Regex(""""model"\s*:\s*"([^"]+)"""").find(request.body.orEmpty())?.groupValues?.get(1).orEmpty()
                triedModels.add(model)
                return HttpResponseData(
                    statusCode = 429,
                    body = """{"code":"rate_limit_exceeded","message":"达到用户并发上限(10)"}""",
                )
            }
        }
        val engine = JevDecisionEngine(
            httpTransport = rateLimitedTransport,
            bearerTokenProvider = { "td-key" },
        )
        val adaptive = AdaptiveVibeDecisionEngine(jevEngine = engine, hasActiveToken = { true })
        val qc = adaptive.inspectQuality(QualityCheckContext("Slayer Sword", "屠戮之剑", "en", "zh-CN"))
        assertEquals(listOf("ateve-jev-v1"), triedModels)
        assertFalse(qc.evaluatedByJev)
        assertTrue(qc.isCleanAndFaithful)
    }

    @Test
    fun `jev command intent router returns multiple high-confidence settings sorted by probability`() = runTest {
        val mockTransport = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
                return HttpResponseData(
                    statusCode = 200,
                    body = """
                        {
                          "model": "ateve-jev-v1",
                          "answers": {
                            "command_intent": {
                              "type": "choice",
                              "choice": "policy_never",
                              "confidence": 0.78,
                              "probabilities": {
                                "policy_never": 0.78,
                                "toggle_p2p": 0.16,
                                "clear_cache": 0.04,
                                "none": 0.02
                              }
                            }
                          }
                        }
                    """.trimIndent(),
                )
            }
        }
        val engine = JevDecisionEngine(httpTransport = mockTransport, bearerTokenProvider = { "td-key" })
        val decision = engine.routeCommandIntent(CommandIntentContext(userQuery = "我想要关闭翻译"))
        assertTrue(decision.evaluatedByJev)
        assertEquals(2, decision.candidates.size)
        assertEquals("policy_never", decision.candidates[0].actionKey)
        assertEquals("toggle_p2p", decision.candidates[1].actionKey)

        // Local heuristic fallback also recognizes natural-language Chinese intent cleanly
        val local = LocalHeuristicDecisionEngine().routeCommandIntent(CommandIntentContext(userQuery = "帮我关闭翻译顺便清缓存"))
        assertFalse(local.evaluatedByJev)
        assertTrue(local.candidates.any { it.actionKey == "policy_never" })
        assertTrue(local.candidates.any { it.actionKey == "clear_cache" })
    }
}
