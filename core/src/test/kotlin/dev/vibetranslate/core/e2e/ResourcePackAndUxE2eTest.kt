package dev.vibetranslate.core.e2e

import dev.vibetranslate.core.boundary.BoundaryKey
import dev.vibetranslate.core.boundary.BoundaryState
import dev.vibetranslate.core.boundary.TranslationBoundary
import dev.vibetranslate.core.cache.L1TranslationCache
import dev.vibetranslate.core.cache.L2BoundaryStore
import dev.vibetranslate.core.model.TextImportance
import dev.vibetranslate.core.pipeline.ComponentAstProjector
import dev.vibetranslate.core.pipeline.DoNotTranslateGuard
import dev.vibetranslate.core.pipeline.MicroBatchScheduler
import dev.vibetranslate.core.pipeline.ResourcePackFontAnalyzer
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import dev.vibetranslate.core.provider.CircuitBreaker
import dev.vibetranslate.core.provider.ManagedProviderSlot
import dev.vibetranslate.core.provider.ProviderBatchRequest
import dev.vibetranslate.core.provider.TokenBucketRateLimiter
import dev.vibetranslate.core.provider.TranslationProvider
import dev.vibetranslate.core.provider.WaterfallTranslationRouter
import dev.vibetranslate.core.ux.AdaptiveHudStreamDebouncer
import dev.vibetranslate.core.ux.AltDisplayMode
import dev.vibetranslate.core.ux.CompanionDockMode
import dev.vibetranslate.core.ux.SplashCommandId
import dev.vibetranslate.core.ux.SplashCommandPaletteStateMachine
import dev.vibetranslate.core.ux.UxPreferences
import dev.vibetranslate.core.ux.UxPreferencesStore
import dev.vibetranslate.core.vibe.CommandIntentContext
import dev.vibetranslate.core.vibe.JevQuestionBank
import dev.vibetranslate.core.vibe.LocalHeuristicDecisionEngine
import dev.vibetranslate.core.vibe.UserLanguageProfiler
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Deterministic full-stack E2E tests replaying real heavy-resource-pack server patterns
 * (vanilla `include/space` + `nonlatin_european.png` + custom server fonts, multi-slot
 * chat prefixes, banner/pill badges, typewriter HUD dialogues, Alt display modes, and
 * Splash/Jev natural-language command routing).
 */
class ResourcePackAndUxE2eTest {

    private data class MockStyle(
        val fontId: String = "minecraft:default",
        val rgb: Int? = null,
        val bold: Boolean = false,
        val clickUrl: String? = null,
    )

    private class DeterministicTranslator(
        private val mapping: Map<String, String>,
    ) : TranslationProvider {
        override val id: String = "mock_e2e_translator"
        override val tier: Int = 1
        override fun isAvailable(): Boolean = true
        override suspend fun translateBatch(request: ProviderBatchRequest): List<String> {
            return request.texts.map { raw -> mapping[raw] ?: raw }
        }
    }

