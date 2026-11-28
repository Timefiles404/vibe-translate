package dev.vibetranslate.core.pipeline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ResourcePackFontAnalyzerTest {

    @Test
    fun `parses wynncraft space font and encodes exact pixel compensation shifts`() {
        val spaceJson = """
            {
              "providers": [
                {
                  "type": "space",
                  "advances": {
                    "\uDB00\uDC01": 1,
                    "\uDB00\uDC02": 2,
                    "\uDB00\uDC04": 4,
                    "\uDB00\uDC08": 8,
                    "\uDB00\uDC10": 16,
                    "\uDB00\uDC16": 22,
                    "\uDAFF\uDFFF": -1,
                    "\uDAFF\uDFF8": -8
                  }
                }
              ]
            }
        """.trimIndent()

        val profile = ResourcePackFontAnalyzer.analyzeFontStack("minecraft:space", listOf(spaceJson))
        assertTrue(profile.isPureIconOrSpaceFont)
        assertFalse(profile.hasAbnormalAscentOnText)
        assertEquals(22, profile.spaceAdvanceOf(0xD0016))
        assertEquals(-1, profile.spaceAdvanceOf(0xCFFFF))

        // Direct 1-glyph hit for +22px
        val shift22 = profile.encodePixelShift(22)
        assertNotNull(shift22)
        assertEquals(0xD0016, shift22!!.codePointAt(0))

        // Greedy multi-glyph decomposition for +13px (8 + 4 + 1)
        val shift13 = profile.encodePixelShift(13)
        assertNotNull(shift13)
        var sum = 0
        var i = 0
        while (i < shift13!!.length) {
            val cp = shift13.codePointAt(i)
            sum += profile.spaceAdvanceOf(cp)!!
            i += Character.charCount(cp)
        }
        assertEquals(13, sum)
    }

    @Test
    fun `distinguishes normal stylized text font from Y-offset HUD font, pill icon font, and invisible font`() {
        val stylizedLatinJson = """
            {
              "providers": [
                {
                  "type": "bitmap",
                  "file": "minecraft:font/language/wynncraft.png",
                  "ascent": 7,
                  "height": 8,
                  "chars": ["ABCDEFGHIJKLMNOPQRSTUVWXYZ", "abcdefghijklmnopqrstuvwxyz"]
                }
              ]
            }
        """.trimIndent()
        val stylized = ResourcePackFontAnalyzer.analyzeFontStack("minecraft:language/wynncraft", listOf(stylizedLatinJson))
        assertFalse(stylized.isPureIconOrSpaceFont)
        assertFalse(stylized.hasAbnormalAscentOnText)
        assertFalse(stylized.isInvisibleFont)
        assertTrue('A'.code in stylized.textBitmapCodePoints)

        val yOffsetHudJson = """
            {
              "providers": [
                {
                  "type": "bitmap",
                  "file": "minecraft:font/hud/dialogue/body_0.png",
                  "ascent": -38,
                  "height": 8,
                  "chars": ["ABCDEFGHIJKLMNOPQRSTUVWXYZ", "abcdefghijklmnopqrstuvwxyz"]
                }
              ]
            }
        """.trimIndent()
        val yOffset = ResourcePackFontAnalyzer.analyzeFontStack("minecraft:hud/dialogue/text/wynncraft/body_0", listOf(yOffsetHudJson))
        assertTrue(yOffset.hasAbnormalAscentOnText)
        assertEquals(-38, yOffset.minTextAscent)

        val bannerPillJson = """
            {
              "providers": [
                {
                  "type": "bitmap",
                  "file": "minecraft:font/banner/pill.png",
                  "ascent": 7,
                  "height": 9,
                  "chars": ["\uE00D\uE00F\uE002\uE03D\uE03F\uE032\uE060\uE062"]
                }
              ]
            }
        """.trimIndent()
        val pill = ResourcePackFontAnalyzer.analyzeFontStack("minecraft:banner/pill", listOf(bannerPillJson))
        assertTrue(pill.isPureIconOrSpaceFont)
        assertTrue(pill.isProtectedCodePoint(0xE00D))
        assertTrue(pill.isProtectedCodePoint(0xE03D))

        val invisibleJson = """
            {
              "providers": [
                {
                  "type": "bitmap",
                  "file": "minecraft:font/invisible.png",
                  "ascent": -32768,
                  "height": 0,
                  "chars": ["0123456789abcdef"]
                }
              ]
            }
        """.trimIndent()
        val invisible = ResourcePackFontAnalyzer.analyzeFontStack("minecraft:invisible", listOf(invisibleJson))
        assertTrue(invisible.isInvisibleFont)
        assertTrue(invisible.isProtectedCodePoint('a'.code))
    }

    @Test
    fun `detects non-PUA space overrides like U+2064 inside minecraft default font`() {
        val defaultOverrideJson = """
            {
              "providers": [
                { "type": "reference", "id": "minecraft:include/default" },
                { "type": "space", "advances": { " ": 4, "\u200C": 0, "\u2064": -1 } },
                { "type": "bitmap", "file": "minecraft:font/nonlatin_european.png", "ascent": 7, "height": 8, "chars": ["¡¢£¤¥¦§¨©"] },
                { "type": "bitmap", "file": "minecraft:font/chat_icons.png", "ascent": 7, "height": 9, "chars": ["\uE010\uE011"] }
              ]
            }
        """.trimIndent()

        val profile = ResourcePackFontAnalyzer.analyzeFontStack("minecraft:default", listOf(defaultOverrideJson))
        assertTrue(profile.supportsCjk)
        assertFalse(profile.isPureIconOrSpaceFont)
        // Ordinary space, ZWNJ, and section sign § MUST NEVER be isolated as protected atoms!
        assertFalse(profile.isProtectedCodePoint(' '.code))
        assertFalse(profile.isSpaceCodePoint(' '.code))
        assertFalse(profile.isProtectedCodePoint('§'.code))
        assertFalse(profile.isProtectedCodePoint(0x200C))
        // Non-PUA negative space override U+2064 and PUA bitmap icons MUST stay protected!
        assertTrue(profile.isSpaceCodePoint(0x2064))
        assertEquals(-1, profile.spaceAdvanceOf(0x2064))
        assertTrue(profile.isProtectedCodePoint(0xE010))
        assertFalse(profile.isProtectedCodePoint('H'.code))
    }

    @Test
    fun `recognizes split-provider custom HUD text fonts as text with abnormal ascent instead of pure icons`() {
        val splitProvidersJson = """
            {
              "providers": [
                { "type": "bitmap", "file": "minecraft:font/dialogue/a_f.png", "ascent": -42, "height": 14, "chars": ["ABCDEF"] },
                { "type": "bitmap", "file": "minecraft:font/dialogue/g_l.png", "ascent": -42, "height": 14, "chars": ["GHIJKL"] },
                { "type": "bitmap", "file": "minecraft:font/dialogue/a_l_low.png", "ascent": -42, "height": 14, "chars": ["abcdefghijkl"] }
              ]
            }
        """.trimIndent()

        val profile = ResourcePackFontAnalyzer.analyzeFontStack("custom:hud/dialogue_body", listOf(splitProvidersJson))
        assertFalse(profile.isPureIconOrSpaceFont)
        assertTrue(profile.hasAbnormalAscentOnText)
        assertEquals(-42, profile.minTextAscent)
    }

    @Test
    fun `cjk typography cleaner removes awkward spaces between chinese chars while preserving latin gaps`() {
        assertEquals("国王的招募", ComponentAstProjector.normalizeCjkSpacing("国王的 招募"))
        assertEquals("来降低粒子数量，还能减少", ComponentAstProjector.normalizeCjkSpacing("来 降低 粒子 数量 ， 还能 减少"))
        assertEquals("按住 Shift 以按 5 修改", ComponentAstProjector.normalizeCjkSpacing("按住 Shift 以按 5 修改"))
    }

    @Test
    fun `adaptive hud stream debouncer settles typewriter growth and accepts instant switches quickly`() {
        var now = 1_000L
        val debouncer = dev.vibetranslate.core.ux.AdaptiveHudStreamDebouncer(clockMillis = { now })

        val s1 = debouncer.observe(listOf("Hey"))!!
        assertFalse(s1.readyToTranslate)
        now += 70L
        val s2 = debouncer.observe(listOf("Hey, Bob!"))!!
        assertTrue(s2.isStreamingGrowth)
        assertFalse(s2.readyToTranslate)
        now += 70L
        val s3 = debouncer.observe(listOf("Hey, Bob! Ready to go?"))!!
        assertTrue(s3.isStreamingGrowth)
        assertFalse(s3.readyToTranslate)

        // Still within settle window at +200ms
        now += 200L
        assertFalse(debouncer.currentSnapshot()!!.readyToTranslate)
        // Past settle window at +420ms -> ready for ONE clean full-sentence translation!
        now += 220L
        assertTrue(debouncer.currentSnapshot()!!.readyToTranslate)

        // Instant screen switch (not prefix growth) settles in 160ms
        now += 100L
        val swap = debouncer.observe(listOf("Create a Character", "Shadestepper", "Hide and oneshot"))!!
        assertFalse(swap.isStreamingGrowth)
        assertFalse(swap.readyToTranslate)
        now += 170L
        assertTrue(debouncer.currentSnapshot()!!.readyToTranslate)
    }

    @Test
    fun `ux preferences store persists alt mode, opacity, and dock cleanly`() {
        val tempDir = java.nio.file.Files.createTempDirectory("vibe-ux-prefs-test")
        try {
            val store = dev.vibetranslate.core.ux.UxPreferencesStore(tempDir)
            assertEquals(dev.vibetranslate.core.ux.UxPreferences.DEFAULT, store.load())

            val custom = dev.vibetranslate.core.ux.UxPreferences(
                altDisplayMode = dev.vibetranslate.core.ux.AltDisplayMode.DEFAULT_ORIGINAL_ALT_TRANSLATED,
                companionEnabled = true,
                companionOpacity = 0.65f,
                companionDock = dev.vibetranslate.core.ux.CompanionDockMode.TOP_RIGHT,
            )
            store.save(custom)
            assertEquals(custom, store.load())
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
