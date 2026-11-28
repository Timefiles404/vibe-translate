package dev.vibetranslate.common.hook

import dev.vibetranslate.common.VibeTranslateClient
import dev.vibetranslate.common.bridge.McComponentAstBridge
import dev.vibetranslate.common.bridge.McComponentLayoutGuard
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.common.ux.HudCompanionOverlay
import dev.vibetranslate.core.model.TextImportance
import dev.vibetranslate.core.pipeline.FancyFontNormalizer
import dev.vibetranslate.core.pipeline.MicroBatchScheduler
import dev.vibetranslate.core.pipeline.MultiLineCohesionPlanner
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.FormattedText
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style
import net.minecraft.world.entity.Entity
import net.minecraft.world.scores.PlayerTeam
//? if >=1.21.1 {
import net.minecraft.world.scores.DisplaySlot
//?}

interface SignCacheInvalidator {
    fun `vibetranslate$invalidateSignCache`()
}

interface TextDisplayCacheInvalidator {
    fun `vibetranslate$invalidateDisplayCache`()
    fun `vibetranslate$markDisplayPending`(pending: Boolean)
}

interface HudOverlayMutator {
    fun `vibetranslate$replaceOverlayIfMatches`(expectedOriginal: Component, translated: Component)
    fun `vibetranslate$replaceTitleIfMatches`(expectedOriginal: Component, translated: Component)
    fun `vibetranslate$replaceSubtitleIfMatches`(expectedOriginal: Component, translated: Component)
}

/**
 * Phase 4 unified semantic hook covering Signs, Books, Scoreboards, BossBars, ActionBars, Titles,
 * Entity CustomNames, and 3D `Display.TextDisplay` holograms.
 *
 * Every surface honors:
 * - Zero `Font.draw` tampering (100% AST `Component` projection + RGB gradient interpolation)
 * - Hold `Alt` instant 0ms original-text peek
 * - Zero render-thread blocking (`< 0.05ms` L1 lookup + dynamic `{0}` numeric slot reuse)
 */
object WorldAndHudTranslationHook {

    private val reentrancyGuard = ThreadLocal.withInitial { false }
    private val bookRefreshCounter = AtomicLong(0L)
    private val e2eVerboseLog: Boolean = java.lang.Boolean.getBoolean("vibetranslate.e2e.log")
    private val e2eLoggedSamples = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var lastSidebarPlanMs: Long = 0L

    @Volatile
    private var sidebarCohesiveLineMap: Map<String, String> = emptyMap()

    @Volatile
    private var activeSidebarRawKeys: Set<String> = emptySet()

    // Lightweight recent raw-text registry for Crosshair Alt-Freeze Inspect Mode (`HudAltInspectScreen`)
    private data class TimedComponent(val component: Component, val timestampMs: Long)

    @Volatile
    private var recentRawActionBar: TimedComponent? = null

    @Volatile
    private var recentRawTitle: TimedComponent? = null

    @Volatile
    private var recentRawSubtitle: TimedComponent? = null

    @Volatile
    private var recentRawHeldItem: TimedComponent? = null

    private val recentRawBossBars = ConcurrentHashMap<String, TimedComponent>()
    private val recentRawTextDisplays = ConcurrentHashMap<Int, TimedComponent>()

    // Main-thread zero-allocation frame translation cache (~200ns hit, eliminates per-frame AST/Regex rebuilds!)
    private class FrameCacheEntry(
        val translated: Component?, // null = Bypassed or MissPending (use original)
        val isMissPending: Boolean,
        val observedPutRev: Long,
        var observedPriority: Int = MicroBatchScheduler.PRIORITY_NORMAL,
    )

