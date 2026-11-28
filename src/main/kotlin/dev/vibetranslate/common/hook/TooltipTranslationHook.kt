package dev.vibetranslate.common.hook

import dev.vibetranslate.common.bridge.McComponentAstBridge
import dev.vibetranslate.common.bridge.McComponentLayoutGuard
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.model.TextImportance
import dev.vibetranslate.core.pipeline.MicroBatchScheduler
import dev.vibetranslate.core.pipeline.MultiLineCohesionPlanner
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style

/**
 * Semantic Item Tooltip hook with:
 * - Instant `Alt`-hold 0ms original-text peek
 * - Cohesive multi-line Lore paragraph merging (re-split smoothly across original line count)
 * - Lossless AST projection preserving RGB/Legacy colors, custom icon fonts, HoverEvents, and `{0}` slots.
 */
object TooltipTranslationHook {

    private val reentrancyGuard = ThreadLocal.withInitial { false }
    private val forceRawPeek = ThreadLocal.withInitial { false }

    private var cachedInputLines: List<Component>? = null
    private var cachedOutputLines: List<Component>? = null
    private var cachedBoundaryId: String = ""
    private var cachedInvalidationRev: Long = -1L
    private var cachedCrowdVer: Long = -1L
    private var cachedPutRev: Long = -1L
    private var cachedHadMiss: Boolean = false

    fun <T> withForcedRawPeek(block: () -> T): T {
        val prev = forceRawPeek.get()
        forceRawPeek.set(true)
        return try {
            block()
        } finally {
            forceRawPeek.set(prev)
        }
    }

    fun transformTooltipLines(lines: List<Component>?): List<Component>? {
        if (lines.isNullOrEmpty()) return lines
        if (reentrancyGuard.get() || forceRawPeek.get()) return lines

        val showTranslated = ClientSessionRuntime.shouldDisplayTranslation()

        reentrancyGuard.set(true)
        try {
            val boundary = ClientSessionRuntime.activeDynamicBoundary()
            val invRev = ClientSessionRuntime.l1Cache.invalidationRevision()
            val crowdVer = boundary.crowdsourced.version()
            val putRev = ClientSessionRuntime.l1Cache.putRevision()

            if (cachedOutputLines != null &&
                boundary.key.id == cachedBoundaryId &&
                invRev == cachedInvalidationRev &&
                crowdVer == cachedCrowdVer &&
                (!cachedHadMiss || putRev == cachedPutRev) &&
                cachedInputLines == lines
            ) {
                return if (showTranslated) cachedOutputLines else lines
            }

            var modified: ArrayList<Component>? = null
            var anyMissPending = false

            // 1. Always translate line 0 (item title) via lossless AST
            val titleLine = lines[0]
            val titleLayoutSafe = McComponentLayoutGuard.inspect(titleLine, McComponentLayoutGuard.Surface.TOOLTIP) == McComponentLayoutGuard.LayoutVerdict.SAFE
            val titleServerAuthored = McComponentAstBridge.containsServerAuthoredText(titleLine)
            if (titleLayoutSafe && (!boundary.isDormant || titleServerAuthored)) {
                val res0 = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                    boundary = boundary,
                    rootNode = McComponentAstBridge.toAstNode(titleLine),
                    emptyStyle = Style.EMPTY,
                    mergeStyle = McComponentAstBridge::mergeStyles,
                    gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                    importance = TextImportance.STANDARD_UI,
                    allowBoundaryProbing = titleServerAuthored,
                    priority = MicroBatchScheduler.PRIORITY_URGENT,
                    onAstReady = null,
                )
                if (res0 is TranslationCoordinator.SyncResolution.Hit) {
                    modified = ArrayList(lines)
                    modified[0] = McComponentAstBridge.fromAstNode(res0.translated)
                } else if (res0 is TranslationCoordinator.SyncResolution.MissPending) {
                    anyMissPending = true
                }
            }

            if (lines.size <= 1) {
                val out = modified ?: lines
                storeTooltipCache(lines, out, boundary.key.id, invRev, crowdVer, putRev, anyMissPending)
                return if (showTranslated) out else lines
            }

            // 2. Plan multi-line prose groups for lore lines (indices 1..lastIndex)
            val loreSlice = lines.subList(1, lines.size)
            val lorePlain = loreSlice.map { it.string }
            val groups = MultiLineCohesionPlanner.planGroups(lorePlain)

            for (group in groups) {
                if (group.isMultiLine) {
                    val anyServerAuthored = (group.startIndex..group.endIndexInclusive)
                        .any { idx -> McComponentAstBridge.containsServerAuthoredText(loreSlice[idx]) }
                    val allSimpleUniformStyle = (group.startIndex..group.endIndexInclusive)
                        .all { idx -> hasUniformSingleStyle(loreSlice[idx]) }

                    if (allSimpleUniformStyle && (!boundary.isDormant || anyServerAuthored)) {
                        val mergedRes = ClientSessionRuntime.coordinator.resolveSyncOrEnqueue(
                            boundary = boundary,
                            rawText = group.mergedText,
                            importance = if (group.mergedText.length >= 45) {
                                TextImportance.HIGH_VALUE_LORE
                            } else {
                                TextImportance.STANDARD_UI
                            },
                            allowBoundaryProbing = anyServerAuthored,
                            priority = MicroBatchScheduler.PRIORITY_URGENT,
                            onTranslatedReady = null,
                        )
                        if (mergedRes is TranslationCoordinator.SyncResolution.Hit) {
                            val splitLines = MultiLineCohesionPlanner.splitTranslatedAcrossLines(
                                translated = mergedRes.translated,
                                lineWeights = group.lineWeights,
                            )
                            if (modified == null) modified = ArrayList(lines)
                            for (offset in 0 until group.lineCount) {
                                val srcComp = loreSlice[group.startIndex + offset]
                                val baseStyle = primaryStyleOf(srcComp)
                                val safeStyle = McComponentAstBridge.sanitizeFontForTranslatedText(baseStyle, splitLines[offset])
                                modified[1 + group.startIndex + offset] =
                                    Component.literal(splitLines[offset]).withStyle(safeStyle)
                            }
                        } else if (mergedRes is TranslationCoordinator.SyncResolution.MissPending) {
                            anyMissPending = true
                        }
                        continue
                    }
                }

                // Single-line or multi-colored rich AST fallback
                for (offset in 0 until group.lineCount) {
                    val loreIdx = group.startIndex + offset
                    val originalLine = loreSlice[loreIdx]
                    if (McComponentLayoutGuard.inspect(originalLine, McComponentLayoutGuard.Surface.TOOLTIP) != McComponentLayoutGuard.LayoutVerdict.SAFE) {
                        continue
                    }
                    val isServerAuthored = McComponentAstBridge.containsServerAuthoredText(originalLine)
                    if (boundary.isDormant && !isServerAuthored) continue

                    val astRoot = McComponentAstBridge.toAstNode(originalLine)
                    val importance = if (originalLine.string.length >= 36) {
                        TextImportance.HIGH_VALUE_LORE
                    } else {
                        TextImportance.STANDARD_UI
                    }
                    val resolution = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                        boundary = boundary,
                        rootNode = astRoot,
                        emptyStyle = Style.EMPTY,
                        mergeStyle = McComponentAstBridge::mergeStyles,
                        gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                        importance = importance,
                        allowBoundaryProbing = isServerAuthored,
                        priority = MicroBatchScheduler.PRIORITY_URGENT,
                        onAstReady = null,
                    )
                    if (resolution is TranslationCoordinator.SyncResolution.Hit) {
                        if (modified == null) modified = ArrayList(lines)
                        modified[1 + loreIdx] = McComponentAstBridge.fromAstNode(resolution.translated)
                    } else if (resolution is TranslationCoordinator.SyncResolution.MissPending) {
                        anyMissPending = true
                    }
                }
            }

