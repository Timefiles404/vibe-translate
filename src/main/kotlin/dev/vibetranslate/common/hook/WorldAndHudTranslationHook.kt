package dev.vibetranslate.common.hook

import dev.vibetranslate.common.VibeTranslateClient
import dev.vibetranslate.common.bridge.McComponentAstBridge
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.model.TextImportance
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import java.util.concurrent.atomic.AtomicLong
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.FormattedText
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style

interface SignCacheInvalidator {
    fun `vibetranslate$invalidateSignCache`()
}

interface TextDisplayCacheInvalidator {
    fun `vibetranslate$invalidateDisplayCache`()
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
    private val e2eLoggedSamples = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun logE2eOnce(surface: String, translated: Component) {
        if (!e2eVerboseLog) return
        val s = translated.string
        if (e2eLoggedSamples.add("$surface:$s")) {
            VibeTranslateClient.logger.info("[Vibe Translate E2E] {} translated -> {}", surface, s)
        }
    }

    fun currentBookRefreshRevision(): Long = bookRefreshCounter.get()

    /**
     * Generic per-frame semantic Component translator (used by BossBar, Scoreboard, Entity CustomName).
     */
    fun translateFrameComponent(
        original: Component?,
        importance: TextImportance = TextImportance.EPHEMERAL_HUD,
    ): Component? {
        InboundChatHook.syncChatAltPeek()
        if (original == null) return null
        if (reentrancyGuard.get() || PlatformInputBridge.isAltDown()) return original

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
                onAstReady = null,
            )
            return if (res is TranslationCoordinator.SyncResolution.Hit) {
                McComponentAstBridge.fromAstNode(res.translated).also { logE2eOnce("FrameHUD", it) }
            } else {
                original
            }
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("WorldAndHud.Frame", t)
            return original
        } finally {
            reentrancyGuard.set(false)
        }
    }

    fun translateMutableFrameComponent(
        original: MutableComponent?,
        importance: TextImportance = TextImportance.EPHEMERAL_HUD,
    ): MutableComponent? {
        if (original == null) return null
        val out = translateFrameComponent(original, importance) ?: return null
        return out as? MutableComponent ?: out.copy()
    }

    /**
     * Sign & HangingSign line translator with automatic `SignText.renderMessages` cache invalidation.
     */
    fun translateSignLine(signInvalidator: SignCacheInvalidator, line: Component?): Component? {
        if (line == null) return null
        if (reentrancyGuard.get() || PlatformInputBridge.isAltDown()) return line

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
            return if (res is TranslationCoordinator.SyncResolution.Hit) {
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

    /**
     * 3D `Display.TextDisplay` hologram translator with `clientDisplayCache` invalidation.
     */
    fun translateTextDisplay(invalidator: TextDisplayCacheInvalidator, text: Component?): Component? {
        if (text == null) return null
        if (reentrancyGuard.get() || PlatformInputBridge.isAltDown()) return text

        reentrancyGuard.set(true)
        try {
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
                onAstReady = {
                    Minecraft.getInstance().execute {
                        invalidator.`vibetranslate$invalidateDisplayCache`()
                    }
                },
            )
            return if (res is TranslationCoordinator.SyncResolution.Hit) {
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
        if (reentrancyGuard.get() || PlatformInputBridge.isAltDown()) return page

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
            return if (res is TranslationCoordinator.SyncResolution.Hit) {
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
        if (reentrancyGuard.get() || PlatformInputBridge.isAltDown()) return page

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
            return if (res is TranslationCoordinator.SyncResolution.Hit) {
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
        return resolveHudEventComponent(
            original = message,
            importance = TextImportance.EPHEMERAL_HUD,
            applyAsync = { orig, trans -> hudMutator.`vibetranslate$replaceOverlayIfMatches`(orig, trans) },
        )
    }

    fun onHudSetTitle(hudMutator: HudOverlayMutator, title: Component?): Component? {
        return resolveHudEventComponent(
            original = title,
            importance = TextImportance.STANDARD_UI,
            applyAsync = { orig, trans -> hudMutator.`vibetranslate$replaceTitleIfMatches`(orig, trans) },
        )
    }

    fun onHudSetSubtitle(hudMutator: HudOverlayMutator, subtitle: Component?): Component? {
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
        if (reentrancyGuard.get() || PlatformInputBridge.isAltDown()) return original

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
                        if (!PlatformInputBridge.isAltDown()) {
                            val built = McComponentAstBridge.fromAstNode(translatedAst)
                            logE2eOnce("TitleOrActionBar", built)
                            applyAsync(original, built)
                        }
                    }
                },
            )
            return if (res is TranslationCoordinator.SyncResolution.Hit) {
                McComponentAstBridge.fromAstNode(res.translated).also { logE2eOnce("FrameHUD", it) }
            } else {
                original
            }
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("WorldAndHud.HudOverlay", t)
            return original
        } finally {
            reentrancyGuard.set(false)
        }
    }
}
