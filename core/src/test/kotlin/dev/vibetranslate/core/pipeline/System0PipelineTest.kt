package dev.vibetranslate.core.pipeline

import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.ux.DraftEscapeHatch
import dev.vibetranslate.core.ux.TripleSpaceDetector
import dev.vibetranslate.core.vibe.FastLanguageDetector
import dev.vibetranslate.core.vibe.UserLanguageProfiler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class System0PipelineTest {

    private data class MockStyle(
        val colorHex: String? = null,
        val bold: Boolean = false,
        val fontId: String? = null,
        val hoverEventId: String? = null,
        val clickCommand: String? = null,
    ) {
        fun mergeChild(child: MockStyle): MockStyle = MockStyle(
            colorHex = child.colorHex ?: this.colorHex,
            bold = child.bold || this.bold,
            fontId = child.fontId ?: this.fontId,
            hoverEventId = child.hoverEventId ?: this.hoverEventId,
            clickCommand = child.clickCommand ?: this.clickCommand,
        )
    }

    @Test
    fun `fast language detector distinguishes major scripts and variants`() {
        assertEquals(Languages.ZH_CN, FastLanguageDetector.detect("有人一起去打末影龙吗").language)
        assertEquals(Languages.ZH_TW, FastLanguageDetector.detect("請確認伺服器連線狀態與裝備等級").language)
        assertEquals(Languages.JA, FastLanguageDetector.detect("エンダードラゴンを倒しに行こう").language)
        assertEquals(Languages.KO, FastLanguageDetector.detect("같이 엔더 드래곤 잡으러 갈 사람").language)
        assertEquals(Languages.RU, FastLanguageDetector.detect("Кто пойдет убивать дракона края").language)
        assertEquals(Languages.EN, FastLanguageDetector.detect("Anyone going to the End spawn with diamond sword?").language)
        assertEquals(Languages.UNKNOWN, FastLanguageDetector.detect("12345 + 67%").language)
    }

    @Test
    fun `user language profiler weights chat input with exponential decay`() {
        var nowMs = 1_000_000L
        // Chinese player using English MC client (common among modpack players)
        val profiler = UserLanguageProfiler(
            osLocaleRaw = "zh_CN",
            mcLocaleRaw = "en_us",
            clockMillis = { nowMs },
        )
        // Before any chat input, MC locale (0.30) outweighs OS locale (0.15)
        assertEquals(Languages.EN, profiler.preferredLanguage())

        // Player sends Chinese chat messages -> 0.55 chat weight immediately shifts profile to zh-CN
        profiler.recordPlayerChatInput("大家都在出生点集合吗")
        nowMs += 5_000L
        profiler.recordPlayerChatInput("我带了两组末影珍珠")
        assertEquals(Languages.ZH_CN, profiler.preferredLanguage())

        // Slash commands are ignored by profiler
        profiler.recordPlayerChatInput("/gamemode creative")
        assertEquals(Languages.ZH_CN, profiler.preferredLanguage())
    }

    @Test
    fun `do-not-translate guard skips noise and shields online player names longest-first`() {
        val guard = DoNotTranslateGuard()
        guard.updateOnlinePlayers(listOf("Dream", "Dreamweaver", "Bob"))

        assertTrue(guard.inspect("/tp Dreamweaver 100 64 -20") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("https://modrinth.com/mod/vibe-translate") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("-124, 64, 892") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("X: 120 Y: 65 Z: -30") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("1,420 / 2,000") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("VIII") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("create:brass_casing") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("[Shift]") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("\uE001\uE002") is DoNotTranslateGuard.GuardDecision.Skip)
        assertTrue(guard.inspect("Dreamweaver") is DoNotTranslateGuard.GuardDecision.Skip)

        // Word-boundary check: "Bob" must not corrupt "Bobber", while "Dreamweaver" matches whole before "Dream"
        val decision = guard.inspect("Dreamweaver gave Bob a Fishing Bobber while Dream watched!")
        assertTrue(decision is DoNotTranslateGuard.GuardDecision.Proceed)
        val proceed = decision as DoNotTranslateGuard.GuardDecision.Proceed
        assertEquals("§P0§ gave §P1§ a Fishing Bobber while §P2§ watched!", proceed.maskedText)
        assertEquals(listOf("Dreamweaver", "Bob", "Dream"), proceed.shieldedPlayers)

        val restored = guard.restorePlayers("§P0§ 给了 §P1§ 一个浮漂，§P2§ 在旁边看着！", proceed.shieldedPlayers)
        assertEquals("Dreamweaver 给了 Bob 一个浮漂，Dream 在旁边看着！", restored)
    }

    @Test
    fun `template normalizer extracts dynamic numbers without touching AST or player placeholders`() {
        val raw = "⟦0⟧HP: 1,420 / 2,000 ⟦1⟧(+12.5/s) Cooldown 02:45 for §P0§"
        val norm = TemplateNormalizer.normalize(raw)
        assertEquals("⟦0⟧HP: {0} / {1} ⟦1⟧(+{2}/s) Cooldown {3} for §P0§", norm.template)
        assertEquals(listOf("1,420", "2,000", "12.5", "02:45"), norm.arguments)

        val nextFrame = TemplateNormalizer.normalize("⟦0⟧HP: 985 / 2,000 ⟦1⟧(+15.0/s) Cooldown 02:44 for §P0§")
        assertEquals(norm.template, nextFrame.template)

        val restored = TemplateNormalizer.restore("⟦0⟧生命值: {0} / {1} ⟦1⟧(+{2}/秒) 冷却 {3} 目标 §P0§", nextFrame.arguments)
        assertEquals("⟦0⟧生命值: 985 / 2,000 ⟦1⟧(+15.0/秒) 冷却 02:44 目标 §P0§", restored)
    }

    @Test
    fun `lossless component AST preserves exact style references across normal and reordered slots`() {
        val empty = MockStyle()
        val iconStyle = MockStyle(colorHex = "#FFD700", fontId = "custom:rpg_icons")
        val titleStyle = MockStyle(colorHex = "#FF5555", bold = true, hoverEventId = "show_item:slayer")
        val dmgStyle = MockStyle(colorHex = "#55FF55", clickCommand = "/stats dmg")

        val tree = ComponentAstProjector.AstNode(
            content = ComponentAstProjector.NodeContent.Text(""),
            style = empty,
            children = listOf(
                ComponentAstProjector.AstNode(
                    content = ComponentAstProjector.NodeContent.Text("\uE005 "),
                    style = iconStyle,
                ),
                ComponentAstProjector.AstNode(
                    content = ComponentAstProjector.NodeContent.Text("Slayer Sword "),
                    style = titleStyle,
                ),
                ComponentAstProjector.AstNode(
                    content = ComponentAstProjector.NodeContent.Text("+15 DMG"),
                    style = dmgStyle,
                ),
            ),
        )

        val projected = ComponentAstProjector.project(tree, empty) { p, c -> p.mergeChild(c) }
        assertEquals("⟦0⟧Slayer Sword ⟦1⟧+15 DMG", projected.encodedText)
        assertEquals(2, projected.styleTable.size)

        // 1. Natural order reassembly
        val rebuilt = ComponentAstProjector.reassemble(projected, "⟦0⟧屠戮之剑 ⟦1⟧+15 伤害")
        assertEquals(3, rebuilt.children.size)
        assertEquals("\uE005 ", (rebuilt.children[0].content as ComponentAstProjector.NodeContent.Text).value)
        assertEquals(iconStyle, rebuilt.children[0].style)
        assertEquals("屠戮之剑 ", (rebuilt.children[1].content as ComponentAstProjector.NodeContent.Text).value)
        assertEquals(titleStyle, rebuilt.children[1].style)
        assertEquals("+15 伤害", (rebuilt.children[2].content as ComponentAstProjector.NodeContent.Text).value)
        assertEquals(dmgStyle, rebuilt.children[2].style)

        // 2. Grammar-reordered slots (⟦1⟧ before ⟦0⟧) keep their respective styles
        val reordered = ComponentAstProjector.reassemble(projected, "⟦1⟧+15 伤害 ⟦0⟧屠戮之剑")
        assertEquals(3, reordered.children.size)
        assertEquals(dmgStyle, reordered.children[1].style)
        assertEquals(titleStyle, reordered.children[2].style)

        // 3. Corrupted out-of-bounds index safely returns original root unmodified
        val fallback = ComponentAstProjector.reassemble(projected, "⟦99⟧坏掉的槽位")
        assertSame(tree, fallback)
    }

    @Test
    fun `triple space detector enforces 450ms window, IME guard, non-space reset, and space stripping`() {
        var now = 10_000L
        val detector = TripleSpaceDetector(windowMillis = 450L, clockMillis = { now })

        // Typing normal English words with spaces ("a b c ") within 450ms must NOT trigger
        assertFalse(detector.onSpacePressed())
        now += 80L
        detector.onNonSpaceKeyPressed()
        assertFalse(detector.onSpacePressed())
        now += 80L
        detector.onNonSpaceKeyPressed()
        assertFalse(detector.onSpacePressed())

        // IME composing space must NOT trigger
        detector.reset()
        assertFalse(detector.onSpacePressed(isImeComposing = true))
        assertFalse(detector.onSpacePressed(isImeComposing = false))
        assertFalse(detector.onSpacePressed(isImeComposing = false))

        // Slow triple space (> 450ms) does not trigger, then 3rd within last 450ms window triggers
        detector.reset()
        now = 20_000L
        assertFalse(detector.onSpacePressed())
        now = 20_300L
        assertFalse(detector.onSpacePressed())
        now = 20_500L // 20_500 - 20_000 = 500ms > 450ms
        assertFalse(detector.onSpacePressed())
        now = 20_700L // 20_700 - 20_300 = 400ms <= 450ms!
        assertTrue(detector.onSpacePressed())

        // Trailing space stripping
        val (cleaned, newCursor) = detector.stripMisTypedSpaces("你好世界   ", cursorPosition = 7)
        assertEquals("你好世界", cleaned)
        assertEquals(4, newCursor)

        // Backtick escape hatch
        val escaped = DraftEscapeHatch.inspect("`不要翻译这句话")
        assertTrue(escaped is DraftEscapeHatch.Result.BypassOnce)
        assertEquals("不要翻译这句话", (escaped as DraftEscapeHatch.Result.BypassOnce).strippedMessage)
    }
}
