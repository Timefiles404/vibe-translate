package dev.vibetranslate.core.diag

import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.OutboundPolicy
import dev.vibetranslate.core.net.HttpRequestSpec
import dev.vibetranslate.core.net.HttpResponseData
import dev.vibetranslate.core.net.HttpTransport
import dev.vibetranslate.core.net.StickyDirectFirstTransport
import dev.vibetranslate.core.pipeline.DoNotTranslateGuard
import dev.vibetranslate.core.pipeline.TemplateNormalizer
import java.io.IOException
import kotlinx.coroutines.test.runTest
import dev.vibetranslate.core.provider.CircuitBreaker
import dev.vibetranslate.core.provider.ManagedProviderSlot
import dev.vibetranslate.core.provider.ProviderBatchRequest
import dev.vibetranslate.core.provider.TranslationProvider
import dev.vibetranslate.core.ux.OutboundDraftAnalyzer
import dev.vibetranslate.core.ux.SplashCommandId
import dev.vibetranslate.core.ux.SplashCommandPaletteStateMachine
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DiagnosticsAndPaletteTest {

    @Test
    fun `secret sanitizer strips Bearer tokens, API keys, and JWTs from events and reports`() {
        val raw = "Failed Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payloadpayload.sigsignature " +
            "with sk-proj-1234567890abcdef and td_secret_abcdef123456 and api_key=MY_SECRET_999"
        val clean = DiagnosticsRecorder.sanitizeSecrets(raw)

        assertFalse(clean.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(clean.contains("sk-proj-1234567890abcdef"))
        assertFalse(clean.contains("td_secret_abcdef123456"))
        assertFalse(clean.contains("MY_SECRET_999"))
        assertTrue(clean.contains("[REDACTED"))
    }

    @Test
    fun `diagnostics recorder tracks provider metrics, hook errors, and writes sanitized markdown report`() {
        val traced = mutableListOf<String>()
        var now = 1_735_000_000_000L
        val recorder = DiagnosticsRecorder(
            maxEvents = 20,
            clockMillis = { now },
            traceSink = { traced.add(it) },
        )
        recorder.liveTraceEnabled = true

        recorder.recordL1Hit()
        recorder.recordL1Hit()
        recorder.recordL1Miss()
        recorder.recordL2Hit()
        recorder.recordProviderCall("bilibili_index_9b", success = true, latencyMs = 240L, batchSize = 3)
        recorder.recordProviderCall(
            "bilibili_index_9b",
            success = false,
            latencyMs = 800L,
            error = "Bearer super_secret_token_9999 timeout",
        )
        recorder.recordJevCall("evaluateOutbound", "ateve-jev-v1", success = true, latencyMs = 190L)
        recorder.recordHookError("TooltipHook", IllegalStateException("Unexpected sk-live-secret987654321"))
        recorder.updateProbeResults(
            listOf(
                ProbeResult("Proxy", true, 0L, "HTTP 127.0.0.1:7890"),
                ProbeResult("Bilibili 9B", true, 310L, "HTTP 200"),
            ),
        )

        assertTrue(traced.isNotEmpty())
        assertTrue(traced.none { it.contains("super_secret_token_9999") || it.contains("sk-live-secret987654321") })

        val dummyProvider = object : TranslationProvider {
            override val id: String = "bilibili_index_9b"
            override val tier: Int = 1
            override suspend fun translateBatch(request: ProviderBatchRequest): List<String> = request.texts
        }
        val slot = ManagedProviderSlot(dummyProvider, CircuitBreaker())
        val snapshots = recorder.snapshotProviders(listOf(slot))
        assertEquals(1, snapshots.size)
        assertEquals(2L, snapshots[0].calls)
        assertEquals(1L, snapshots[0].successes)
        assertEquals(1L, snapshots[0].failures)
        assertFalse(snapshots[0].lastError.orEmpty().contains("super_secret_token_9999"))

        val env = EnvironmentDiagnosticSnapshot(
            modVersion = "0.1.0",
            platformName = "Fabric",
            mcVersion = "26.3",
            javaVersion = "25",
            osName = "Windows 11",
            osLocale = "zh-CN",
            mcLocale = "zh_cn",
            preferredLanguage = "zh",
            detectedProxy = "HTTP 127.0.0.1:7890",
            sessionEpoch = 3L,
            l1Entries = 42,
            l1Hits = recorder.l1Hits.get(),
            l1Misses = recorder.l1Misses.get(),
            l2Hits = recorder.l2Hits.get(),
            bypassedCount = recorder.bypassedCount.get(),
            tokenDanceConnected = true,
            openRouterConnected = false,
            developerMode = true,
            liveTraceEnabled = true,
            activeBoundary = BoundaryDiagnosticSnapshot(
                boundaryId = "server:abcdef1234567890",
                state = "ACTIVE",
                dominantLanguage = "en",
                archetype = "VANILLA_SURVIVAL",
                outboundPolicy = "CONTEXTUAL",
                sampleCount = 20,
                necessityScore = 2.8,
                l2EntryCount = 15,
                directoryPath = "/tmp/server",
            ),
            packBoundary = BoundaryDiagnosticSnapshot(
                boundaryId = "pack:1234567890abcdef",
                state = "DORMANT",
                dominantLanguage = "zh",
                archetype = "VANILLA_SURVIVAL",
                outboundPolicy = "UNSET",
                sampleCount = 20,
                necessityScore = 0.0,
                l2EntryCount = 0,
                directoryPath = "/tmp/pack",
            ),
        )

        val tempDir: Path = Files.createTempDirectory("vibe-diag-test")
        try {
            val file = recorder.writeMarkdownReport(tempDir, env, snapshots)
            assertTrue(Files.exists(file))
            val content = Files.readString(file)
            assertTrue(content.contains("# Vibe Translate Diagnostics Report"))
            assertTrue(content.contains("bilibili_index_9b"))
            assertTrue(content.contains("TooltipHook"))
            assertTrue(content.contains("ateve-jev-v1"))
            assertFalse(content.contains("super_secret_token_9999"))
            assertFalse(content.contains("sk-live-secret987654321"))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `pre-typed diag followed by triple-space focuses diag directly and executes on Enter`() {
        var now = 1_000L
        val palette = SplashCommandPaletteStateMachine(idlePromoteMillis = 380L, clockMillis = { now })

        val outcome = palette.openFromTripleSpace("diag")
        assertEquals(SplashCommandPaletteStateMachine.Mode.FOCUSED, outcome.mode)
        assertTrue(outcome.matchedPreTypedCommand)
        assertEquals("diag", outcome.capturedToken)
        assertEquals(SplashCommandId.EXPORT_DIAG, palette.currentSelection()?.id)

        val executed = palette.confirmSelection()
        assertNotNull(executed)
        assertEquals(SplashCommandId.EXPORT_DIAG, executed!!.id)
        assertFalse(palette.isOpen)
    }

    @Test
    fun `triple-space with empty or normal text hides when continuing to type within grace window`() {
        var now = 5_000L
        val palette = SplashCommandPaletteStateMachine(idlePromoteMillis = 380L, clockMillis = { now })

        val outcome = palette.openFromTripleSpace("hello world")
        assertEquals(SplashCommandPaletteStateMachine.Mode.PEEKING, outcome.mode)
        assertFalse(outcome.matchedPreTypedCommand)

        // 120ms later user keeps typing 'a' -> panel hides and passes char to chat
        now += 120L
        val charRes = palette.onCharTyped('a')
        assertEquals(SplashCommandPaletteStateMachine.CharResult.HIDE_AND_PASS_TO_CHAT, charRes)
        assertFalse(palette.isOpen)
    }

    @Test
    fun `pausing or pressing Space again promotes panel to FOCUSED where typing filters and Esc cancels`() {
        var now = 10_000L
        val palette = SplashCommandPaletteStateMachine(idlePromoteMillis = 380L, clockMillis = { now })

        // Case 1: User pauses > 380ms -> typing filters commands instead of hiding!
        palette.openFromTripleSpace("")
        assertEquals(SplashCommandPaletteStateMachine.Mode.PEEKING, palette.mode)
        now += 450L
        assertEquals(SplashCommandPaletteStateMachine.CharResult.CONSUMED_BY_FILTER, palette.onCharTyped('d'))
        assertEquals(SplashCommandPaletteStateMachine.CharResult.CONSUMED_BY_FILTER, palette.onCharTyped('e'))
        assertEquals(SplashCommandPaletteStateMachine.CharResult.CONSUMED_BY_FILTER, palette.onCharTyped('v'))
        assertEquals(SplashCommandPaletteStateMachine.Mode.FOCUSED, palette.mode)
        assertEquals(SplashCommandId.DEV_PANEL, palette.currentSelection()?.id)

        // Esc cancels and closes cleanly
        assertTrue(palette.onEscapePressed())
        assertFalse(palette.isOpen)
        assertNull(palette.currentSelection())

        // Case 2: Pressing Space while PEEKING locks panel open in FOCUSED mode
        palette.openFromTripleSpace("")
        now += 50L
        assertTrue(palette.onSpacePressed())
        assertEquals(SplashCommandPaletteStateMachine.Mode.FOCUSED, palette.mode)

        // Up/Down navigation cycles cleanly
        val first = palette.currentSelection()?.id
        assertTrue(palette.onNavigateDown())
        val second = palette.currentSelection()?.id
        assertTrue(first != second)
        assertTrue(palette.onNavigateUp())
        assertEquals(first, palette.currentSelection()?.id)
    }

    @Test
    fun `template normalizer extracts numbers with attached units and guard skips leaderboard usernames`() {
        val pingNorm = TemplateNormalizer.normalize("⟦0⟧Ping: ⟦1⟧439ms")
        assertEquals("⟦0⟧Ping: ⟦1⟧{0}ms", pingNorm.template)
        assertEquals(listOf("439"), pingNorm.arguments)
        assertEquals("⟦0⟧延迟：⟦1⟧439ms", TemplateNormalizer.restore("⟦0⟧延迟：⟦1⟧{0}ms", pingNorm.arguments))

        val guard = DoNotTranslateGuard()
        assertTrue(guard.inspect("⟦0⟧NightHeartless⟦1⟧ [MEOW]") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("⟦0⟧offlist_⟦1⟧ [ΘREBLΘ]") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("⟦0⟧TheFirstOracle⟦1⟧ [RISING✪]") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("⟦0⟧engie_ninja") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("⟦0⟧hokky0930⟦1⟧ [200JP]") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("⟦0⟧Quest Master") is DoNotTranslateGuard.GuardDecision.Proceed)
        assertTrue(guard.inspect("⟦0⟧Weekly Wins") is DoNotTranslateGuard.GuardDecision.Proceed)
        assertTrue(guard.inspect("⟦0⟧You can find the Arcade Machines") is DoNotTranslateGuard.GuardDecision.Proceed)
    }

    @Test
    fun `outbound draft analyzer parses whispers and previews live language indicator badge`() {
        val whisper = OutboundDraftAnalyzer.previewBadge(
            rawDraft = "/msg Bob 一起打龙吗",
            isBoundaryDormant = false,
            boundaryDominantLang = Languages.EN,
            outboundPolicy = OutboundPolicy.ALWAYS,
            userPreferredLang = Languages.ZH_CN,
        )
        assertTrue(whisper.parsed.isWhisper)
        assertEquals("/msg Bob ", whisper.parsed.commandPrefix)
        assertEquals("一起打龙吗", whisper.parsed.messageBody)
        assertEquals("私·→EN", whisper.label)
        assertEquals(OutboundDraftAnalyzer.BadgeTone.TRANSLATE, whisper.tone)

        val bypassWhisper = OutboundDraftAnalyzer.previewBadge(
            rawDraft = "/r `你好朋友",
            isBoundaryDormant = false,
            boundaryDominantLang = Languages.EN,
            outboundPolicy = OutboundPolicy.ALWAYS,
            userPreferredLang = Languages.ZH_CN,
        )
        assertTrue(bypassWhisper.parsed.isEscapeBypass)
        assertEquals("你好朋友", bypassWhisper.parsed.messageBody)
        assertEquals(OutboundDraftAnalyzer.BadgeTone.BYPASS, bypassWhisper.tone)

        val cmd = OutboundDraftAnalyzer.previewBadge(
            rawDraft = "/spawn",
            isBoundaryDormant = false,
            boundaryDominantLang = Languages.EN,
            outboundPolicy = OutboundPolicy.ALWAYS,
            userPreferredLang = Languages.ZH_CN,
        )
        assertTrue(cmd.parsed.isCommandOnly)
        assertEquals("CMD", cmd.label)
    }

    @Test
    fun `sticky direct-first transport bypasses proxy by default and sticks host to proxy only after direct failure`() = runTest {
        var now = 1_000L
        val calls = mutableListOf<String>()
        var failDirectForGoogle = true
        var failProxyForGoogle = false

        val direct = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
                calls.add("DIRECT:${request.url}")
                if (failDirectForGoogle && request.url.contains("googleapis.com")) {
                    throw IOException("Connection timed out")
                }
                return HttpResponseData(200, "direct-ok")
            }
        }
        val proxy = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
                calls.add("PROXY:${request.url}")
                if (failProxyForGoogle && request.url.contains("googleapis.com")) {
                    throw IOException("Proxy refused")
                }
                return HttpResponseData(200, "proxy-ok")
            }
        }

        val transport = StickyDirectFirstTransport(
            directTransport = direct,
            proxyTransport = proxy,
            isProxyAvailable = { true },
            stickyTtlMillis = 60_000L,
            clockMillis = { now },
        )

        // 1. Reachable host (Bilibili) goes DIRECT and never touches proxy
        val r1 = transport.execute(HttpRequestSpec("GET", "https://index-translate.bilibili.com/v1"))
        assertEquals("direct-ok", r1.body)
        assertEquals(listOf("DIRECT:https://index-translate.bilibili.com/v1"), calls)
        assertFalse(transport.isHostStuckToProxy("index-translate.bilibili.com"))

        // 2. Blocked host (Google) tries DIRECT first, fails over to PROXY, and sticks!
        calls.clear()
        val r2 = transport.execute(HttpRequestSpec("GET", "https://translate.googleapis.com/gtx"))
        assertEquals("proxy-ok", r2.body)
        assertEquals(
            listOf(
                "DIRECT:https://translate.googleapis.com/gtx",
                "PROXY:https://translate.googleapis.com/gtx",
            ),
            calls,
        )
        assertTrue(transport.isHostStuckToProxy("translate.googleapis.com"))

        // 3. Second call to Google skips DIRECT and goes straight to PROXY (sticky!)
        calls.clear()
        val r3 = transport.execute(HttpRequestSpec("GET", "https://translate.googleapis.com/gtx"))
        assertEquals("proxy-ok", r3.body)
        assertEquals(listOf("PROXY:https://translate.googleapis.com/gtx"), calls)

        // 4. If proxy turns off later, fails back to DIRECT and unsticks
        calls.clear()
        failDirectForGoogle = false
        failProxyForGoogle = true
        val r4 = transport.execute(HttpRequestSpec("GET", "https://translate.googleapis.com/gtx"))
        assertEquals("direct-ok", r4.body)
        assertFalse(transport.isHostStuckToProxy("translate.googleapis.com"))
    }
}
