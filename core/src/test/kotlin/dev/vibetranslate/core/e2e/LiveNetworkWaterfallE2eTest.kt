package dev.vibetranslate.core.e2e

import dev.vibetranslate.core.boundary.BoundaryKey
import dev.vibetranslate.core.boundary.BoundaryState
import dev.vibetranslate.core.boundary.TranslationBoundary
import dev.vibetranslate.core.cache.L1TranslationCache
import dev.vibetranslate.core.cache.L2BoundaryStore
import dev.vibetranslate.core.model.TextImportance
import dev.vibetranslate.core.net.JdkHttpClientTransport
import dev.vibetranslate.core.pipeline.ComponentAstProjector
import dev.vibetranslate.core.pipeline.DoNotTranslateGuard
import dev.vibetranslate.core.pipeline.MicroBatchScheduler
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import dev.vibetranslate.core.provider.BilibiliIndexTranslateProvider
import dev.vibetranslate.core.provider.CircuitBreaker
import dev.vibetranslate.core.provider.GoogleGtxTranslateProvider
import dev.vibetranslate.core.provider.ManagedProviderSlot
import dev.vibetranslate.core.provider.MicrosoftEdgeTranslateProvider
import dev.vibetranslate.core.provider.TokenBucketRateLimiter
import dev.vibetranslate.core.provider.WaterfallTranslationRouter
import dev.vibetranslate.core.vibe.LocalHeuristicDecisionEngine
import dev.vibetranslate.core.vibe.UserLanguageProfiler
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir

@EnabledIfSystemProperty(named = "vibetranslate.live.e2e", matches = "true")
class LiveNetworkWaterfallE2eTest {

    private data class E2eStyle(
        val rgb: Int? = null,
        val bold: Boolean = false,
        val hoverTag: String? = null,
    )

    private val gradientAdapter = object : ComponentAstProjector.GradientAdapter<E2eStyle> {
        override fun extractRgb(style: E2eStyle): Int? = style.rgb
        override fun nonColorIdentity(style: E2eStyle): Any = style.copy(rgb = null)
        override fun withRgb(baseStyle: E2eStyle, rgb24: Int): E2eStyle = baseStyle.copy(rgb = rgb24)
    }

    @Test
    fun `live E2E verifies PROBING to ACTIVE transition, rainbow AST, player shield, template reuse, and L2 WAL`(
        @TempDir tempDir: Path,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val transport = JdkHttpClientTransport()
            val guard = DoNotTranslateGuard().apply {
                updateOnlinePlayers(listOf("Dreamweaver", "Technoblade"))
            }
            val profiler = UserLanguageProfiler(osLocaleRaw = "zh_CN", mcLocaleRaw = "zh_cn")
            val l1 = L1TranslationCache(maxEntries = 512)
            val serverKey = BoundaryKey.forServer("mc.hypixel.net:25565")
            val l2Store = L2BoundaryStore(tempDir, serverKey)
            val boundary = TranslationBoundary(key = serverKey, guard = guard)

            val router = WaterfallTranslationRouter(
                listOf(
                    ManagedProviderSlot(
                        provider = BilibiliIndexTranslateProvider(
                            httpTransport = transport,
                            modelName = BilibiliIndexTranslateProvider.DEFAULT_MODEL_9B,
                            id = "bilibili_index_9b",
                        ),
                        circuitBreaker = CircuitBreaker(),
                        rateLimiter = TokenBucketRateLimiter(capacity = 20.0, refillPerSecond = 5.0),
                    ),
                    ManagedProviderSlot(
                        provider = MicrosoftEdgeTranslateProvider(transport),
                        circuitBreaker = CircuitBreaker(),
                        rateLimiter = TokenBucketRateLimiter(capacity = 20.0, refillPerSecond = 5.0),
                    ),
                    ManagedProviderSlot(
                        provider = GoogleGtxTranslateProvider(transport),
                        circuitBreaker = CircuitBreaker(),
                        rateLimiter = TokenBucketRateLimiter(capacity = 20.0, refillPerSecond = 5.0),
                    ),
                ),
            )

            val coordinator = TranslationCoordinator(
                scope = scope,
                profiler = profiler,
                guard = guard,
                l1Cache = l1,
                l2StoreProvider = { l2Store },
                decisionEngine = LocalHeuristicDecisionEngine(guard),
                batchScheduler = MicroBatchScheduler(scope, router, windowMillis = 60L, maxBatchSize = 8),
            )

            // 1. Feed 20 English server samples -> must silently transition PROBING -> ACTIVE
            for (i in 1..20) {
                coordinator.resolveSyncOrEnqueue(
                    boundary = boundary,
                    rawText = "Welcome to Floor $i of the Catacombs dungeon!",
                )
            }
            assertEquals(BoundaryState.ACTIVE, boundary.state)

            // 2. Build a rainbow-gradient AST weapon with HoverEvent + dynamic damage + online player shield
            val rainbowLetters = listOf(
                "D" to 0xFF0000,
                "r" to 0xFF5500,
                "a" to 0xFFAA00,
                "g" to 0xFFFF00,
                "o" to 0x55FF00,
                "n" to 0x00FF88,
            )
            val astRoot = ComponentAstProjector.AstNode(
                content = ComponentAstProjector.NodeContent.Text(""),
                style = E2eStyle(),
                children = rainbowLetters.map { (ch, hex) ->
                    ComponentAstProjector.AstNode(
                        content = ComponentAstProjector.NodeContent.Text(ch),
                        style = E2eStyle(rgb = hex, bold = true, hoverTag = "legendary_blade"),
                    )
                } + ComponentAstProjector.AstNode(
                    content = ComponentAstProjector.NodeContent.Text(" Blade deals 1,420 damage to Dreamweaver!"),
                    style = E2eStyle(rgb = 0x55FFFF),
                ),
            )

            val asyncFuture = CompletableFuture<ComponentAstProjector.AstNode<E2eStyle>>()
            val firstLookup = coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = astRoot,
                emptyStyle = E2eStyle(),
                mergeStyle = { p, c ->
                    E2eStyle(
                        rgb = c.rgb ?: p.rgb,
                        bold = c.bold || p.bold,
                        hoverTag = c.hoverTag ?: p.hoverTag,
                    )
                },
                gradientAdapter = gradientAdapter,
                importance = TextImportance.CHAT,
                onAstReady = { asyncFuture.complete(it) },
            )
            assertTrue(firstLookup is TranslationCoordinator.SyncResolution.MissPending)