    private var frameCacheBoundaryId: String = ""
    private var frameCacheEpoch: Long = -1L
    private var frameCacheInvalidationRev: Long = -1L
    private var frameCacheCrowdVersion: Long = -1L
    private var frameCacheBoundaryState: dev.vibetranslate.core.boundary.BoundaryState? = null
    private val frameIdentityCache = java.util.IdentityHashMap<Component, FrameCacheEntry>(256)
    private val frameStructuralCache = object : LinkedHashMap<Component, FrameCacheEntry>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Component, FrameCacheEntry>?): Boolean {
            return size > 512
        }
    }

    private var lastHeldItemRef: Component? = null
    private var lastHeldItemRecordMs: Long = 0L
    private val lastBossBarRecordByRef = java.util.IdentityHashMap<Component, Long>(16)

    /**
     * Ring buffer of recent readable ephemeral HUD texts (Title, Subtitle, BossBar, ActionBar,
     * Scoreboard, Held-Item) that cannot easily be clicked directly in-world. Strictly filters
     * out pure PUA resource-pack HUD textures (e.g. steampunk health/stamina bars).
     */
    data class RecentEphemeralHudEntry(
        val tag: String,
        val rawComponent: Component,
        val plainKey: String,
        val timestampMs: Long,
    )

    private val ephemeralLock = Any()
    private val recentEphemeralRing = ArrayDeque<RecentEphemeralHudEntry>(16)

    data class LiveHudRawSnapshot(
        val actionBar: Component?,
        val title: Component?,
        val subtitle: Component?,
        val heldItem: Component?,
        val bossBars: List<Component>,
        val textDisplaysByEntityId: Map<Int, Component>,
    )

    fun recordRecentEphemeral(tag: String, original: Component?) {
        if (original == null) return
        val plain = original.string.trim()
        if (plain.length < 2) return
        // Strictly ignore pure PUA resource-pack HUD textures (e.g. Mine In Abyss steampunk bars)
        if (!FancyFontNormalizer.containsTranslatableLetter(plain)) return
        val key = "$tag|${plain.lowercase()}"
        val now = System.currentTimeMillis()
        synchronized(ephemeralLock) {
            recentEphemeralRing.removeIf { it.plainKey == key }
            recentEphemeralRing.addFirst(RecentEphemeralHudEntry(tag, original, key, now))
            while (recentEphemeralRing.size > 14) {
                recentEphemeralRing.removeLast()
            }
        }
    }

    fun snapshotRecentEphemeralEntries(maxItems: Int = 10): List<RecentEphemeralHudEntry> {
        // Also capture live sidebar scoreboard lines if any exist right now
        val liveSidebar = captureReadableSidebarLines()
        synchronized(ephemeralLock) {
            val out = ArrayList<RecentEphemeralHudEntry>(maxItems)
            val seen = HashSet<String>()
            for (entry in recentEphemeralRing) {
                if (seen.add(entry.rawComponent.string.trim().lowercase())) {
                    out.add(entry)
                    if (out.size >= maxItems) return out
                }
            }
            val now = System.currentTimeMillis()
            for (sb in liveSidebar) {
                val k = sb.string.trim().lowercase()
                if (seen.add(k)) {
                    out.add(RecentEphemeralHudEntry("记分板", sb, "记分板|$k", now))
                    if (out.size >= maxItems) break
                }
            }
            return out
        }
    }

    private fun captureReadableSidebarLines(): List<Component> {
        val mc = Minecraft.getInstance() ?: return emptyList()
        val level = mc.level ?: return emptyList()
        val scoreboard = level.scoreboard
        return runCatching {
            //? if >=1.21.1 {
            val objective = scoreboard.getDisplayObjective(DisplaySlot.SIDEBAR) ?: return emptyList()
            val list = ArrayList<Component>()
            if (FancyFontNormalizer.containsTranslatableLetter(objective.displayName.string)) {
                list.add(objective.displayName)
            }
            scoreboard.listPlayerScores(objective)
                .filter { !it.isHidden }
                .sortedWith(compareByDescending<net.minecraft.world.scores.PlayerScoreEntry> { it.value }.thenBy { it.owner.lowercase() })
                .take(10)
                .forEach { entry ->
                    val comp = PlayerTeam.formatNameForTeam(scoreboard.getPlayersTeam(entry.owner), entry.ownerName())
                    if (FancyFontNormalizer.containsTranslatableLetter(comp.string)) list.add(comp)
                }
            list
            //?}
            //? if <=1.20.1 {
            /*val objective = scoreboard.getDisplayObjective(1) ?: return emptyList()
            val list = ArrayList<Component>()
            if (FancyFontNormalizer.containsTranslatableLetter(objective.displayName.string)) {
                list.add(objective.displayName)
            }
            scoreboard.getPlayerScores(objective)
                .filter { it.owner != null && !it.owner.startsWith("#") }
                .sortedWith(compareByDescending<net.minecraft.world.scores.Score> { it.score }.thenBy { it.owner.lowercase() })
                .take(10)
                .forEach { score ->
                    val comp = PlayerTeam.formatNameForTeam(scoreboard.getPlayersTeam(score.owner), Component.literal(score.owner))
                    if (FancyFontNormalizer.containsTranslatableLetter(comp.string)) list.add(comp)
                }
            list
            *///?}
        }.getOrDefault(emptyList())
    }

    fun recordRawBossBar(original: Component?) {
        if (original == null) return
        val now = System.currentTimeMillis()
        val prevMs = lastBossBarRecordByRef[original]
        if (prevMs != null && now - prevMs < 400L) return
        if (lastBossBarRecordByRef.size > 64) lastBossBarRecordByRef.clear()
        lastBossBarRecordByRef[original] = now

        val key = original.string.trim()
        if (key.isNotEmpty()) {
            recentRawBossBars[key] = TimedComponent(original, now)
            recordRecentEphemeral("Boss", original)
        }
    }

    fun recordRawHeldItem(original: Component?) {
        if (original == null) return
        val now = System.currentTimeMillis()
        if (original === lastHeldItemRef && now - lastHeldItemRecordMs < 400L) return
        lastHeldItemRef = original
        lastHeldItemRecordMs = now

        if (original.string.isNotBlank()) {
            recentRawHeldItem = TimedComponent(original, now)
            recordRecentEphemeral("手持", original)
        }
    }

    fun snapshotRecentRawHud(): LiveHudRawSnapshot {
        val now = System.currentTimeMillis()
        recentRawBossBars.entries.removeIf { now - it.value.timestampMs > 1_800L }
        recentRawTextDisplays.entries.removeIf { now - it.value.timestampMs > 2_500L }
        return LiveHudRawSnapshot(
            actionBar = recentRawActionBar?.takeIf { now - it.timestampMs <= 4_500L }?.component,
            title = recentRawTitle?.takeIf { now - it.timestampMs <= 5_500L }?.component,
            subtitle = recentRawSubtitle?.takeIf { now - it.timestampMs <= 5_500L }?.component,
            heldItem = recentRawHeldItem?.takeIf { now - it.timestampMs <= 3_500L }?.component,
            bossBars = recentRawBossBars.values.sortedBy { it.timestampMs }.map { it.component },
            textDisplaysByEntityId = recentRawTextDisplays.mapValues { it.value.component },
        )
    }

    private fun logE2eOnce(surface: String, translated: Component) {
        if (!e2eVerboseLog) return
        val s = translated.string
        if (e2eLoggedSamples.add("$surface:$s")) {
            VibeTranslateClient.logger.info("[Vibe Translate E2E] {} translated -> {}", surface, s)
        }
    }

    fun currentBookRefreshRevision(): Long = bookRefreshCounter.get()

    /**
     * Computes gaze/crosshair priority for a 3D world entity (`ArmorStand` hologram, NPC nametag,
     * `Display.TextDisplay`) using `player.eyePosition`, `player.lookAngle`, and `crosshairPickEntity`.
     * Entities right under the player's gaze jump to [MicroBatchScheduler.PRIORITY_URGENT] ahead of
     * dozens of peripheral/background holograms!
     */
    fun computeEntityGazePriority(entity: Entity?): Int {
        if (entity == null) return MicroBatchScheduler.PRIORITY_NORMAL
        val mc = Minecraft.getInstance() ?: return MicroBatchScheduler.PRIORITY_NORMAL
        if (mc.crosshairPickEntity === entity) return MicroBatchScheduler.PRIORITY_URGENT
        val player = mc.player ?: return MicroBatchScheduler.PRIORITY_NORMAL
        val eye = player.eyePosition
        val look = player.lookAngle
        val dx = entity.x - eye.x
        val dy = (entity.y + entity.bbHeight * 0.85) - eye.y
        val dz = entity.z - eye.z
        val distSq = dx * dx + dy * dy + dz * dz
        if (distSq < 1e-4) return MicroBatchScheduler.PRIORITY_URGENT
        val invDist = 1.0 / sqrt(distSq)
        val dot = (dx * look.x + dy * look.y + dz * look.z) * invDist
        return when {
            distSq <= 10.0 * 10.0 && dot >= 0.80 -> MicroBatchScheduler.PRIORITY_URGENT
            distSq <= 20.0 * 20.0 && dot >= 0.90 -> MicroBatchScheduler.PRIORITY_URGENT
            distSq <= 28.0 * 28.0 && dot >= 0.65 -> MicroBatchScheduler.PRIORITY_HIGH
            else -> MicroBatchScheduler.PRIORITY_LOW
        }
    }

    /**
     * Gaze-prioritized 3D entity overhead nametag translator (called by `EntityCustomNameMixin`).
     */
    fun translateEntityNameTag(entity: Entity?, original: Component?): Component? {
        if (original == null) return null
        val gazePriority = computeEntityGazePriority(entity)
        return translateFrameComponent(
            original = original,
            importance = TextImportance.STANDARD_UI,
            surface = McComponentLayoutGuard.Surface.WORLD_TEXT,
            priority = gazePriority,
        )
    }

    /**
     * Generic per-frame semantic Component translator (used by BossBar, Scoreboard, Entity CustomName).
     * Backed by a main-thread identity + bounded structural frame cache (<0.0005ms on repeat frames).
     */
    @JvmOverloads
    fun translateFrameComponent(
        original: Component?,
        importance: TextImportance = TextImportance.EPHEMERAL_HUD,
        surface: McComponentLayoutGuard.Surface = McComponentLayoutGuard.Surface.BOSS_BAR,
        priority: Int = MicroBatchScheduler.PRIORITY_NORMAL,
    ): Component? {
        InboundChatHook.syncChatAltPeek()
        if (original == null) return null
        if (reentrancyGuard.get()) return original
        val showTranslated = ClientSessionRuntime.shouldDisplayTranslation()

        reentrancyGuard.set(true)
        try {
            val boundary = ClientSessionRuntime.activeDynamicBoundary()
            val epoch = ClientSessionRuntime.epochManager.currentEpoch()
            val l1InvRev = ClientSessionRuntime.l1Cache.invalidationRevision()
            val crowdVer = boundary.crowdsourced.version()
            val bState = boundary.state

            if (boundary.key.id != frameCacheBoundaryId ||
                epoch != frameCacheEpoch ||
                l1InvRev != frameCacheInvalidationRev ||
                crowdVer != frameCacheCrowdVersion ||
                bState != frameCacheBoundaryState
            ) {
                frameIdentityCache.clear()
                frameStructuralCache.clear()
                frameCacheBoundaryId = boundary.key.id
                frameCacheEpoch = epoch
                frameCacheInvalidationRev = l1InvRev
                frameCacheCrowdVersion = crowdVer
                frameCacheBoundaryState = bState
            }

            val l1PutRev = ClientSessionRuntime.l1Cache.putRevision()
            val cached = frameIdentityCache[original] ?: frameStructuralCache[original]
            val needsPriorityBoost = cached != null &&
                cached.isMissPending &&
                priority >= MicroBatchScheduler.PRIORITY_HIGH &&
                priority > cached.observedPriority
            if (cached != null && !needsPriorityBoost && (!cached.isMissPending || cached.observedPutRev == l1PutRev)) {
                return if (showTranslated) (cached.translated ?: original) else original
            }

            if (McComponentLayoutGuard.inspect(original, surface) != McComponentLayoutGuard.LayoutVerdict.SAFE) {
                if (surface.isHudOverlay) {
                    HudCompanionOverlay.onLayoutGuardedHud(surface, original)
                }
                cacheFrameEntry(original, FrameCacheEntry(null, isMissPending = false, observedPutRev = l1PutRev, observedPriority = priority))
                return original
            }

            val isServerAuthored = McComponentAstBridge.containsServerAuthoredText(original)
            if (boundary.isDormant && !isServerAuthored) {
                cacheFrameEntry(original, FrameCacheEntry(null, isMissPending = false, observedPutRev = l1PutRev, observedPriority = priority))
                return original
            }

            val astRoot = McComponentAstBridge.toAstNode(original)
            val res = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = astRoot,
                emptyStyle = Style.EMPTY,
                mergeStyle = McComponentAstBridge::mergeStyles,
                gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                importance = importance,
                allowBoundaryProbing = isServerAuthored,
                priority = priority,
                onAstReady = null,
            )
            return when (res) {
                is TranslationCoordinator.SyncResolution.Hit -> {
                    val built = McComponentAstBridge.fromAstNode(res.translated).also { logE2eOnce("FrameHUD", it) }
                    cacheFrameEntry(original, FrameCacheEntry(built, isMissPending = false, observedPutRev = l1PutRev, observedPriority = priority))
                    if (showTranslated) built else original
                }
                is TranslationCoordinator.SyncResolution.Bypassed -> {
                    if (boundary.state != dev.vibetranslate.core.boundary.BoundaryState.PROBING) {
                        cacheFrameEntry(original, FrameCacheEntry(null, isMissPending = false, observedPutRev = l1PutRev, observedPriority = priority))
                    }
                    original
                }
                is TranslationCoordinator.SyncResolution.MissPending -> {
                    cacheFrameEntry(original, FrameCacheEntry(null, isMissPending = true, observedPutRev = l1PutRev, observedPriority = priority))
                    original
                }
            }
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("WorldAndHud.Frame", t)
            return original
        } finally {
            reentrancyGuard.set(false)
        }
    }

    private fun cacheFrameEntry(original: Component, entry: FrameCacheEntry) {
        if (frameIdentityCache.size >= 512) {
            frameIdentityCache.clear()
        }
        frameIdentityCache[original] = entry
        frameStructuralCache[original] = entry
    }

    @JvmOverloads
    fun translateMutableFrameComponent(
        original: MutableComponent?,
        importance: TextImportance = TextImportance.EPHEMERAL_HUD,
        surface: McComponentLayoutGuard.Surface = McComponentLayoutGuard.Surface.SCOREBOARD,
    ): MutableComponent? {
        if (original == null) return null
        val out = translateFrameComponent(original, importance, surface) ?: return null
        return out as? MutableComponent ?: out.copy()
    }

    /**
     * Scoreboard & PlayerTeam translator with **Cohesive Multi-Line Sidebar Merging**.
     *
     * Periodically snapshots the active sidebar's ordered rows (<= once per 120ms, zero blocking),
     * groups wrapped multi-line prose sentences via [MultiLineCohesionPlanner], translates each
     * sentence as a whole, and maps each sidebar line back to its smoothly re-split Chinese slice.
     */
    @JvmOverloads
    fun translateScoreboardTeamComponent(
        original: MutableComponent?,
        hasTeam: Boolean = true,
    ): MutableComponent? {
        InboundChatHook.syncChatAltPeek()
        if (original == null) return null
        if (reentrancyGuard.get()) return original
        val showTranslated = ClientSessionRuntime.shouldDisplayTranslation()

        reentrancyGuard.set(true)
        var allowedToTranslate = hasTeam
        try {
            val boundary = ClientSessionRuntime.activeDynamicBoundary()
            val now = System.currentTimeMillis()
            if (now - lastSidebarPlanMs >= 120L || (!hasTeam && activeSidebarRawKeys.isEmpty())) {
                lastSidebarPlanMs = now
                refreshSidebarCohesionMap(boundary)
            }

            val rawKey = original.string.trim()
            if (!hasTeam) {
                // Only translate teamless `formatNameForTeam(null, ...)` entries that belong to the active sidebar
                // (e.g. Minecraft 1.20.3+ `PlayerScoreEntry.display` lines on Wynncraft), never real player nametags!
                if (rawKey.isEmpty() || rawKey !in activeSidebarRawKeys) {
                    return original
                }
                allowedToTranslate = true
            }

            val cohesiveMap = sidebarCohesiveLineMap
            if (showTranslated && cohesiveMap.isNotEmpty()) {
                val cohesiveSlice = cohesiveMap[rawKey]
                if (cohesiveSlice != null) {
                    val baseStyle = extractPrimaryStyle(original)
                    val safeStyle = McComponentAstBridge.sanitizeFontForTranslatedText(baseStyle, cohesiveSlice)
                    return Component.literal(cohesiveSlice).withStyle(safeStyle)
                }
            }
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("WorldAndHud.ScoreboardCohesion", t)
        } finally {
            reentrancyGuard.set(false)
        }

        if (!allowedToTranslate) return original
        return translateMutableFrameComponent(
            original,
            TextImportance.EPHEMERAL_HUD,
            McComponentLayoutGuard.Surface.SCOREBOARD,
        )
    }

    private fun refreshSidebarCohesionMap(boundary: dev.vibetranslate.core.boundary.TranslationBoundary) {
        val mc = Minecraft.getInstance() ?: return
        val level = mc.level ?: return
        val scoreboard = level.scoreboard

        //? if >=1.21.1 {
        val objective = scoreboard.getDisplayObjective(DisplaySlot.SIDEBAR) ?: run {
            sidebarCohesiveLineMap = emptyMap()
            activeSidebarRawKeys = emptySet()
            return
        }
        val orderedEntries = scoreboard.listPlayerScores(objective)
            .filter { !it.isHidden }
            .sortedWith(compareByDescending<net.minecraft.world.scores.PlayerScoreEntry> { it.value }.thenBy { it.owner.lowercase() })
            .take(15)
        val rawComponents = orderedEntries.map { entry ->
            val team = scoreboard.getPlayersTeam(entry.owner)
            PlayerTeam.formatNameForTeam(team, entry.ownerName())
        }
        //?}
        //? if <=1.20.1 {
        /*val objective = scoreboard.getDisplayObjective(1) ?: run {
            sidebarCohesiveLineMap = emptyMap()
            activeSidebarRawKeys = emptySet()
            return
        }
        val orderedEntries = scoreboard.getPlayerScores(objective)
            .filter { it.owner != null && !it.owner.startsWith("#") }
            .sortedWith(compareByDescending<net.minecraft.world.scores.Score> { it.score }.thenBy { it.owner.lowercase() })
            .take(15)
        val rawComponents = orderedEntries.map { score ->
            val team = scoreboard.getPlayersTeam(score.owner)
            PlayerTeam.formatNameForTeam(team, Component.literal(score.owner))
        }
        *///?}

        val plainLines = rawComponents.map { it.string }
        activeSidebarRawKeys = plainLines.mapNotNull { line -> line.trim().takeIf { it.isNotEmpty() } }.toSet()

        if (rawComponents.size < 2 || boundary.isDormant) {
            sidebarCohesiveLineMap = emptyMap()
            return
        }

        val groups = MultiLineCohesionPlanner.planGroups(plainLines)
        val newMap = HashMap<String, String>()

        for (group in groups) {
            if (!group.isMultiLine) continue
            val res = ClientSessionRuntime.coordinator.resolveSyncOrEnqueue(
                boundary = boundary,
                rawText = group.mergedText,
                importance = TextImportance.EPHEMERAL_HUD,
                allowBoundaryProbing = true,
                onTranslatedReady = null,
            )
            if (res is TranslationCoordinator.SyncResolution.Hit) {
                val slices = MultiLineCohesionPlanner.splitTranslatedAcrossLines(res.translated, group.lineWeights)
                for (offset in 0 until group.lineCount) {
                    val key = plainLines[group.startIndex + offset].trim()
                    if (key.isNotEmpty()) {
                        newMap[key] = slices[offset]
                    }
                }
            }
        }
        sidebarCohesiveLineMap = newMap
    }

    private fun extractPrimaryStyle(comp: Component): Style {
        val ast = McComponentAstBridge.toAstNode(comp)
        val first = ast.children.firstOrNull {
            val c = it.content
            c is dev.vibetranslate.core.pipeline.ComponentAstProjector.NodeContent.Text && c.value.isNotBlank()
        }
        return first?.style ?: comp.style
    }

    /**
     * Cohesive 4-line Sign / HangingSign block translator:
     * Merges consecutive wrapped English prose lines across a sign into a single natural sentence
     * via [MultiLineCohesionPlanner] (skipping custom PUA texture-font icon lines and multi-styled rows),
     * re-splits smoothly back across the original lines, and guarantees custom-font CJK fallback!
     */
    fun translateSignBlock(signInvalidator: SignCacheInvalidator, rawLines: Array<Component>?): Array<Component>? {
        if (rawLines.isNullOrEmpty()) return rawLines
        if (reentrancyGuard.get()) return rawLines
        val showTranslated = ClientSessionRuntime.shouldDisplayTranslation()

        reentrancyGuard.set(true)
        try {
            val boundary = ClientSessionRuntime.activeDynamicBoundary()
            val plainLines = rawLines.map { it.string }
            val groups = MultiLineCohesionPlanner.planGroups(plainLines, maxGroupLines = 4)
            var modified: Array<Component>? = null

            for (group in groups) {
                if (group.isMultiLine) {
                    val anyServerAuthored = (group.startIndex..group.endIndexInclusive)
                        .any { idx -> McComponentAstBridge.containsServerAuthoredText(rawLines[idx]) }
                    val allSimpleUniform = (group.startIndex..group.endIndexInclusive)
                        .all { idx -> hasUniformSingleStyle(rawLines[idx]) }

                    if (allSimpleUniform && (!boundary.isDormant || anyServerAuthored)) {
                        val res = ClientSessionRuntime.coordinator.resolveSyncOrEnqueue(
                            boundary = boundary,
                            rawText = group.mergedText,
                            importance = TextImportance.STANDARD_UI,
                            allowBoundaryProbing = anyServerAuthored,
                            onTranslatedReady = {
                                Minecraft.getInstance().execute {
                                    signInvalidator.`vibetranslate$invalidateSignCache`()
                                }
                            },
                        )
                        if (showTranslated && res is TranslationCoordinator.SyncResolution.Hit) {
                            val slices = MultiLineCohesionPlanner.splitTranslatedAcrossLines(
                                translated = res.translated,
                                lineWeights = group.lineWeights,
                            )
                            if (modified == null) modified = rawLines.copyOf()
                            for (offset in 0 until group.lineCount) {
                                val idx = group.startIndex + offset
                                val baseStyle = extractPrimaryStyle(rawLines[idx])
                                val safeStyle = McComponentAstBridge.sanitizeFontForTranslatedText(baseStyle, slices[offset])
                                modified[idx] = Component.literal(slices[offset]).withStyle(safeStyle)
                            }
                        }
                        continue
                    }
                }

                // Single-line or custom-PUA-icon / multi-colored lossless AST fallback
                for (offset in 0 until group.lineCount) {
                    val idx = group.startIndex + offset
                    val line = rawLines[idx]
                    val isServerAuthored = McComponentAstBridge.containsServerAuthoredText(line)
                    if (boundary.isDormant && !isServerAuthored) continue

                    val astRoot = McComponentAstBridge.toAstNode(line)
                    val res = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                        boundary = boundary,
                        rootNode = astRoot,
                        emptyStyle = Style.EMPTY,
                        mergeStyle = McComponentAstBridge::mergeStyles,
                        gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                        importance = TextImportance.STANDARD_UI,
                        allowBoundaryProbing = isServerAuthored,
                        onAstReady = {
                            Minecraft.getInstance().execute {
                                signInvalidator.`vibetranslate$invalidateSignCache`()
                            }
                        },
                    )
                    if (showTranslated && res is TranslationCoordinator.SyncResolution.Hit) {
                        if (modified == null) modified = rawLines.copyOf()
                        modified[idx] = McComponentAstBridge.fromAstNode(res.translated).also { logE2eOnce("Sign", it) }
                    }
                }
            }
            return if (showTranslated) (modified ?: rawLines) else rawLines
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("WorldAndHud.SignBlock", t)
            return rawLines
        } finally {
            reentrancyGuard.set(false)
        }
    }

    private fun hasUniformSingleStyle(comp: Component): Boolean {
        val ast = McComponentAstBridge.toAstNode(comp)
        val nonBlankChildren = ast.children.filter {
            val c = it.content
            c is dev.vibetranslate.core.pipeline.ComponentAstProjector.NodeContent.Text && c.value.isNotBlank()
        }
        val hasImmutable = ast.children.any { it.content is dev.vibetranslate.core.pipeline.ComponentAstProjector.NodeContent.ImmutableAtom }
        if (hasImmutable) return false
        if (nonBlankChildren.size <= 1) return true
        val firstStyle = nonBlankChildren.first().style
        return nonBlankChildren.all { it.style == firstStyle }
    }

    /**
     * Sign & HangingSign line translator with automatic `SignText.renderMessages` cache invalidation.
     */
    fun translateSignLine(signInvalidator: SignCacheInvalidator, line: Component?): Component? {
        if (line == null) return null
        if (reentrancyGuard.get()) return line
        val showTranslated = ClientSessionRuntime.shouldDisplayTranslation()

        reentrancyGuard.set(true)
        try {
            val boundary = ClientSessionRuntime.activeDynamicBoundary()
            val isServerAuthored = McComponentAstBridge.containsServerAuthoredText(line)
            if (boundary.isDormant && !isServerAuthored) return line

            val astRoot = McComponentAstBridge.toAstNode(line)
            val res = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = astRoot,
                emptyStyle = Style.EMPTY,
                mergeStyle = McComponentAstBridge::mergeStyles,
                gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                importance = TextImportance.STANDARD_UI,
                allowBoundaryProbing = isServerAuthored,
                onAstReady = {
                    Minecraft.getInstance().execute {
                        signInvalidator.`vibetranslate$invalidateSignCache`()
                    }
                },
            )
            return if (showTranslated && res is TranslationCoordinator.SyncResolution.Hit) {
                McComponentAstBridge.fromAstNode(res.translated).also { logE2eOnce("Sign", it) }
            } else {
                line
            }
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("WorldAndHud.Sign", t)
            return line
        } finally {
            reentrancyGuard.set(false)
        }
    }

    fun maybeBoostPendingTextDisplay(invalidator: TextDisplayCacheInvalidator): Boolean {
        val displayEntity = invalidator as? Entity ?: return false
        return computeEntityGazePriority(displayEntity) >= MicroBatchScheduler.PRIORITY_URGENT
    }

    /**
     * 3D `Display.TextDisplay` hologram translator with `clientDisplayCache` invalidation.
     */
    fun translateTextDisplay(invalidator: TextDisplayCacheInvalidator, text: Component?): Component? {
        if (text == null) return null
        val displayEntity = invalidator as? Entity
        displayEntity?.let { ent ->
            if (text.string.isNotBlank()) {
                recentRawTextDisplays[ent.id] = TimedComponent(text, System.currentTimeMillis())
            }
        }
        if (reentrancyGuard.get()) return text
        val showTranslated = ClientSessionRuntime.shouldDisplayTranslation()
        val gazePriority = computeEntityGazePriority(displayEntity)

        reentrancyGuard.set(true)
        try {
            if (McComponentLayoutGuard.inspect(text, McComponentLayoutGuard.Surface.WORLD_TEXT) != McComponentLayoutGuard.LayoutVerdict.SAFE) {
                return text
            }
            val boundary = ClientSessionRuntime.activeDynamicBoundary()
            val isServerAuthored = McComponentAstBridge.containsServerAuthoredText(text)
            if (boundary.isDormant && !isServerAuthored) return text

            val astRoot = McComponentAstBridge.toAstNode(text)
            val res = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = astRoot,
                emptyStyle = Style.EMPTY,
                mergeStyle = McComponentAstBridge::mergeStyles,
                gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                importance = TextImportance.STANDARD_UI,
                allowBoundaryProbing = isServerAuthored,
                priority = gazePriority,
                onAstReady = {
                    Minecraft.getInstance().execute {
                        invalidator.`vibetranslate$invalidateDisplayCache`()
                    }
                },
            )
            invalidator.`vibetranslate$markDisplayPending`(res is TranslationCoordinator.SyncResolution.MissPending)
            return if (showTranslated && res is TranslationCoordinator.SyncResolution.Hit) {
                McComponentAstBridge.fromAstNode(res.translated).also { logE2eOnce("TextDisplay", it) }
            } else {
                text
            }
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("WorldAndHud.TextDisplay", t)
            return text
        } finally {
            reentrancyGuard.set(false)
        }
    }

    /**
     * Book page translator (`BookViewScreen` on 1.21.11+ / 26.x returning `Component`).
     * Tagged with [TextImportance.HIGH_VALUE_LORE] so System 1 inspects translation quality before L2 persistence.
     */
    fun translateBookPageComponent(page: Component?): Component? {
        if (page == null) return null
        if (reentrancyGuard.get()) return page
        val showTranslated = ClientSessionRuntime.shouldDisplayTranslation()

        reentrancyGuard.set(true)
        try {
            val boundary = ClientSessionRuntime.activeDynamicBoundary()
            val isServerAuthored = McComponentAstBridge.containsServerAuthoredText(page)
            if (boundary.isDormant && !isServerAuthored) return page

            val astRoot = McComponentAstBridge.toAstNode(page)
            val res = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = astRoot,
                emptyStyle = Style.EMPTY,
                mergeStyle = McComponentAstBridge::mergeStyles,
                gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                importance = TextImportance.HIGH_VALUE_LORE,
                allowBoundaryProbing = isServerAuthored,
                onAstReady = {
                    Minecraft.getInstance().execute {
                        bookRefreshCounter.incrementAndGet()
                    }
                },
            )
            return if (showTranslated && res is TranslationCoordinator.SyncResolution.Hit) {
                McComponentAstBridge.fromAstNode(res.translated)
            } else {
                page
            }
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("WorldAndHud.BookComponent", t)
            return page
        } finally {
            reentrancyGuard.set(false)
        }
    }

    /**
     * Book page translator (`BookViewScreen` on <= 1.21.4 returning `FormattedText`).
     */
    fun translateBookPageFormatted(page: FormattedText?): FormattedText? {
        if (page == null) return null
        if (reentrancyGuard.get()) return page
        val showTranslated = ClientSessionRuntime.shouldDisplayTranslation()

        reentrancyGuard.set(true)
        try {
            val boundary = ClientSessionRuntime.activeDynamicBoundary()
            val isServerAuthored = McComponentAstBridge.containsServerAuthoredTextFromFormatted(page)
            if (boundary.isDormant && !isServerAuthored) return page

            val astRoot = McComponentAstBridge.toAstNodeFromFormattedText(page)
            val res = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = astRoot,
                emptyStyle = Style.EMPTY,
                mergeStyle = McComponentAstBridge::mergeStyles,
                gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                importance = TextImportance.HIGH_VALUE_LORE,
                allowBoundaryProbing = isServerAuthored,
                onAstReady = {
                    Minecraft.getInstance().execute {
                        bookRefreshCounter.incrementAndGet()
                    }
                },
            )
            return if (showTranslated && res is TranslationCoordinator.SyncResolution.Hit) {
                McComponentAstBridge.fromAstNode(res.translated)
            } else {
                page
            }
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("WorldAndHud.BookFormatted", t)
            return page
        } finally {
            reentrancyGuard.set(false)
        }
    }

    /**
     * Event-driven HUD setter hook for ActionBar (`setOverlayMessage`), `setTitle`, and `setSubtitle`.
     */
    fun onHudSetOverlayMessage(hudMutator: HudOverlayMutator, message: Component?): Component? {
        val layoutSafe = message == null ||
            McComponentLayoutGuard.inspect(message, McComponentLayoutGuard.Surface.ACTION_BAR) == McComponentLayoutGuard.LayoutVerdict.SAFE
        if (!layoutSafe) {
            HudCompanionOverlay.onLayoutGuardedHud(McComponentLayoutGuard.Surface.ACTION_BAR, message)
            return message
        }
        HudCompanionOverlay.clearIfActive(McComponentLayoutGuard.Surface.ACTION_BAR)
        if (message != null && message.string.isNotBlank()) {
            recentRawActionBar = TimedComponent(message, System.currentTimeMillis())
            recordRecentEphemeral("动作栏", message)
        }
        return resolveHudEventComponent(
            original = message,
            importance = TextImportance.EPHEMERAL_HUD,
            applyAsync = { orig, trans -> hudMutator.`vibetranslate$replaceOverlayIfMatches`(orig, trans) },
        )
    }

    fun onHudSetTitle(hudMutator: HudOverlayMutator, title: Component?): Component? {
        val layoutSafe = title == null ||
            McComponentLayoutGuard.inspect(title, McComponentLayoutGuard.Surface.TITLE) == McComponentLayoutGuard.LayoutVerdict.SAFE
        if (!layoutSafe) {
            HudCompanionOverlay.onLayoutGuardedHud(McComponentLayoutGuard.Surface.TITLE, title)
            return title
        }
        HudCompanionOverlay.clearIfActive(McComponentLayoutGuard.Surface.TITLE)
        if (title != null && title.string.isNotBlank()) {
            recentRawTitle = TimedComponent(title, System.currentTimeMillis())
            recordRecentEphemeral("标题", title)
        }
        return resolveHudEventComponent(
            original = title,
            importance = TextImportance.STANDARD_UI,
            applyAsync = { orig, trans -> hudMutator.`vibetranslate$replaceTitleIfMatches`(orig, trans) },
        )
    }

    fun onHudSetSubtitle(hudMutator: HudOverlayMutator, subtitle: Component?): Component? {
        val layoutSafe = subtitle == null ||
            McComponentLayoutGuard.inspect(subtitle, McComponentLayoutGuard.Surface.SUBTITLE) == McComponentLayoutGuard.LayoutVerdict.SAFE
        if (!layoutSafe) {
            HudCompanionOverlay.onLayoutGuardedHud(McComponentLayoutGuard.Surface.SUBTITLE, subtitle)
            return subtitle
        }
        HudCompanionOverlay.clearIfActive(McComponentLayoutGuard.Surface.SUBTITLE)
        if (subtitle != null && subtitle.string.isNotBlank()) {
            recentRawSubtitle = TimedComponent(subtitle, System.currentTimeMillis())
            recordRecentEphemeral("副标题", subtitle)
        }
        return resolveHudEventComponent(
            original = subtitle,
            importance = TextImportance.STANDARD_UI,
            applyAsync = { orig, trans -> hudMutator.`vibetranslate$replaceSubtitleIfMatches`(orig, trans) },
        )
    }

    private fun resolveHudEventComponent(
        original: Component?,
        importance: TextImportance,
        applyAsync: (Component, Component) -> Unit,
    ): Component? {
        if (original == null) return null
        if (reentrancyGuard.get()) return original
        val showTranslated = ClientSessionRuntime.shouldDisplayTranslation()

        reentrancyGuard.set(true)
        try {
            val boundary = ClientSessionRuntime.activeDynamicBoundary()
            val isServerAuthored = McComponentAstBridge.containsServerAuthoredText(original)
            if (boundary.isDormant && !isServerAuthored) return original

            val astRoot = McComponentAstBridge.toAstNode(original)
            val res = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = astRoot,
                emptyStyle = Style.EMPTY,
                mergeStyle = McComponentAstBridge::mergeStyles,
                gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                importance = importance,
                allowBoundaryProbing = isServerAuthored,
                onAstReady = { translatedAst ->
                    Minecraft.getInstance().execute {
                        val built = McComponentAstBridge.fromAstNode(translatedAst)
                        logE2eOnce("TitleOrActionBar", built)
                        applyAsync(original, built)
                    }
                },
            )
            if (res is TranslationCoordinator.SyncResolution.Hit) {
                val built = McComponentAstBridge.fromAstNode(res.translated).also { logE2eOnce("FrameHUD", it) }
                applyAsync(original, built)
                return if (showTranslated) built else original
            }
            return original
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("WorldAndHud.HudOverlay", t)
            return original
        } finally {
            reentrancyGuard.set(false)
        }
    }
}