            val out = modified ?: lines
            storeTooltipCache(lines, out, boundary.key.id, invRev, crowdVer, putRev, anyMissPending)
            return if (showTranslated) out else lines
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("TooltipTranslationHook", t)
            return lines
        } finally {
            reentrancyGuard.set(false)
        }
    }

    private fun storeTooltipCache(
        input: List<Component>,
        output: List<Component>,
        boundaryId: String,
        invRev: Long,
        crowdVer: Long,
        putRev: Long,
        hadMiss: Boolean,
    ) {
        cachedInputLines = ArrayList(input)
        cachedOutputLines = output
        cachedBoundaryId = boundaryId
        cachedInvalidationRev = invRev
        cachedCrowdVer = crowdVer
        cachedPutRev = putRev
        cachedHadMiss = hadMiss
    }

    private fun hasUniformSingleStyle(comp: Component): Boolean {
        val ast = McComponentAstBridge.toAstNode(comp)
        if (ast.children.any { it.content is dev.vibetranslate.core.pipeline.ComponentAstProjector.NodeContent.ImmutableAtom }) {
            return false
        }
        val nonBlankChildren = ast.children.filter {
            val c = it.content
            c is dev.vibetranslate.core.pipeline.ComponentAstProjector.NodeContent.Text && c.value.isNotBlank()
        }
        if (nonBlankChildren.size <= 1) return true
        val firstStyle = nonBlankChildren.first().style
        return nonBlankChildren.all { it.style == firstStyle }
    }

    private fun primaryStyleOf(comp: Component): Style {
        val ast = McComponentAstBridge.toAstNode(comp)
        val first = ast.children.firstOrNull {
            val c = it.content
            c is dev.vibetranslate.core.pipeline.ComponentAstProjector.NodeContent.Text && c.value.isNotBlank()
        }
        return first?.style ?: comp.style
    }
}