            val translatedAst = asyncFuture.get(15, TimeUnit.SECONDS)
            val flattened = buildString {
                for (child in translatedAst.children) {
                    append((child.content as ComponentAstProjector.NodeContent.Text).value)
                }
            }
            println("[LIVE-CORE-E2E] Translated Rainbow AST -> $flattened")

            // Verify player name Dreamweaver & dynamic number 1,420 & Chinese characters & HoverTag survived!
            assertTrue(flattened.contains("Dreamweaver"), "Player name shield must preserve Dreamweaver: $flattened")
            assertTrue(flattened.contains("1,420"), "Dynamic number slot must preserve 1,420: $flattened")
            assertTrue(flattened.any { it.code in 0x4E00..0x9FFF }, "Output must contain Chinese characters: $flattened")
            assertEquals("legendary_blade", translatedAst.children.first().style.hoverTag)
            assertEquals(0xFF0000, translatedAst.children.first().style.rgb)

            // 3. Second frame with DIFFERENT number (2,850 instead of 1,420) must hit L1 synchronously in <1ms!
            val secondFrameAst = ComponentAstProjector.AstNode(
                content = ComponentAstProjector.NodeContent.Text(""),
                style = E2eStyle(),
                children = rainbowLetters.map { (ch, hex) ->
                    ComponentAstProjector.AstNode(
                        content = ComponentAstProjector.NodeContent.Text(ch),
                        style = E2eStyle(rgb = hex, bold = true, hoverTag = "legendary_blade"),
                    )
                } + ComponentAstProjector.AstNode(
                    content = ComponentAstProjector.NodeContent.Text(" Blade deals 2,850 damage to Dreamweaver!"),
                    style = E2eStyle(rgb = 0x55FFFF),
                ),
            )
            val startNs = System.nanoTime()
            val secondLookup = coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = secondFrameAst,
                emptyStyle = E2eStyle(),
                mergeStyle = { p, c ->
                    E2eStyle(
                        rgb = c.rgb ?: p.rgb,
                        bold = c.bold || p.bold,
                        hoverTag = c.hoverTag ?: p.hoverTag,
                    )
                },
                gradientAdapter = gradientAdapter,
                importance = TextImportance.CHAT,
            )
            val elapsedUs = (System.nanoTime() - startNs) / 1_000.0
            println("[LIVE-CORE-E2E] Second frame dynamic number L1 hit latency = ${"%.2f".format(elapsedUs)} us")
            assertTrue(secondLookup is TranslationCoordinator.SyncResolution.Hit)
            val secondFlattened = buildString {
                for (child in (secondLookup as TranslationCoordinator.SyncResolution.Hit).translated.children) {
                    append((child.content as ComponentAstProjector.NodeContent.Text).value)
                }
            }
            assertTrue(secondFlattened.contains("2,850"), "Dynamic template must substitute 2,850: $secondFlattened")

            // 4. Verify L2 WAL shard persisted cleanly on disk
            val walPath = tempDir.resolve("boundaries").resolve(serverKey.toDirectoryName()).resolve("wal.ndjson")
            assertTrue(Files.exists(walPath), "L2 WAL file must exist at $walPath")
            val walContent = Files.readString(walPath)
            println("[LIVE-CORE-E2E] L2 WAL persisted: ${walContent.trim()}")
            assertTrue(walContent.contains("§P0§"))
        } finally {
            scope.cancel()
        }
    }
}
