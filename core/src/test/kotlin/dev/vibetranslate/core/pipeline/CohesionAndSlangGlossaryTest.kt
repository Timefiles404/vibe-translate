package dev.vibetranslate.core.pipeline

import dev.vibetranslate.core.model.Languages
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CohesionAndSlangGlossaryTest {

    @Test
    fun `two-layer hybrid slang engine expands unambiguous abbreviations and disambiguates uk and br safely`() {
        // Layer 1: unambiguous abbreviations expand cleanly while preserving AST / player / command placeholders
        val expanded = GamerSlangGlossary.expandUnambiguousAbbreviations(
            "⟦0⟧§P0§: ⟦1⟧yk tf happened rn? ty bro, brb! Use §C0§",
            Languages.EN,
        )
        assertEquals(
            "⟦0⟧§P0§: ⟦1⟧you know what the heck happened right now? thank you bro, be right back! Use §C0§",
            expanded,
        )

        // Short abbreviations must NEVER falsely expand inside regular words or ambiguous `uk`/`br`
        val safeText = GamerSlangGlossary.expandUnambiguousAbbreviations(
            "Bring fresh bread to the UK server city outfit near the zombie",
            Languages.EN,
        )
        assertEquals("Bring fresh bread to the UK server city outfit near the zombie", safeText)

        // Layer 2: ambiguous `uk` and `br` receive contextual LLM hints instead of blind replacement
        val hints = GamerSlangGlossary.matchHints(
            texts = listOf("uk what I mean bro? br checking UK ping in BedWars"),
            sourceLang = Languages.EN,
            targetLang = Languages.ZH_CN,
        )
        assertTrue(hints.containsKey("uk"))
        assertTrue(hints["uk"]!!.contains("you know") && hints["uk"]!!.contains("United Kingdom"))
        assertTrue(hints.containsKey("br"))
        assertTrue(hints.containsKey("bro"))
        assertEquals("起床战争", hints["bedwars"])

        // Custom per-boundary glossary overrides built-in defaults
        val overrideHints = GamerSlangGlossary.matchHints(
            texts = listOf("bro delver"),
            sourceLang = Languages.EN,
            targetLang = Languages.ZH_CN,
            boundaryHints = mapOf("bro" to "探窟搭档"),
        )
        assertEquals("探窟搭档", overrideHints["bro"])
        assertEquals("探窟家", overrideHints["delver"])
    }

    @Test
    fun `inline slash command shield preserves styled commands verbatim without touching urls or ratios`() {
        val guard = DoNotTranslateGuard()

        // 1. Styled AST inline command: "⟦0⟧Type ⟦1⟧/lobby⟦2⟧ to return!"
        val d1 = guard.inspect("⟦0⟧Type ⟦1⟧/lobby⟦2⟧ to return!")
        assertTrue(d1 is DoNotTranslateGuard.GuardDecision.Proceed)
        val p1 = d1 as DoNotTranslateGuard.GuardDecision.Proceed
        assertEquals("⟦0⟧Type ⟦1⟧§C0§⟦2⟧ to return!", p1.maskedText)
        assertEquals(listOf("/lobby"), p1.shieldedCommands)
        assertEquals(
            "⟦0⟧输入 ⟦1⟧/lobby⟦2⟧ 返回！",
            guard.restoreAll("⟦0⟧输入 ⟦1⟧§C0§⟦2⟧ 返回！", p1.shieldedPlayers, p1.shieldedCommands),
        )

        // 2. Legacy color formatted inline command: "Use §e/spawn§r or §a/hub§r now"
        val d2 = guard.inspect("Use §e/spawn§r or §a/hub§r now") as DoNotTranslateGuard.GuardDecision.Proceed
        assertEquals("Use §e§C0§§r or §a§C1§§r now", d2.maskedText)
        assertEquals(listOf("/spawn", "/hub"), d2.shieldedCommands)
        assertEquals(
            "立即使用 §e/spawn§r 或 §a/hub§r",
            guard.restoreAll("立即使用 §e§C0§§r 或 §a§C1§§r", d2.shieldedPlayers, d2.shieldedCommands),
        )

        // 3. Ratios and slash-words must NOT be shielded as commands
        val d3 = guard.inspect("Choose yes/no with 10/20 HP/MP") as DoNotTranslateGuard.GuardDecision.Proceed
        assertTrue(d3.shieldedCommands.isEmpty())
        assertEquals("Choose yes/no with 10/20 HP/MP", d3.maskedText)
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