    @Test
    fun `full E2E replays heavy custom resource pack font stack, banner pill, and multi-line chat prefix without breaking styles or spacing`(
        @TempDir tempDir: Path,
    ) {
        // 1. Analyze realistic vanilla + custom server font stack
        val vanillaSpaceJson = """
            {"providers":[{"type":"space","advances":{" ":4,"\u200c":0}}]}
        """.trimIndent()
        val vanillaDefaultJson = """
            {
              "providers": [
                {"type":"reference","id":"minecraft:include/space"},
                {"type":"bitmap","file":"minecraft:font/nonlatin_european.png","ascent":7,"chars":["§¡¢£¤¥¦¨©"]},
                {"type":"bitmap","file":"minecraft:font/ascii.png","ascent":7,"chars":["ABCDEFGHIJKLMNOP","QRSTUVWXYZabcdef"]}
              ]
            }
        """.trimIndent()
        val serverDefaultOverrideJson = """
            {
              "providers": [
                {"type":"space","advances":{"\u2064":-1}},
                {"type":"bitmap","file":"server:font/chat_icons.png","height":8,"ascent":7,"chars":["\uE010\uE011"]}
              ]
            }
        """.trimIndent()
        val bannerPillJson = """
            {
              "providers": [
                {"type":"space","advances":{"\uD9FF\uDFFF":-1,"\uDA00\uDC02":2}},
                {"type":"bitmap","file":"server:font/banner_pill.png","height":10,"ascent":8,"chars":["\uE060\uE062","\uE00D\uE00F\uE002"]}
              ]
            }
        """.trimIndent()
        val hudDialogueBody0Json = """
            {
              "providers": [
                {"type":"bitmap","file":"server:font/body_upper.png","height":7,"ascent":-12,"chars":["ABCDEFGHIJKLM"]},
                {"type":"bitmap","file":"server:font/body_lower.png","height":7,"ascent":-12,"chars":["nopqrstuvwxyz"]}
              ]
            }
        """.trimIndent()

        val defaultProfile = ResourcePackFontAnalyzer.analyzeFontStack(
            fontId = "minecraft:default",
            jsonDocuments = listOf(vanillaDefaultJson, serverDefaultOverrideJson),
            referenceLoader = { ref -> if (ref == "minecraft:include/space") listOf(vanillaSpaceJson) else emptyList() },
        )
        val pillProfile = ResourcePackFontAnalyzer.analyzeFontStack("minecraft:banner/pill", listOf(bannerPillJson))
        val dialogueProfile = ResourcePackFontAnalyzer.analyzeFontStack("minecraft:hud/dialogue/body_0", listOf(hudDialogueBody0Json))

        assertFalse(defaultProfile.isProtectedCodePoint(' '.code), "Ordinary ASCII space must never shatter sentences")
        assertFalse(defaultProfile.isProtectedCodePoint('§'.code), "Section sign must never be isolated as an icon")
        assertFalse(defaultProfile.isProtectedCodePoint(0x200C), "ZWNJ must never shatter sentences")
        assertTrue(defaultProfile.isProtectedCodePoint(0x2064), "Custom negative-space U+2064 must stay protected")
        assertTrue(defaultProfile.isProtectedCodePoint(0xE010), "Custom chat PUA icon must stay protected")
        assertTrue(pillProfile.isPureIconOrSpaceFont, "Banner pill font with PUA glyphs must be pure icon font")
        assertFalse(dialogueProfile.isPureIconOrSpaceFont, "Split-provider HUD body font must be recognized as text")
        assertTrue(dialogueProfile.hasAbnormalAscentOnText, "HUD body font with ascent=-12 must flag abnormal ascent")
        assertEquals(-12, dialogueProfile.minTextAscent)

        // 2. Run real multi-line chat + mob banner/pill through Coordinator with mock translator that emits noisy spaces
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val guard = DoNotTranslateGuard().apply { updateOnlinePlayers(listOf("Famiglist")) }
            val profiler = UserLanguageProfiler(osLocaleRaw = "zh_CN", mcLocaleRaw = "zh_cn")
            val l1 = L1TranslationCache(maxEntries = 256)
            val key = BoundaryKey.forServer("play.example-rpg.net:25565")
            val l2 = L2BoundaryStore(tempDir, key)
            val boundary = TranslationBoundary(key = key, guard = guard)

            val chatEncoded = "⟦0⟧ Use \"§C0§\" to lower the particle count and reduce⟦1⟧lag! For more information, visit ⟦2⟧example.com"
            val chatTranslatedNoisy = "⟦0⟧ 使用 “§C0§” 来 降低 粒子 数量 并 减少⟦1⟧延迟 ！ 如需 更多 信息 ， 请 访问 ⟦2⟧example.com"
            val mobEncoded = "⟦0⟧Grook"

            val provider = DeterministicTranslator(
                mapOf(
                    chatEncoded to chatTranslatedNoisy,
                    mobEncoded to "⟦0⟧格鲁克",
                ),
            )
            val router = WaterfallTranslationRouter(
                listOf(ManagedProviderSlot(provider, CircuitBreaker(), TokenBucketRateLimiter(50.0, 20.0))),
            )
            val coordinator = TranslationCoordinator(
                scope = scope,
                profiler = profiler,
                guard = guard,
                l1Cache = l1,
                l2StoreProvider = { l2 },
                decisionEngine = LocalHeuristicDecisionEngine(guard),
                batchScheduler = MicroBatchScheduler(scope, router, windowMillis = 20L, maxBatchSize = 8),
            )

            // Transition PROBING -> ACTIVE
            repeat(20) { i ->
                coordinator.resolveSyncOrEnqueue(boundary, "Welcome adventurer number $i to the realm!")
            }
            assertEquals(BoundaryState.ACTIVE, boundary.state)

            // Build real multi-line chat AST with chat/prefix ImmutableAtoms + ClickEvent link
            val chatAst = ComponentAstProjector.AstNode(
                content = ComponentAstProjector.NodeContent.Text(""),
                style = MockStyle(),
                children = listOf(
                    ComponentAstProjector.AstNode(
                        ComponentAstProjector.NodeContent.ImmutableAtom("\uE01B"),
                        MockStyle(fontId = "minecraft:chat/prefix", rgb = 0xA0AEC0),
                    ),
                    ComponentAstProjector.AstNode(
                        ComponentAstProjector.NodeContent.Text(" Use \"/particles\" to lower the particle count and reduce"),
                        MockStyle(rgb = 0xA0AEC0),
                    ),
                    ComponentAstProjector.AstNode(
                        ComponentAstProjector.NodeContent.Text("\n"),
                        MockStyle(rgb = 0xA0AEC0),
                    ),
                    ComponentAstProjector.AstNode(
                        ComponentAstProjector.NodeContent.ImmutableAtom("\uE001"),
                        MockStyle(fontId = "minecraft:chat/prefix", rgb = 0xA0AEC0),
                    ),
                    ComponentAstProjector.AstNode(
                        ComponentAstProjector.NodeContent.Text(" "),
                        MockStyle(rgb = 0xA0AEC0),
                    ),
                    ComponentAstProjector.AstNode(
                        ComponentAstProjector.NodeContent.Text("lag! For more information, visit "),
                        MockStyle(rgb = 0xA0AEC0),
                    ),
                    ComponentAstProjector.AstNode(
                        ComponentAstProjector.NodeContent.Text("example.com"),
                        MockStyle(rgb = 0x77AEFC, clickUrl = "https://example.com"),
                    ),
                ),
            )

            val chatFuture = CompletableFuture<ComponentAstProjector.AstNode<MockStyle>>()
            coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = chatAst,
                emptyStyle = MockStyle(),
                mergeStyle = { _, c -> c },
                importance = TextImportance.CHAT,
                onAstReady = { chatFuture.complete(it) },
            )
            val resultChat = chatFuture.get(5, TimeUnit.SECONDS)

