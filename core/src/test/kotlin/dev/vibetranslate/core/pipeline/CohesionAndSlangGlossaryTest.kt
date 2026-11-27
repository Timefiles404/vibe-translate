package dev.vibetranslate.core.pipeline

import dev.vibetranslate.core.model.Languages
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CohesionAndSlangGlossaryTest {

    @Test
    fun `gamer slang glossary matches slang with strict word boundaries and ignores substrings`() {
        val hints1 = GamerSlangGlossary.matchHints(
            texts = listOf("bro tf was that, ty for the carry! wb"),
            sourceLang = Languages.EN,
            targetLang = Languages.ZH_CN,
        )
        assertTrue(hints1.containsKey("bro"))
        assertTrue(hints1.containsKey("tf"))
        assertTrue(hints1.containsKey("ty"))
        assertTrue(hints1.containsKey("wb"))
        assertTrue(hints1.containsKey("carry"))

        // Short abbreviations must NOT falsely match substrings in regular words!
        val hints2 = GamerSlangGlossary.matchHints(
            texts = listOf("Bring fresh bread to the city outfit near the zombie"),
            sourceLang = Languages.EN,
            targetLang = Languages.ZH_CN,
        )
        assertFalse(hints2.containsKey("br"))
        assertFalse(hints2.containsKey("ty"))
        assertFalse(hints2.containsKey("tf"))
        assertFalse(hints2.containsKey("mb"))

        // Custom per-boundary glossary overrides built-in defaults
        val overrideHints = GamerSlangGlossary.matchHints(
            texts = listOf("ty bro"),
            sourceLang = Languages.EN,
            targetLang = Languages.ZH_CN,
            boundaryHints = mapOf("bro" to "探窟搭档"),
        )
        assertEquals("探窟搭档", overrideHints["bro"])
        assertEquals("谢谢", overrideHints["ty"])
    }

    @Test
    fun `multi-line cohesion planner merges wrapped prose sentences without merging key-value rows`() {
        val scoreboardAndLore = listOf(
            "ARCADE GAMES",
            "View: Top 10",
            "Players: All",
            "You can find the Arcade Machines",
            "room straight ahead!",
            "Ping: 439ms",
            "Holders of this Relic report that it feels warm",
            "and comfortable to the touch, even in cold climates.",
            "CLICK TO VIEW",
        )

        val groups = MultiLineCohesionPlanner.planGroups(scoreboardAndLore)
        val mergedMulti = groups.filter { it.isMultiLine }
        assertEquals(2, mergedMulti.size)
        assertEquals("You can find the Arcade Machines room straight ahead!", mergedMulti[0].mergedText)
        assertEquals(3, mergedMulti[0].startIndex)
        assertEquals(4, mergedMulti[0].endIndexInclusive)

        assertEquals(
            "Holders of this Relic report that it feels warm and comfortable to the touch, even in cold climates.",
            mergedMulti[1].mergedText,
        )
        assertEquals(6, mergedMulti[1].startIndex)
        assertEquals(7, mergedMulti[1].endIndexInclusive)

        // Proportional natural re-split across 2 lines
        val split = MultiLineCohesionPlanner.splitTranslatedAcrossLines(
            "持有这件遗物的人表示，即使在寒冷气候中它摸起来也温暖舒适。",
            mergedMulti[1].lineWeights,
        )
        assertEquals(2, split.size)
        assertTrue(split[0].isNotBlank())
        assertTrue(split[1].isNotBlank())
        assertEquals("持有这件遗物的人表示，即使在寒冷气候中它摸起来也温暖舒适。", split.joinToString(""))
    }
}
