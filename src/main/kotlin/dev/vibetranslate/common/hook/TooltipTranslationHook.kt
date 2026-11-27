package dev.vibetranslate.common.hook

import dev.vibetranslate.common.bridge.McComponentAstBridge
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.model.TextImportance
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import net.minecraft.network.chat.Component

/**
 * Semantic Item Tooltip hook with instant `Alt`-hold original-text peek.
 *
 * Preserves RGB/Legacy colors, custom icon fonts, HoverEvents, and dynamic attribute numbers (`{0}`).
 */
object TooltipTranslationHook {

    private val reentrancyGuard = ThreadLocal.withInitial { false }

    fun transformTooltipLines(lines: List<Component>?): List<Component>? {
        if (lines.isNullOrEmpty()) return lines
        if (reentrancyGuard.get()) return lines

        // Invisible Escape Hatch: Hold Alt -> 0ms untouched original text peek!
        if (PlatformInputBridge.isAltDown()) {
            return lines
        }

        reentrancyGuard.set(true)
        try {
            val boundary = ClientSessionRuntime.activeDynamicBoundary()

            var modified: ArrayList<Component>? = null
            for (i in lines.indices) {
                val originalLine = lines[i]
                val isServerAuthored = McComponentAstBridge.containsServerAuthoredText(originalLine)
                if (boundary.isDormant && !isServerAuthored) continue

                val astRoot = McComponentAstBridge.toAstNode(originalLine)
                val importance = if (i > 0 && originalLine.string.length >= 36) {
                    TextImportance.HIGH_VALUE_LORE
                } else {
                    TextImportance.STANDARD_UI
                }

                val resolution = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                    boundary = boundary,
                    rootNode = astRoot,
                    emptyStyle = net.minecraft.network.chat.Style.EMPTY,
                    mergeStyle = McComponentAstBridge::mergeStyles,
                    gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                    importance = importance,
                    allowBoundaryProbing = isServerAuthored,
                    onAstReady = null, // Tooltips re-query every frame while hovered -> next frame hits L1 in <0.02ms!
                )

                if (resolution is TranslationCoordinator.SyncResolution.Hit) {
                    if (modified == null) {
                        modified = ArrayList(lines)
                    }
                    modified[i] = McComponentAstBridge.fromAstNode(resolution.translated)
                }
            }
            return modified ?: lines
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("TooltipTranslationHook", t)
            return lines
        } finally {
            reentrancyGuard.set(false)
        }
    }
}
