package dev.vibetranslate.core.boundary

import dev.vibetranslate.core.cache.L1TranslationCache
import dev.vibetranslate.core.cache.L2BoundaryStore
import dev.vibetranslate.core.cache.TranslationCacheKey
import dev.vibetranslate.core.model.BoundaryArchetype
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.OutboundPolicy
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class BoundaryAndCacheTest {

    @Test
    fun `boundary keys normalize server addresses and modpack ordering deterministically`() {
        val srv1 = BoundaryKey.forServer("MC.Hypixel.NET.")
        val srv2 = BoundaryKey.forServer("mc.hypixel.net:25565")
        val srvOther = BoundaryKey.forServer("mc.hypixel.net:25566")
        assertEquals(srv1, srv2)
        assertNotEquals(srv1, srvOther)
        assertTrue(srv1.id.startsWith("server:"))

        val pack1 = BoundaryKey.forModpack(listOf("create@6.0.1", "jei@19.21.0", "mekanism@10.7"))
        val pack2 = BoundaryKey.forModpack(listOf("mekanism@10.7", "CREATE@6.0.1", "jei@19.21.0"))
        assertEquals(pack1, pack2)
        assertTrue(pack1.isStaticPack)
    }

    @Test
    fun `boundary transitions to DORMANT when at least 75 percent of samples match user language`() {
        val key = BoundaryKey.forServer("cn.example.org")
        val boundary = TranslationBoundary(key)
        assertEquals(BoundaryState.PROBING, boundary.state)

        // Ignored noise should not advance sample count
        boundary.observeSample("/login 123456", Languages.ZH_CN)
        boundary.observeSample("100, 64, -200", Languages.ZH_CN)
        assertEquals(0, boundary.sampleCount)

        // Feed 16 Chinese lines and 4 English lines (80% match >= 75%)
        repeat(16) { idx ->
            assertNull(boundary.observeSample("欢迎来到生存服务器第 $idx 区，请遵守规则", Languages.ZH_CN))
        }
        repeat(3) { idx ->
            assertNull(boundary.observeSample("Welcome to survival lobby area $idx", Languages.ZH_CN))
        }
        val transition = boundary.observeSample("Players online in hub arena", Languages.ZH_CN)
        assertEquals(BoundaryState.DORMANT, transition?.newState)
        assertTrue(boundary.isDormant)

        // Triple-space manual policy override wakes a DORMANT boundary
        boundary.updateOutboundPolicy(OutboundPolicy.CONTEXTUAL)
        assertEquals(BoundaryState.ACTIVE, boundary.state)
        assertFalse(boundary.isDormant)
    }

    @Test
    fun `boundary transitions to ACTIVE when foreign samples dominate`() {
        val key = BoundaryKey.forServer("us.example.org")
        val boundary = TranslationBoundary(key)

        repeat(19) { idx ->
            assertNull(boundary.observeSample("Anyone ready for dungeon floor $idx boss fight?", Languages.ZH_CN))
        }
        val transition = boundary.observeSample("Need healer and tank at entrance!", Languages.ZH_CN)
        assertEquals(BoundaryState.ACTIVE, transition?.newState)
        assertEquals(Languages.EN, boundary.dominantLanguage)
        assertFalse(boundary.isDormant)
    }

    @Test
    fun `dormant boundary automatically wakes to ACTIVE after distinct foreign server texts`() {
        val key = BoundaryKey.forServer("mineinabyss.com")
        val initialDormant = BoundaryProfile(
            boundaryId = key.id,
            state = BoundaryState.DORMANT,
            dominantLanguage = Languages.ZH_CN,
            outboundPolicy = OutboundPolicy.UNSET,
        )
        val boundary = TranslationBoundary(key, initialProfile = initialDormant)
        assertTrue(boundary.isDormant)

        // Native Chinese lines must NOT wake a DORMANT boundary
        repeat(6) { idx ->
            assertNull(boundary.observeForeignWakeUpWhileDormant("钻石剑 攻击伤害第 $idx 层", Languages.ZH_CN))
        }
        assertTrue(boundary.isDormant)

        // 5 distinct foreign server-authored lines wake DORMANT -> ACTIVE (dominant = en)
        val foreignSamples = listOf(
            "Welcome to Orth, Delver!",
            "Descend into the First Layer of the Abyss.",
            "Right-click the relic appraiser to identify artifacts.",
            "Warning: Ascent curse increases below Layer 2.",
            "Trade request received from DelverBob.",
        )
        for (i in 0 until 4) {
            assertNull(boundary.observeForeignWakeUpWhileDormant(foreignSamples[i], Languages.ZH_CN))
        }
        val woke = boundary.observeForeignWakeUpWhileDormant(foreignSamples[4], Languages.ZH_CN)
        assertEquals(BoundaryState.ACTIVE, woke?.newState)
        assertEquals(Languages.EN, boundary.dominantLanguage)
        assertFalse(boundary.isDormant)
    }

    @Test
    fun `L1 LRU evicts least recently used entry and L2 NIO store isolates boundaries and compacts WAL`(
        @TempDir tempDir: Path,
    ) {
        val keyA = BoundaryKey.forServer("alpha.server.net")
        val keyB = BoundaryKey.forServer("beta.server.net")

        // L1 LRU check
        val l1 = L1TranslationCache(maxEntries = 2)
        val k1 = TranslationCacheKey(keyA, "en", "zh-CN", "tpl_1")
        val k2 = TranslationCacheKey(keyA, "en", "zh-CN", "tpl_2")
        val k3 = TranslationCacheKey(keyB, "en", "zh-CN", "tpl_3")

        l1.put(k1, "译文1")
        l1.put(k2, "译文2")
        assertEquals("译文1", l1.get(k1)) // Refresh k1 recency so k2 becomes eldest
        l1.put(k3, "译文3")
        assertNull(l1.get(k2))
        assertEquals("译文1", l1.get(k1))
        assertEquals("译文3", l1.get(k3))

        l1.invalidateBoundary(keyA)
        assertNull(l1.get(k1))
        assertEquals("译文3", l1.get(k3))

        // L2 WAL append, isolation, reload, and automatic compaction
        val storeA = L2BoundaryStore(tempDir, keyA, compactThresholdWalLines = 4)
        val storeB = L2BoundaryStore(tempDir, keyB, compactThresholdWalLines = 4)

        storeA.put("en", "zh-CN", "⟦0⟧Iron Sword", "⟦0⟧铁剑")
        storeA.put("en", "zh-CN", "⟦0⟧Mana: {0}", "⟦0⟧法力: {0}")
        storeB.put("en", "zh-CN", "⟦0⟧Iron Sword", "⟦0⟧钢铁长剑（RPG服专有译名）")

        assertEquals("⟦0⟧铁剑", storeA.get("en", "zh-CN", "⟦0⟧Iron Sword"))
        assertEquals("⟦0⟧钢铁长剑（RPG服专有译名）", storeB.get("en", "zh-CN", "⟦0⟧Iron Sword"))

        // Trigger compaction on storeA (4 WAL writes)
        storeA.put("en", "zh-CN", "⟦0⟧Iron Sword", "⟦0⟧精炼铁剑") // overwrite earlier WAL entry
        storeA.put("en", "zh-CN", "⟦0⟧Gold Ingot", "⟦0⟧金锭")

        assertTrue(Files.exists(storeA.directory.resolve("snapshot.ndjson")))
        assertFalse(Files.exists(storeA.directory.resolve("wal.ndjson")))

        // Save profile & glossary and reload from fresh store instance
        val glossary = BoundaryGlossary().apply {
            lockTranslation("Aetherium", "以太晶")
            markKeepUntranslated("Wynncraft")
        }
        storeA.saveGlossary(glossary)
        storeA.saveProfile(
            BoundaryProfile(
                boundaryId = keyA.id,
                state = BoundaryState.ACTIVE,
                dominantLanguage = Languages.EN,
                archetype = BoundaryArchetype.MAGIC_RPG_LORE,
                outboundPolicy = OutboundPolicy.ALWAYS,
                necessityScore = 2.8,
            ),
        )

        val reloadedA = L2BoundaryStore(tempDir, keyA)
        assertEquals("⟦0⟧精炼铁剑", reloadedA.get("en", "zh-CN", "⟦0⟧Iron Sword"))
        assertEquals("⟦0⟧法力: {0}", reloadedA.get("en", "zh-CN", "⟦0⟧Mana: {0}"))
        assertEquals("⟦0⟧金锭", reloadedA.get("en", "zh-CN", "⟦0⟧Gold Ingot"))
        assertEquals(OutboundPolicy.ALWAYS, reloadedA.loadProfile()?.outboundPolicy)
        assertEquals("以太晶", reloadedA.loadGlossary().findLockedTranslation("Aetherium"))
        assertTrue(reloadedA.loadGlossary().shouldKeepOriginal("Wynncraft"))
    }
}
