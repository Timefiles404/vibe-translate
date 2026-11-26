package dev.vibetranslate.core.provider

import dev.vibetranslate.core.auth.AuthProviderId
import dev.vibetranslate.core.auth.CredentialStore
import dev.vibetranslate.core.auth.StoredCredential
import dev.vibetranslate.core.boundary.BoundaryKey
import dev.vibetranslate.core.boundary.BoundaryProfile
import dev.vibetranslate.core.boundary.BoundaryState
import dev.vibetranslate.core.boundary.TranslationBoundary
import dev.vibetranslate.core.cache.L1TranslationCache
import dev.vibetranslate.core.cache.L2BoundaryStore
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.net.HttpRequestSpec
import dev.vibetranslate.core.net.HttpResponseData
import dev.vibetranslate.core.net.HttpTransport
import dev.vibetranslate.core.pipeline.DoNotTranslateGuard
import dev.vibetranslate.core.pipeline.MicroBatchScheduler
import dev.vibetranslate.core.pipeline.SessionEpochManager
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import dev.vibetranslate.core.vibe.LocalHeuristicDecisionEngine
import dev.vibetranslate.core.vibe.UserLanguageProfiler
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class System2WaterfallAndCoordinatorTest {

    @Test
    fun `bilibili output sanitizer strips think tags and code fences and catches repetition or placeholder loss`() {
        val clean = BilibiliOutputSanitizer.sanitize(
            sourceText = "⟦0⟧HP: {0} / {1} for §P0§",
            rawModelOutput = "<think>Let me translate carefully...</think>\n```text\n译文：⟦0⟧生命值: {0} / {1} 归属 §P0§\n```",
        )
        assertTrue(clean is BilibiliOutputSanitizer.SanitizeResult.Clean)
        assertEquals("⟦0⟧生命值: {0} / {1} 归属 §P0§", (clean as BilibiliOutputSanitizer.SanitizeResult.Clean).text)

        val repLoop = BilibiliOutputSanitizer.sanitize(
            sourceText = "Slayer Sword",
            rawModelOutput = "屠戮之剑屠戮之剑屠戮之剑屠戮之剑屠戮之剑",
        )
        assertEquals(
            BilibiliOutputSanitizer.RejectReason.REPETITION_LOOP,
            (repLoop as BilibiliOutputSanitizer.SanitizeResult.Rejected).reason,
        )

        val missingSlot = BilibiliOutputSanitizer.sanitize(
            sourceText = "Deal {0} damage to §P0§",
            rawModelOutput = "对玩家造成 {0} 点伤害", // Dropped §P0§!
        )
        assertEquals(
            BilibiliOutputSanitizer.RejectReason.PLACEHOLDER_CORRUPTED,
            (missingSlot as BilibiliOutputSanitizer.SanitizeResult.Rejected).reason,
        )
    }

    @Test
    fun `waterfall trips circuit breaker on polluted bilibili output and degrades to edge then upgrades to tier 2`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        var bilibiliCalls = 0
        var edgeAuthCalls = 0
        var edgeTranslateCalls = 0

        val transport = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
                return when {
                    request.url.contains("index-translate.bilibili.com") -> {
                        bilibiliCalls++
                        // Return a repetition loop so sanitizer rejects it!
                        HttpResponseData(
                            200,
                            """{"choices":[{"message":{"content":"复读机复读机复读机复读机复读机"}}]}""",
                        )
                    }
                    request.url.contains("edge.microsoft.com/translate/auth") -> {
                        edgeAuthCalls++
                        HttpResponseData(200, "mock.jwt.token")
                    }
                    request.url.contains("cognitive.microsofttranslator.com") -> {
                        edgeTranslateCalls++
                        HttpResponseData(200, """[{"translations":[{"text":"钻石镐","to":"zh-Hans"}]}]""")
                    }
                    request.url.contains("openrouter.ai/api/v1/chat/completions") -> {
                        assertTrue(request.body!!.contains("Aether -> 以太天境"))
                        HttpResponseData(
                            200,
                            """{"choices":[{"message":{"content":"[\"以太天境传送门\"]"}}]}""",
                        )
                    }
                    else -> HttpResponseData(500, "unexpected url ${request.url}")
                }
            }
        }

        val credStore = CredentialStore(tempDir)
        val bilibiliBreaker = CircuitBreaker(failureThreshold = 2, openCooldownMillis = 60_000L)

        val router = WaterfallTranslationRouter(
            listOf(
                ManagedProviderSlot(AuthenticatedLlmTranslateProvider.openRouterFree(credStore, transport)),
                ManagedProviderSlot(BilibiliIndexTranslateProvider(transport), circuitBreaker = bilibiliBreaker),
                ManagedProviderSlot(MicrosoftEdgeTranslateProvider(transport)),
            ),
        )

        val req = ProviderBatchRequest(listOf("Diamond Pickaxe"), "en", "zh-CN")
        val first = router.translateBatch(req)
        assertEquals("microsoft_edge", first.providerIdUsed)
        assertEquals(listOf("钻石镐"), first.translations)
        assertEquals(1, bilibiliCalls)

        val second = router.translateBatch(req)
        assertEquals("microsoft_edge", second.providerIdUsed)
        assertEquals(2, bilibiliCalls)
        assertEquals(CircuitBreaker.State.OPEN, bilibiliBreaker.state)

        // Third call skips Bilibili immediately because circuit is OPEN and reuses cached Edge JWT!
        val third = router.translateBatch(req)
        assertEquals("microsoft_edge", third.providerIdUsed)
        assertEquals(2, bilibiliCalls)
        assertEquals(1, edgeAuthCalls)
        assertEquals(3, edgeTranslateCalls)

        // Once user completes PKCE login for OpenRouter, Tier 2 automatically takes priority!
        credStore.putCredential(
            StoredCredential(
                providerId = AuthProviderId.OPENROUTER,
                accessToken = "or-pkce-user-key",
                obtainedAtEpochMs = System.currentTimeMillis(),
            ),
        )
        val upgraded = router.translateBatch(
            ProviderBatchRequest(
                texts = listOf("Aether Portal"),
                sourceLang = "en",
                targetLang = "zh-CN",
                glossaryHints = mapOf("Aether" to "以太天境"),
            ),
        )
        assertEquals("openrouter_free_tier2", upgraded.providerIdUsed)
        assertEquals(2, upgraded.tierUsed)
        assertEquals(listOf("以太天境传送门"), upgraded.translations)
    }

    @Test
    fun `translation coordinator never blocks, reuses dynamic templates from L1, and drops stale session epochs`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        val networkCallCount = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()

        val mockProvider = object : TranslationProvider {
            override val id = "mock_fast"
            override val tier = 1
            override suspend fun translateBatch(request: ProviderBatchRequest): List<String> {
                networkCallCount.incrementAndGet()
                gate.await()
                return request.texts.map { tpl ->
                    tpl.replace("Mana", "法力值").replace("Server Alert", "全服公告")
                }
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val router = WaterfallTranslationRouter(listOf(ManagedProviderSlot(mockProvider)))
            val scheduler = MicroBatchScheduler(scope, router, windowMillis = 25L, maxBatchSize = 8)
            val guard = DoNotTranslateGuard().apply { updateOnlinePlayers(listOf("Alex")) }
            val profiler = UserLanguageProfiler(osLocaleRaw = "zh_CN", mcLocaleRaw = "zh_cn")
            val l1 = L1TranslationCache()
            val epochManager = SessionEpochManager()

            val coordinator = TranslationCoordinator(
                scope = scope,
                profiler = profiler,
                guard = guard,
                l1Cache = l1,
                l2StoreProvider = { key -> L2BoundaryStore(tempDir, key) },
                decisionEngine = LocalHeuristicDecisionEngine(guard),
                batchScheduler = scheduler,
                epochManager = epochManager,
            )

            val activeBoundary = TranslationBoundary(
                key = BoundaryKey.forServer("rpg.example.com"),
                initialProfile = BoundaryProfile(
                    boundaryId = "server:test",
                    state = BoundaryState.ACTIVE,
                    dominantLanguage = Languages.EN,
                ),
                guard = guard,
            )

            val callbackResult = CompletableDeferred<String>()
            // 1. Cache miss returns immediately without waiting for `gate`!
            val syncMiss = coordinator.resolveSyncOrEnqueue(
                boundary = activeBoundary,
                rawText = "Mana: 340 / 500 (Alex)",
                onTranslatedReady = { callbackResult.complete(it) },
            )
            assertTrue(syncMiss is TranslationCoordinator.SyncResolution.MissPending)

            // Unblock provider and await async callback
            gate.complete(Unit)
            val delivered = withTimeout(3_000L) { callbackResult.await() }
            assertEquals("法力值: 340 / 500 (Alex)", delivered)
            assertEquals(1, networkCallCount.get())

            // 2. Subsequent HUD frame with changed numbers (480 / 500) hits L1 synchronously with ZERO network calls!
            val nextHudFrame = coordinator.resolveSyncOrEnqueue(
                boundary = activeBoundary,
                rawText = "Mana: 480 / 500 (Alex)",
            )
            assertTrue(nextHudFrame is TranslationCoordinator.SyncResolution.Hit)
            assertEquals(
                "法力值: 480 / 500 (Alex)",
                (nextHudFrame as TranslationCoordinator.SyncResolution.Hit).translated,
            )
            assertEquals(1, networkCallCount.get())

            // 3. Epoch protection: advancing epoch before async callback drops stale server callback
            val slowGate = CompletableDeferred<Unit>()
            val slowRouter = WaterfallTranslationRouter(
                listOf(
                    ManagedProviderSlot(
                        object : TranslationProvider {
                            override val id = "slow"
                            override val tier = 1
                            override suspend fun translateBatch(request: ProviderBatchRequest): List<String> {
                                slowGate.await()
                                return request.texts.map { "过期消息译文" }
                            }
                        },
                    ),
                ),
            )
            val coord2 = TranslationCoordinator(
                scope = scope,
                profiler = profiler,
                guard = guard,
                l1Cache = L1TranslationCache(),
                l2StoreProvider = { key -> L2BoundaryStore(tempDir, key) },
                decisionEngine = LocalHeuristicDecisionEngine(guard),
                batchScheduler = MicroBatchScheduler(scope, slowRouter, windowMillis = 15L),
                epochManager = epochManager,
            )

            var staleCallbackInvoked: String? = null
            coord2.resolveSyncOrEnqueue(
                boundary = activeBoundary,
                rawText = "Server Alert: Dragon spawning soon",
                onTranslatedReady = { staleCallbackInvoked = it },
            )
            // Player disconnects / switches server -> increment epoch!
            epochManager.advanceEpoch()
            slowGate.complete(Unit)
            kotlinx.coroutines.delay(120L)
            assertNull(staleCallbackInvoked)
        } finally {
            scope.cancel()
        }
    }
}
