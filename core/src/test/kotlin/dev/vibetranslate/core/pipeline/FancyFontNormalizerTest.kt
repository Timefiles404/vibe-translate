package dev.vibetranslate.core.pipeline

import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.vibe.FastLanguageDetector
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FancyFontNormalizerTest {

    @Test
    fun `pure ascii returns identical instance with zero allocation`() {
        val raw = "Fixate: Distortion decays at a halved rate +30%"
        assertSame(raw, FancyFontNormalizer.normalize(raw))
    }

    @Test
    fun `normalizes minecraft small caps into clean translatable english`() {
        val smallCaps = "Fɪxᴀᴛᴇ: ᴅɪꜱᴛᴏʀᴛɪᴏɴ ᴅᴇᴄᴀʏꜱ ᴀᴛ ᴀ ʜᴀʟᴠᴇᴅ ʀᴀᴛᴇ!"
        val normalized = FancyFontNormalizer.normalize(smallCaps)
        assertEquals("Fixate: distortion decays at a halved rate!", normalized)

        val det = FastLanguageDetector.detect(smallCaps)
        assertEquals(Languages.EN, det.language)
        assertTrue(det.confidence >= 0.65)
    }

    @Test
    fun `normalizes mathematical bold italic script fraktur double-struck sans monospace and digits`() {
        assertEquals("Bold Text 30%", FancyFontNormalizer.normalize("𝐁𝐨𝐥𝐝 𝐓𝐞𝐱𝐭 𝟑𝟎%"))
        assertEquals("Italic 123", FancyFontNormalizer.normalize("𝐼𝑡𝑎𝑙𝑖𝑐 𝟙𝟚𝟛"))
        assertEquals("Meteor Shower +30%", FancyFontNormalizer.normalize("𝗠𝗲𝘁𝗲𝗼𝗿 𝗦𝗵𝗼𝘄𝗲𝗿 +𝟯𝟬%"))
        assertEquals("Distortion", FancyFontNormalizer.normalize("𝒟𝒾𝓈𝓉𝑜𝓇𝓉𝒾𝑜𝓃"))
        assertEquals("Ability", FancyFontNormalizer.normalize("𝔸𝕓𝕚𝕝𝕚𝕥𝕪"))
        assertEquals("Monospace 98", FancyFontNormalizer.normalize("𝙼𝚘𝚗𝚘𝚜𝚙𝚊𝚌𝚎 𝟿𝟾"))
        assertEquals("h B C H N P Q R Z", FancyFontNormalizer.normalize("ℎ ℬ ℂ ℍ ℕ ℙ ℚ ℝ ℤ"))
    }

    @Test
    fun `normalizes fullwidth superscript subscript and circled numbers without touching chinese punctuation`() {
        assertEquals("Level 30 +15%", FancyFontNormalizer.normalize("Ｌｅｖｅｌ ３０ ＋１５％"))
        assertEquals("Damage +30% (12)", FancyFontNormalizer.normalize("Damage ⁺³⁰% ⁽¹²⁾"))
        assertEquals("Tier 2: A1", FancyFontNormalizer.normalize("Tier ②: Ⓐ₁"))
        // CJK punctuation must remain untouched!
        assertEquals("你好，世界！", FancyFontNormalizer.normalize("你好，世界！"))
    }

    @Test
    fun `strips negative space pua kerning chars and decodes wynncraft banner pua only for banner fonts`() {
        val withNegSpace = "\uF801\uF82CFixate:\uDAFF\uDFFF Distortion"
        assertEquals("Fixate: Distortion", FancyFontNormalizer.normalize(withNegSpace))

        // Wynncraft banner/box PUA "LEGENDARY 105" (\uE04B=\uE040+11='L', etc.)
        val wynnBox = "\uE04B\uE044\uE046\uE044\uE04D\uE043\uE040\uE051\uE058\uE020\uE031\uE030\uE035"
        assertEquals("LEGENDARY 105", FancyFontNormalizer.decodeFontSpecificPua(wynnBox, "minecraft:banner/box"))
        // Unrelated default font must NEVER decode PUA icons
        assertEquals(wynnBox, FancyFontNormalizer.decodeFontSpecificPua(wynnBox, "minecraft:default"))
        assertEquals(wynnBox, FancyFontNormalizer.decodeFontSpecificPua(wynnBox, null))
    }

    @Test
    fun `ast projector and guard recognize surrogate-pair fancy text and skip internal snake_case ids`() {
        val node = ComponentAstProjector.AstNode(
            content = ComponentAstProjector.NodeContent.Text("◆ 𝐌𝐞𝐭𝐞𝐨𝐫 𝐒𝐡𝐨𝐰𝐞𝐫 +³⁰%"),
            style = "purple",
        )
        val projected = ComponentAstProjector.project(node, "default") { _, c -> c }
        assertTrue(projected.hasTranslatableSlots)

        val guard = DoNotTranslateGuard()
        val decision = guard.inspect(projected.encodedText)
        assertTrue(decision is DoNotTranslateGuard.GuardDecision.Proceed)
        val masked = (decision as DoNotTranslateGuard.GuardDecision.Proceed).maskedText
        assertTrue(masked.contains("Meteor Shower +30%"), "Expected normalized text, got: $masked")

        // TemplateNormalizer extracts normalized fancy numbers cleanly
        val tpl = TemplateNormalizer.normalize(masked)
        assertEquals(listOf("30"), tpl.arguments)

        // Internal map sign IDs like `ctt_Lobby_Sign_125` must be skipped
        val skipId = guard.inspect("⟦0⟧ctt_Lobby_Sign_125")
        assertTrue(skipId is DoNotTranslateGuard.GuardDecision.Skip)
    }

    @Test
    fun `containsNonAsciiLetters distinguishes cjk from pure ascii and pua icons`() {
        assertFalse(FancyFontNormalizer.containsNonAsciiLetters("Fixate: +30% ◆ \uE001"))
        assertTrue(FancyFontNormalizer.containsNonAsciiLetters("◆ 凝视：扭曲速率减半"))
        assertTrue(FancyFontNormalizer.containsNonAsciiLetters("メテオシャワー"))
    }

    @Test
    fun `ast projector splits custom PUA texture-font runs into untouched fixed pieces while translating prose`() {
        val node = ComponentAstProjector.AstNode(
            content = ComponentAstProjector.NodeContent.Text("\uE101\uF801\uE102 Tier 2 Relic"),
            style = "custom_icon_font",
        )
        val projected = ComponentAstProjector.project(node, "default") { _, c -> c }
        assertTrue(projected.hasTranslatableSlots)
        assertEquals("⟦0⟧ Tier 2 Relic", projected.encodedText)

        val rebuilt = ComponentAstProjector.reassemble(projected, "⟦0⟧ 二级文物")
        val rendered = rebuilt.children.joinToString("") { child ->
            when (val c = child.content) {
                is ComponentAstProjector.NodeContent.Text -> c.value
                is ComponentAstProjector.NodeContent.ImmutableAtom -> c.label
            }
        }
        assertEquals("\uE101\uF801\uE102 二级文物", rendered)

        // MultiLineCohesionPlanner must never flatten PUA icon rows into plain prose
        val groups = MultiLineCohesionPlanner.planGroups(
            listOf("\uE101\uE102 Tier 2 Relic", "All the signs here", "are showing garbled text."),
        )
        assertEquals(2, groups.size)
        assertFalse(groups[0].isMultiLine)
        assertTrue(groups[1].isMultiLine)
        assertEquals("All the signs here are showing garbled text.", groups[1].mergedText)
    }

    @Test
    fun `ast projector never collapses PUA-separated slots when translator reorders or drops markers`() {
        val root = ComponentAstProjector.AstNode(
            content = ComponentAstProjector.NodeContent.Text(""),
            style = "root",
            children = listOf(
                ComponentAstProjector.AstNode(ComponentAstProjector.NodeContent.Text("\uE001"), "icon"),
                ComponentAstProjector.AstNode(ComponentAstProjector.NodeContent.Text("Left-Click to select"), "hud"),
                ComponentAstProjector.AstNode(ComponentAstProjector.NodeContent.Text("\uF808\uE002"), "icon"),
                ComponentAstProjector.AstNode(ComponentAstProjector.NodeContent.Text("Scroll up/down to browse"), "hud"),
            ),
        )
        val projected = ComponentAstProjector.project(root, "root") { _, c -> c }
        assertEquals(2, projected.styleTable.size)

        // Translator reordered markers (⟦1⟧ before ⟦0⟧): each slot MUST stay pinned beside its own icon
        val reordered = ComponentAstProjector.reassemble(projected, "⟦1⟧上下滚动浏览⟦0⟧左键选择")
        val rendered = reordered.children.joinToString("") { (it.content as ComponentAstProjector.NodeContent.Text).value }
        assertEquals("\uE001左键选择\uF808\uE002上下滚动浏览", rendered)

        // Translator dropped ⟦1⟧ across PUA separator: safely fall back to originalRoot unmodified!
        val dropped = ComponentAstProjector.reassemble(projected, "⟦0⟧左键选择 上下滚动浏览")
        assertSame(root, dropped)
    }

    @Test
    fun `spacing font id detector recognizes common resource-pack cursor shift fonts`() {
        assertTrue(FancyFontNormalizer.isSpacingOrOffsetFontId("space:default"))
        assertTrue(FancyFontNormalizer.isSpacingOrOffsetFontId("wynn:space"))
        assertTrue(FancyFontNormalizer.isSpacingOrOffsetFontId("minecraft:space/negative"))
        assertTrue(FancyFontNormalizer.isSpacingOrOffsetFontId("itemsadder:negative_spaces"))
        assertFalse(FancyFontNormalizer.isSpacingOrOffsetFontId("minecraft:default"))
        assertFalse(FancyFontNormalizer.isSpacingOrOffsetFontId("wynn:banner/pill"))
    }
}