            // Verify structure & CJK spacing cleanup & click link preservation
            assertEquals(7, resultChat.children.size)
            assertEquals("minecraft:chat/prefix", resultChat.children[0].style.fontId)
            val line1 = (resultChat.children[1].content as ComponentAstProjector.NodeContent.Text).value
            assertTrue(line1.contains("/particles"), "Inline command /particles must survive §C0§ shield: $line1")
            assertFalse(line1.contains("粒子 数量"), "Awkward CJK spaces must be cleaned: $line1")
            assertTrue(line1.contains("降低粒子数量并减少"), "Line 1 must have clean CJK spacing: $line1")
            assertEquals("\n", (resultChat.children[2].content as ComponentAstProjector.NodeContent.Text).value)
            assertEquals("minecraft:chat/prefix", resultChat.children[3].style.fontId)
            val line2 = (resultChat.children[5].content as ComponentAstProjector.NodeContent.Text).value
            assertFalse(line2.contains("更多 信息"), "Line 2 awkward CJK spaces must be cleaned: $line2")
            val linkNode = resultChat.children[6]
            assertEquals("https://example.com", linkNode.style.clickUrl)
            assertEquals(0x77AEFC, linkNode.style.rgb)

            // Verify banner/pill NPC nametag preserves pill atom 100% untouched
            val mobAst = ComponentAstProjector.AstNode(
                content = ComponentAstProjector.NodeContent.Text(""),
                style = MockStyle(),
                children = listOf(
                    ComponentAstProjector.AstNode(
                        ComponentAstProjector.NodeContent.Text("Grook"),
                        MockStyle(rgb = 0x55FF55),
                    ),
                    ComponentAstProjector.AstNode(
                        ComponentAstProjector.NodeContent.Text(" "),
                        MockStyle(),
                    ),
                    ComponentAstProjector.AstNode(
                        ComponentAstProjector.NodeContent.ImmutableAtom("\uE00D\uE00F\uE002"),
                        MockStyle(fontId = "minecraft:banner/pill", rgb = 0xFFFFFF),
                    ),
                ),
            )
            val mobFuture = CompletableFuture<ComponentAstProjector.AstNode<MockStyle>>()
            coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = mobAst,
                emptyStyle = MockStyle(),
                mergeStyle = { _, c -> c },
                importance = TextImportance.STANDARD_UI,
                onAstReady = { mobFuture.complete(it) },
            )
            val resultMob = mobFuture.get(5, TimeUnit.SECONDS)
            assertEquals("格鲁克", (resultMob.children[0].content as ComponentAstProjector.NodeContent.Text).value)
            val pillAtom = resultMob.children[2]
            assertTrue(pillAtom.content is ComponentAstProjector.NodeContent.ImmutableAtom)
            assertEquals("\uE00D\uE00F\uE002", (pillAtom.content as ComponentAstProjector.NodeContent.ImmutableAtom).label)
            assertEquals("minecraft:banner/pill", pillAtom.style.fontId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `full E2E verifies typewriter debouncer keepAlive, Alt display mode preferences, and Splash or Jev intent routing`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        // 1. Typewriter stream debouncer + keepAlive lifecycle
        var clock = 10_000L
        val debouncer = AdaptiveHudStreamDebouncer(clockMillis = { clock })
        val frames = listOf(
            listOf("Caravan Driver", "Unfort"),
            listOf("Caravan Driver", "Unfortunately so."),
            listOf("Caravan Driver", "Unfortunately so. Luckily, it's not that far"),
            listOf("Caravan Driver", "Unfortunately so. Luckily, it's not that far from here."),
        )
        for (frame in frames) {
            val snap = debouncer.observe(frame)
            assertNotNull(snap)
            assertFalse(snap!!.readyToTranslate, "Must NOT translate partial typewriter frame: $frame")
            clock += 80L
        }
        // Settle after typewriter stops
        clock += 420L
        val settled = debouncer.currentSnapshot()
        assertNotNull(settled)
        assertTrue(settled!!.readyToTranslate, "Must become ready once typewriter settles")
        assertEquals("Unfortunately so. Luckily, it's not that far from here.", settled.lines[1])

        // Keep-alive keeps dialogue visible while HUD timer is still active (even past staleTimeoutMs)
        clock += 2_000L
        debouncer.keepAlive()
        clock += 2_000L
        assertNotNull(debouncer.currentSnapshot(), "keepAlive() must keep active HUD card alive")

        // Instant switch (e.g. character selection scroll) settles in 160ms
        val switched = debouncer.observe(listOf("Shadestepper", "Hide and oneshot"))
        assertNotNull(switched)
        assertFalse(switched!!.isStreamingGrowth)
        clock += 170L
        assertTrue(debouncer.currentSnapshot()!!.readyToTranslate)

        // 2. UxPreferencesStore atomic persistence & clamping
        val store = UxPreferencesStore(tempDir)
        assertEquals(AltDisplayMode.DEFAULT_TRANSLATED_ALT_ORIGINAL, store.load().altDisplayMode)
        val customPrefs = UxPreferences(
            altDisplayMode = AltDisplayMode.DEFAULT_ORIGINAL_ALT_TRANSLATED,
            companionOpacity = 0.65f,
            companionDock = CompanionDockMode.TOP_RIGHT,
            companionEnabled = true,
        )
        store.save(customPrefs)
        val reloaded = store.load()
        assertEquals(customPrefs, reloaded)

        // 3. Splash Command Palette keyword filter & offline / Jev natural-language intent routing
        val palette = SplashCommandPaletteStateMachine()
        val openOutcome = palette.openFromTripleSpace("alttrans")
        assertTrue(openOutcome.matchedPreTypedCommand)
        assertEquals(SplashCommandId.ALT_PEEK_TRANSLATION, palette.confirmSelection()?.id)

        val engine = LocalHeuristicDecisionEngine(DoNotTranslateGuard())
        val ctxToOrig = CommandIntentContext(
            userQuery = "我想平时显示原文，按住alt再看翻译",
            currentPolicy = "contextual",
            altDisplayMode = "default_translated_alt_original",
            p2pEnabled = true,
            traceEnabled = false,
            jevConnected = false,
        )
        val routedToOrig = engine.routeCommandIntent(ctxToOrig)
        assertEquals("alt_peek_translation", routedToOrig.candidates.firstOrNull()?.actionKey)

        val ctxToTrans = ctxToOrig.copy(
            userQuery = "恢复默认翻译按alt看原文",
            altDisplayMode = "default_original_alt_translated",
        )
        val routedToTrans = engine.routeCommandIntent(ctxToTrans)
        assertEquals("alt_peek_original", routedToTrans.candidates.firstOrNull()?.actionKey)

        // Verify Jev schema payload includes alt_display_mode and strictly ASCII English criteria
        val jevReq = JevQuestionBank.buildCommandIntentRequest(ctxToOrig)
        assertTrue(jevReq.state.containsKey("alt_display_mode"))
        assertTrue(jevReq.questions["command_intent"]!!.criteria.toString().contains("alt_peek_translation"))

        // 4. Verify custom drag coordinates persistence and unfinished-sentence debounce grace
        val draggedPrefs = customPrefs.copy(companionCustomX = 0.72f, companionCustomY = 0.25f)
        store.save(draggedPrefs)
        val reloadedDragged = store.load()
        assertTrue(reloadedDragged.hasCustomCompanionPosition)
        assertEquals(0.72f, reloadedDragged.companionCustomX)
        assertEquals(0.25f, reloadedDragged.companionCustomY)

        // Unfinished typewriter fragment ("... recruits! Jus") waits longer than a finished sentence
        debouncer.observe(listOf("Good luck out there, recruits!"))
        clock += 70L
        debouncer.observe(listOf("Good luck out there, recruits! Jus"))
        clock += 420L
        assertFalse(debouncer.currentSnapshot()!!.readyToTranslate, "Unfinished mid-word fragment must NOT fire at 420ms")
        clock += 200L
        assertTrue(debouncer.currentSnapshot()!!.readyToTranslate, "Must eventually settle after 580ms grace")
    }

    @Test
    fun `priority micro-batch scheduler preempts background holograms for crosshair-focused text and protects 12-letter icon sheets`() = runBlocking {
        // 1. 12-letter ASCII profession icon sheet (A..L) MUST be classified as pure icon font (< 24 letters)
        val professionIconsJson = """
            {
              "providers": [
                {"type":"bitmap","file":"minecraft:font/professions.png","height":9,"ascent":8,"chars":["ABCDEFGHIJKL"]}
              ]
            }
        """.trimIndent()
        val profProfile = ResourcePackFontAnalyzer.analyzeFontStack("minecraft:professions", listOf(professionIconsJson))
        assertTrue(profProfile.isPureIconOrSpaceFont, "12-letter A..L icon sheet must be pure icon font")
        assertTrue(profProfile.isProtectedCodePoint('E'.code), "Profession icon 'E' must be protected")
        assertTrue(profProfile.isProtectedCodePoint('J'.code), "Profession icon 'J' must be protected")

        // 2. Flood scheduler with 16 PRIORITY_LOW background holograms while dispatch slot is busy,
        //    then verify a PRIORITY_URGENT looked-at hologram jumps ahead into the next dispatched batch!
        val dispatchedBatches = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val slowProvider = object : TranslationProvider {
            override val id: String = "priority_probe_provider"
            override val tier: Int = 1
            override fun isAvailable(): Boolean = true
            override suspend fun translateBatch(request: ProviderBatchRequest): List<String> {
                dispatchedBatches.add(request.texts.toList())
                kotlinx.coroutines.delay(90L)
                return request.texts.map { "ZH:$it" }
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val router = WaterfallTranslationRouter(
                listOf(ManagedProviderSlot(slowProvider, CircuitBreaker(), TokenBucketRateLimiter(100.0, 100.0))),
            )
            val scheduler = MicroBatchScheduler(
                scope = scope,
                router = router,
                windowMillis = 80L,
                maxBatchSize = 4,
                maxConcurrentDispatches = 1,
                urgentWindowMillis = 15L,
            )
            val key = BoundaryKey.forServer("play.priority-test.net:25565")

            // Enqueue 4 low-priority items to occupy the single active dispatch slot immediately
            val firstWave = (1..4).map { idx ->
                scope.async(Dispatchers.IO) {
                    scheduler.enqueue(key, "en", "zh-CN", "BG_FIRST_$idx", priority = MicroBatchScheduler.PRIORITY_LOW)
                }
            }
            kotlinx.coroutines.delay(20L)

            // Queue 8 more low-priority background holograms behind the camera
            val lowQueue = (5..12).map { idx ->
                scope.async(Dispatchers.IO) {
                    scheduler.enqueue(key, "en", "zh-CN", "BG_FAR_$idx", priority = MicroBatchScheduler.PRIORITY_LOW)
                }
            }
            kotlinx.coroutines.delay(15L)

            // Now player looks directly at a hologram (PRIORITY_URGENT) AND promotes BG_FAR_11 via gaze boost!
            val urgentJob = scope.async(Dispatchers.IO) {
                scheduler.enqueue(key, "en", "zh-CN", "LOOKED_AT_NPC", priority = MicroBatchScheduler.PRIORITY_URGENT)
            }
            scheduler.boostPriority(key, "en", "zh-CN", "BG_FAR_11", MicroBatchScheduler.PRIORITY_URGENT)

            val urgentResult = urgentJob.await()
            assertEquals("ZH:LOOKED_AT_NPC", urgentResult)
            firstWave.forEach { it.await() }
            lowQueue.forEach { it.await() }

            // Batch #0 was the already-running firstWave; Batch #1 MUST contain BOTH our urgent looked-at hologram
            // AND the gaze-boosted BG_FAR_11 packed together right at the front of the queue!
            assertTrue(dispatchedBatches.size >= 3, "Expected >= 3 batches, got ${dispatchedBatches.size}")
            val secondBatch = dispatchedBatches[1]
            assertTrue("LOOKED_AT_NPC" in secondBatch, "Looked-at hologram must preempt low-priority queue: $dispatchedBatches")
            assertTrue("BG_FAR_11" in secondBatch, "Gaze-boosted hologram must join urgent batch: $dispatchedBatches")
        } finally {
            scope.cancel()
        }
    }
}
