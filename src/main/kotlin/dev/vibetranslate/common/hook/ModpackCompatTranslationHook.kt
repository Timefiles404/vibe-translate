package dev.vibetranslate.common.hook

import dev.vibetranslate.common.bridge.McComponentAstBridge
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.model.TextImportance
import dev.vibetranslate.core.pipeline.ModpackMarkupShield
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style

interface ScreenTitleSyncAccess {
    fun `vibetranslate$syncContainerTitle`()
}

/**
 * Semantic compatibility hook for major modpack ecosystems (FTB Quests & Patchouli)
 * without requiring compile-time mod dependencies or `Font.draw` tampering.
 *
 * - Routes through `ClientSessionRuntime.packBoundary` so quest/guidebook translations
 *   persist across worlds within the same modpack.
 * - Shields Patchouli `$(...)` macros and FTB `{image:...}` embeds via [ModpackMarkupShield].
 * - Honors Hold `Alt` instant original peek.
 */
object ModpackCompatTranslationHook {

    private val reentrancyGuard = ThreadLocal.withInitial { false }

    fun translateModpackComponent(original: Component?): Component? {
        if (original == null) return null
        if (reentrancyGuard.get() || PlatformInputBridge.isAltDown()) return original

        reentrancyGuard.set(true)
        try {
            ClientSessionRuntime.ensureBootstrapped()
            val boundary = ClientSessionRuntime.packBoundary
            if (boundary.isDormant) return original

            val astRoot = McComponentAstBridge.toAstNode(original)
            val res = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = astRoot,
                emptyStyle = Style.EMPTY,
                mergeStyle = McComponentAstBridge::mergeStyles,
                gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                importance = TextImportance.HIGH_VALUE_LORE,
                onAstReady = null,
            )
            return if (res is TranslationCoordinator.SyncResolution.Hit) {
                McComponentAstBridge.fromAstNode(res.translated)
            } else {
                original
            }
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("ModpackCompat.Component", t)
            return original
        } finally {
            reentrancyGuard.set(false)
        }
    }

    fun translateModpackMutableComponent(original: MutableComponent?): MutableComponent? {
        if (original == null) return null
        val out = translateModpackComponent(original) ?: return null
        return out as? MutableComponent ?: out.copy()
    }

    /**
     * Preserves 1-to-1 line count for FTB Quests `Quest#getDescription` (which indexes lines & `{@pagebreak}`).
     */
    fun translateModpackComponentList(lines: List<Component>?): List<Component>? {
        if (lines.isNullOrEmpty()) return lines
        if (reentrancyGuard.get() || PlatformInputBridge.isAltDown()) return lines

        var anyChanged = false
        val out = ArrayList<Component>(lines.size)
        for (line in lines) {
            val rawStr = line.string.trim()
            if (rawStr == "{@pagebreak}" || rawStr.startsWith("{image:")) {
                out.add(line)
                continue
            }
            val translated = translateModpackComponent(line) ?: line
            if (translated !== line) anyChanged = true
            out.add(translated)
        }
        return if (anyChanged) out else lines
    }

    /**
     * Shields Patchouli `$(...)` markup codes before translating raw guidebook paragraph `Component`s
     * right before `BookTextParser.parse(Component)` lays out wrapped lines.
     */
    fun translatePatchouliMarkupComponent(original: Component?): Component? {
        if (original == null) return null
        if (reentrancyGuard.get() || PlatformInputBridge.isAltDown()) return original

        val rawString = original.string
        if (rawString.isBlank()) return original

        reentrancyGuard.set(true)
        try {
            ClientSessionRuntime.ensureBootstrapped()
            val boundary = ClientSessionRuntime.packBoundary
            if (boundary.isDormant) return original

            val shielded = ModpackMarkupShield.shield(rawString)
            val res = ClientSessionRuntime.coordinator.resolveSyncOrEnqueue(
                boundary = boundary,
                rawText = shielded.maskedText,
                importance = TextImportance.HIGH_VALUE_LORE,
                onTranslatedReady = null,
            )
            return if (res is TranslationCoordinator.SyncResolution.Hit) {
                val restored = ModpackMarkupShield.restore(res.translated, shielded.macros)
                Component.literal(restored).withStyle(original.style)
            } else {
                original
            }
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("ModpackCompat.Patchouli", t)
            return original
        } finally {
            reentrancyGuard.set(false)
        }
    }
}
