package dev.vibetranslate.common.ux

import dev.vibetranslate.common.bridge.McComponentAstBridge
import dev.vibetranslate.common.bridge.McComponentLayoutGuard
import dev.vibetranslate.common.bridge.McResourcePackFontRegistry
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.model.TextImportance
import dev.vibetranslate.core.pipeline.DoNotTranslateGuard
import dev.vibetranslate.core.pipeline.FancyFontNormalizer
import dev.vibetranslate.core.pipeline.MicroBatchScheduler
import dev.vibetranslate.core.pipeline.MultiLineCohesionPlanner
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import dev.vibetranslate.core.ux.AdaptiveHudStreamDebouncer
import dev.vibetranslate.core.ux.CompanionDockMode
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
//? if >=1.21.11 {
import net.minecraft.network.chat.FontDescription
//?}
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.FormattedText
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style
import net.minecraft.util.FormattedCharSequence

/**
 * 100% server-agnostic, style-preserving Companion Translation Overlay for pixel-coupled /
 * shader-positioned HUDs (RPG dialogue boxes, full-screen selection screens, negative-space canvases).
 *
 * Key design pillars:
 * 1. **Lossless Rich Style & Smart Entry Splitting**: Splits on `\u0001`, `\n`, non-space PUA icons,
 *    and wide `>=3` space gaps so distinct UI hints NEVER merge into one flat line; preserves exact
 *    RGB/Legacy colors, bold & italic styles per span through `:core` AST translation (`PRIORITY_URGENT`).
 * 2. **Style-Aware Vertical Clustering**: Merges wrapped multi-line prose ONLY when vertically stacked
 *    lines share the same base color/bold style and full prose width (never gluing colored titles onto
 *    descriptions!).
 * 3. **Zero-Drift Stable Positioning**: Computes auto-dock strictly from the full source layout (NEVER
 *    from partial async translation arrival count) and locks the dock per active HUD episode with
 *    hysteresis + stable prose width aligned directly above bottom HUD boxes.
 * 4. **Double-Alt In-Place Tweaks & Drag-to-Place**: Clicking the companion card inside
 *    [HudAltInspectScreen] toggles the opacity/dock popover; dragging the card places it at any
 *    normalized custom screen coordinate saved to `ux-preferences.json`.
 */
object HudCompanionOverlay {

    interface CompanionPainter {
        fun fillRect(x1: Int, y1: Int, x2: Int, y2: Int, argb: Int)
        fun drawText(font: Font, text: Component, x: Int, y: Int, argb: Int)
        fun drawSequence(font: Font, seq: FormattedCharSequence, x: Int, y: Int, argb: Int)
    }

    private val shortServerOrVersionRegex = Regex(
        """^(?:v?\d+(?:\.\d+)+(?:[._-][0-9A-Za-z]+)*|[A-Z]{2,3}\d{1,3})$""",
    )

    private data class StyledSpan(
        var text: String,
        val style: Style,
    )

    private data class RawHudEntry(
        val spans: MutableList<StyledSpan>,
        val fontId: String?,
        val ascent: Int?,
        val xStartPx: Int,
        var xEndPx: Int,
        val orderIndex: Int,
    ) {
        val xCenterPx: Int get() = (xStartPx + xEndPx) / 2
        val plainText: String get() = spans.joinToString("") { it.text }
        val primaryStyle: Style get() = spans.firstOrNull { it.text.isNotBlank() }?.style ?: Style.EMPTY
        val primaryColorRgb: Int? get() = primaryStyle.color?.value
        val primaryBold: Boolean get() = primaryStyle.isBold
    }

    private data class StyledHudItem(
        val cacheKey: String,
        val plainText: String,
        val component: Component,
        val primaryColorRgb: Int?,
        val primaryBold: Boolean,
        val relCenterX: Int,
        val isShortActionHint: Boolean,
    )

    private data class SpatialOccupancy(
        val leftWeight: Int,
        val centerWeight: Int,
        val rightWeight: Int,
    )

    private data class ExtractedHudPayload(
        val surface: McComponentLayoutGuard.Surface,
        val items: List<StyledHudItem>,
        val occupancy: SpatialOccupancy,
    )

    private sealed interface TweakAction {
        data object OpacityDown : TweakAction
        data object OpacityUp : TweakAction
        data class SetDock(val dock: CompanionDockMode) : TweakAction
        data object ToggleEnabled : TweakAction
        data object ClosePopover : TweakAction
    }

    private data class ClickRect(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val action: TweakAction,
    )

    private val debouncer = AdaptiveHudStreamDebouncer()

    @Volatile
    private var activeSurface: McComponentLayoutGuard.Surface = McComponentLayoutGuard.Surface.ACTION_BAR

    @Volatile
    private var activeOccupancy: SpatialOccupancy = SpatialOccupancy(0, 1, 0)

    @Volatile
    private var activeSourceItems: List<StyledHudItem> = emptyList()

    @Volatile
    private var lastSnapshotSignature: String = ""

    @Volatile
    private var lastRequestedSignature: String = ""

    @Volatile
    private var lastBoundaryId: String = ""

    // Stable per-episode dock lock preventing jumping/teleporting while translations stream in
    @Volatile
    private var lockedAutoDock: CompanionDockMode? = null

    @Volatile
    private var pendingDockCandidate: CompanionDockMode? = null

    @Volatile
    private var pendingDockSinceMs: Long = 0L

    private val translatedByKey = ConcurrentHashMap<String, Component>()

    // Last rendered card bounds & Double-Alt inline tweak / drag-to-place state
    @Volatile
    private var lastCardBounds: IntArray? = null

    @Volatile
    private var freezeSettingsPillBounds: IntArray? = null

    @Volatile
    private var tweakPopoverOpen: Boolean = false

    @Volatile
    private var tweakPopoverBounds: IntArray? = null

    @Volatile
    private var tweakButtons: List<ClickRect> = emptyList()

    private var cardDragArmed: Boolean = false
    private var cardDragging: Boolean = false
    private var cardDragStartMouseX: Int = 0
    private var cardDragStartMouseY: Int = 0
    private var cardDragOffsetX: Int = 0
    private var cardDragOffsetY: Int = 0
    private var cardDragPreviewLeft: Int = -1
    private var cardDragPreviewTop: Int = -1

    fun isTweakPopoverOpen(): Boolean = tweakPopoverOpen

    fun isInteractingInFreeze(): Boolean = tweakPopoverOpen || cardDragging

    fun settingsPillReservedWidthPx(font: Font): Int {
        val pct = (ClientSessionRuntime.uxPreferences.companionOpacity * 100f).roundToInt()
        return font.width("⚙ 译文浮层 ${pct}%") + 20
    }

    fun onFreezeScreenClosed() {
        tweakPopoverOpen = false
        tweakPopoverBounds = null
        tweakButtons = emptyList()
        freezeSettingsPillBounds = null
        resetDragState()
    }

    private fun resetDragState() {
        cardDragArmed = false
        cardDragging = false
        cardDragPreviewLeft = -1
        cardDragPreviewTop = -1
    }

    /**
     * Observes a layout-guarded HUD `Component` (`ACTION_BAR`, `TITLE`, `SUBTITLE`, `BOSS_BAR`).
     * Extracts structured, styled human-readable entries generically without server hardcoding.
     */
    fun onLayoutGuardedHud(surface: McComponentLayoutGuard.Surface, component: Component?) {
        if (component == null) {
            if (surface == activeSurface) clearIfActive(surface)
            return
        }

        val extracted = extractReadablePayload(surface, component)
        if (extracted == null) {
            if (surface == activeSurface) {
                clearIfActive(surface)
            }
            return
        }

        activeSurface = surface
        activeOccupancy = extracted.occupancy
        activeSourceItems = extracted.items
        val snap = debouncer.observe(extracted.items.map { it.plainText })
        if (snap != null && snap.signature != lastSnapshotSignature) {
            lastSnapshotSignature = snap.signature
            if (translatedByKey.size > 256) {
                translatedByKey.clear()
            }
        }
    }

    fun clearIfActive(surface: McComponentLayoutGuard.Surface? = null) {
        if (surface == null || surface == activeSurface) {
            debouncer.clear()
            activeSourceItems = emptyList()
            lastSnapshotSignature = ""
            lockedAutoDock = null
            pendingDockCandidate = null
            pendingDockSinceMs = 0L
        }
    }

    /**
     * Live gameplay HUD render pass (`Hud.extractRenderState` / `Gui.render`).
     * Silently prefetches translations once settled, and renders styled companion card when
     * [ClientSessionRuntime.shouldDisplayTranslation] is `true` and no Screen is open.
     */
    fun renderOnHud(
        painter: CompanionPainter,
        screenWidth: Int,
        screenHeight: Int,
        overlayMessageTime: Int,
    ) {
        val prefs = ClientSessionRuntime.uxPreferences
        if (!prefs.companionEnabled) return

        val mc = Minecraft.getInstance() ?: return
        if (activeSurface == McComponentLayoutGuard.Surface.ACTION_BAR) {
            if (overlayMessageTime <= 0) {
                clearIfActive(McComponentLayoutGuard.Surface.ACTION_BAR)
                return
            } else {
                debouncer.keepAlive()
            }
        }
        val snap = debouncer.currentSnapshot() ?: run {
            lockedAutoDock = null
            return
        }
        val sourceItems = activeSourceItems
        if (sourceItems.isEmpty()) return

        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        if (!boundary.isDormant) {
            pollOrEnqueueTranslations(snap, sourceItems, boundary)
        }

        if (HudAltInspectController.currentScreen(mc) != null) return
        if (!ClientSessionRuntime.shouldDisplayTranslation()) return

        val font = mc.font ?: return
        val resolvedPairs = resolveDisplayItems(sourceItems)
        if (resolvedPairs.isEmpty()) return

        lastCardBounds = drawCompanionCard(
            painter = painter,
            font = font,
            sourceItems = sourceItems,
            displayItems = resolvedPairs,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            prefs = prefs,
            interactiveHint = false,
            mouseX = -1,
            mouseY = -1,
        )
    }

    /**
     * Renders the companion card (if active) + clickable settings pill & inline tweak popover
     * inside the Double-Tap `Alt` freeze screen ([HudAltInspectScreen]).
     */
    fun renderInFreezeInspect(
        painter: CompanionPainter,
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
    ) {
        val mc = Minecraft.getInstance() ?: return
        val font = mc.font ?: return
        val prefs = ClientSessionRuntime.uxPreferences

        // Top-right clickable pill so user can ALWAYS tweak opacity/dock/toggle even when no HUD card is active
        val pillLabel = Component.literal("⚙ 译文浮层 ${((prefs.companionOpacity * 100f).roundToInt())}%")
        val pw = font.width(pillLabel) + 10
        val px2 = screenWidth - 6
        val px1 = (px2 - pw).coerceAtLeast(6)
        val py1 = 4
        val py2 = 16
        val pillHovered = mouseX in px1..px2 && mouseY in py1..py2
        painter.fillRect(px1, py1, px2, py2, if (pillHovered || tweakPopoverOpen) 0xE6152942.toInt() else 0xC80F172A.toInt())
        drawBorder(painter, px1, py1, px2, py2, if (pillHovered || tweakPopoverOpen) 0xEE5CE1FF.toInt() else 0x88C8A464.toInt())
        painter.drawText(font, pillLabel, px1 + 5, py1 + 2, 0xFFF2C97D.toInt())
        freezeSettingsPillBounds = intArrayOf(px1, py1, px2, py2)

        val snap = debouncer.currentSnapshot()
        val sourceItems = if (snap != null) activeSourceItems else emptyList()
        val previewItems: List<Pair<StyledHudItem, Component>> = if (sourceItems.isNotEmpty()) {
            val resolved = resolveDisplayItems(sourceItems)
            if (resolved.isNotEmpty()) resolved else sourceItems.take(6).map { it to it.component }
        } else if (tweakPopoverOpen || cardDragging) {
            val demo1 = StyledHudItem("demo1", "伴随译文预览", Component.literal("伴随译文预览").withStyle(Style.EMPTY.withColor(0xF2C97D)), 0xF2C97D, false, 0, false)
            val demo2 = StyledHudItem("demo2", "直接拖拽本卡片可自由定位，点击可调透明度", Component.literal("直接拖拽本卡片可自由定位，点击可调透明度"), null, false, 0, false)
            listOf(demo1 to demo1.component, demo2 to demo2.component)
        } else {
            emptyList()
        }

        lastCardBounds = if (previewItems.isNotEmpty() && (prefs.companionEnabled || tweakPopoverOpen || cardDragging)) {
            drawCompanionCard(
                painter = painter,
                font = font,
                sourceItems = if (sourceItems.isNotEmpty()) sourceItems else previewItems.map { it.first },
                displayItems = previewItems,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                prefs = prefs,
                interactiveHint = true,
                mouseX = mouseX,
                mouseY = mouseY,
            )
        } else {
            null
        }

        if (tweakPopoverOpen && !cardDragging) {
            renderTweakPopover(painter, font, screenWidth, screenHeight, mouseX, mouseY, prefs)
        } else {
            tweakPopoverBounds = null
            tweakButtons = emptyList()
        }
    }

    fun onFreezeMouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button != 0) return false
        val mx = mouseX.toInt()
        val my = mouseY.toInt()

        // 1. Buttons inside open tweak popover
        if (tweakPopoverOpen) {
            for (btn in tweakButtons) {
                if (mx in btn.x1..btn.x2 && my in btn.y1..btn.y2) {
                    applyTweakAction(btn.action)
                    return true
                }
            }
            val pop = tweakPopoverBounds
            if (pop != null && mx in pop[0]..pop[2] && my in pop[1]..pop[3]) {
                return true
            }
        }

        // 2. Top-right settings pill
        freezeSettingsPillBounds?.let { r ->
            if (mx in r[0]..r[2] && my in r[1]..r[3]) {
                tweakPopoverOpen = !tweakPopoverOpen
                return true
            }
        }

        // 3. Pressing on companion card arms drag-to-place OR toggles tweak popover on simple click release!
        lastCardBounds?.let { r ->
            if (mx in r[0]..r[2] && my in r[1]..r[3]) {
                cardDragArmed = true
                cardDragging = false
                cardDragStartMouseX = mx
                cardDragStartMouseY = my
                cardDragOffsetX = mx - r[0]
                cardDragOffsetY = my - r[1]
                cardDragPreviewLeft = r[0]
                cardDragPreviewTop = r[1]
                return true
            }
        }

        if (tweakPopoverOpen) {
            tweakPopoverOpen = false
            return true
        }
        return false
    }

    fun onFreezeMouseDragged(mouseX: Double, mouseY: Double, button: Int, screenWidth: Int, screenHeight: Int): Boolean {
        if (button != 0 || !cardDragArmed) return false
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        if (!cardDragging && abs(mx - cardDragStartMouseX) < 4 && abs(my - cardDragStartMouseY) < 4) {
            return true
        }
        cardDragging = true
        tweakPopoverOpen = false
        val r = lastCardBounds
        val cardW = if (r != null) (r[2] - r[0]).coerceAtLeast(60) else 180
        val cardH = if (r != null) (r[3] - r[1]).coerceAtLeast(24) else 40
        cardDragPreviewLeft = (mx - cardDragOffsetX).coerceIn(6, (screenWidth - cardW - 6).coerceAtLeast(6))
        cardDragPreviewTop = (my - cardDragOffsetY).coerceIn(20, (screenHeight - cardH - 6).coerceAtLeast(20))
        return true
    }

    fun onFreezeMouseReleased(mouseX: Double, mouseY: Double, button: Int, screenWidth: Int, screenHeight: Int): Boolean {
        if (button != 0 || !cardDragArmed) return false
        val wasDragging = cardDragging
        val finalLeft = cardDragPreviewLeft
        val finalTop = cardDragPreviewTop
        val r = lastCardBounds
        resetDragState()

        if (wasDragging && finalLeft >= 0 && finalTop >= 0) {
            val cardW = if (r != null) (r[2] - r[0]).coerceAtLeast(60) else 180
            val cardH = if (r != null) (r[3] - r[1]).coerceAtLeast(24) else 40
            val availW = (screenWidth - cardW - 12).coerceAtLeast(1).toFloat()
            val availH = (screenHeight - cardH - 26).coerceAtLeast(1).toFloat()
            val normX = ((finalLeft - 6) / availW).coerceIn(0.01f, 0.99f)
            val normY = ((finalTop - 20) / availH).coerceIn(0.01f, 0.99f)
            val cur = ClientSessionRuntime.uxPreferences
            ClientSessionRuntime.updateUxPreferences(
                cur.copy(companionCustomX = normX, companionCustomY = normY),
            )
            return true
        }

        // Simple click without dragging -> toggle inline style tweak popover!
        tweakPopoverOpen = !tweakPopoverOpen
        return true
    }

    private fun applyTweakAction(action: TweakAction) {
        val cur = ClientSessionRuntime.uxPreferences
        val updated = when (action) {
            TweakAction.OpacityDown -> cur.copy(companionOpacity = (cur.companionOpacity - 0.10f).coerceIn(0.35f, 0.95f))
            TweakAction.OpacityUp -> cur.copy(companionOpacity = (cur.companionOpacity + 0.10f).coerceIn(0.35f, 0.95f))
            is TweakAction.SetDock -> {
                lockedAutoDock = null
                cur.copy(companionDock = action.dock, companionCustomX = -1f, companionCustomY = -1f)
            }
            TweakAction.ToggleEnabled -> cur.copy(companionEnabled = !cur.companionEnabled)
            TweakAction.ClosePopover -> {
                tweakPopoverOpen = false
                return
            }
        }
        ClientSessionRuntime.updateUxPreferences(updated)
    }

    private fun renderTweakPopover(
        painter: CompanionPainter,
        font: Font,
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
        prefs: dev.vibetranslate.core.ux.UxPreferences,
    ) {
        val buttons = ArrayList<ClickRect>()
        val popW = 252
        val popH = 66

        val card = lastCardBounds
        var px = if (card != null) {
            ((card[0] + card[2] - popW) / 2).coerceIn(6, (screenWidth - popW - 6).coerceAtLeast(6))
        } else {
            (screenWidth - popW - 6).coerceAtLeast(6)
        }
        var py = if (card != null && card[3] + popH + 8 < screenHeight) {
            card[3] + 5
        } else if (card != null && card[1] - popH - 6 >= 18) {
            card[1] - popH - 5
        } else {
            22
        }
        px = px.coerceIn(6, (screenWidth - popW - 6).coerceAtLeast(6))
        py = py.coerceIn(18, (screenHeight - popH - 6).coerceAtLeast(18))

        painter.fillRect(px - 1, py - 1, px + popW + 1, py + popH + 1, 0xCC5CE1FF.toInt())
        painter.fillRect(px, py, px + popW, py + popH, 0xEC0E1422.toInt())

        // Row 1: Header + Opacity [-] 78% [+] + Toggle ON/OFF + Close
        val r1Y = py + 5
        painter.drawText(font, Component.literal("伴随译文样式"), px + 7, r1Y + 2, 0xFFF2C97D.toInt())

        val opPct = (prefs.companionOpacity * 100f).roundToInt()
        var cx = px + 76
        cx = drawMiniButton(painter, font, buttons, cx, r1Y, "－", mouseX, mouseY, false, TweakAction.OpacityDown) + 3
        val pctLabel = Component.literal("${opPct}%")
        painter.drawText(font, pctLabel, cx + 1, r1Y + 2, 0xFFE2E8F0.toInt())
        cx += font.width(pctLabel) + 4
        cx = drawMiniButton(painter, font, buttons, cx, r1Y, "＋", mouseX, mouseY, false, TweakAction.OpacityUp) + 6

        val toggleLabel = if (prefs.companionEnabled) "已开" else "已关"
        drawMiniButton(painter, font, buttons, cx, r1Y, toggleLabel, mouseX, mouseY, prefs.companionEnabled, TweakAction.ToggleEnabled)
        drawMiniButton(painter, font, buttons, px + popW - 18, r1Y, "✕", mouseX, mouseY, false, TweakAction.ClosePopover)

        // Row 2: Dock position pills (picking any preset resets custom drag coordinates cleanly)
        val r2Y = py + 24
        painter.drawText(font, Component.literal("位置:"), px + 7, r2Y + 2, 0xFF94A3B8.toInt())
        var dx = px + 36
        for (dock in CompanionDockMode.entries) {
            val selected = !prefs.hasCustomCompanionPosition && prefs.companionDock == dock
            dx = drawMiniButton(painter, font, buttons, dx, r2Y, dock.labelZh, mouseX, mouseY, selected, TweakAction.SetDock(dock)) + 3
        }

        // Row 3: Tip
        val tip = if (prefs.hasCustomCompanionPosition) {
            "当前为自由拖拽定位 · 点上方预设可重置"
        } else {
            "可直接拖拽浮层卡片自由定位 · 实时保存"
        }
        painter.drawText(font, Component.literal(tip), px + 7, py + 48, 0xFF64748B.toInt())

        tweakButtons = buttons
        tweakPopoverBounds = intArrayOf(px, py, px + popW, py + popH)
    }

    private fun drawMiniButton(
        painter: CompanionPainter,
        font: Font,
        outButtons: MutableList<ClickRect>,
        x: Int,
        y: Int,
        label: String,
        mouseX: Int,
        mouseY: Int,
        active: Boolean,
        action: TweakAction,
    ): Int {
        val comp = Component.literal(label)
        val w = font.width(comp) + 8
        val h = 13
        val hovered = mouseX in x..(x + w) && mouseY in y..(y + h)
        val bg = when {
            hovered -> 0xDD0284C7.toInt()
            active -> 0xBB1D4ED8.toInt()
            else -> 0x881E293B.toInt()
        }
        val fg = when {
            hovered -> 0xFFFFFFFF.toInt()
            active -> 0xFF93C5FD.toInt()
            else -> 0xFFCBD5E1.toInt()
        }
        painter.fillRect(x, y, x + w, y + h, bg)
        drawBorder(painter, x, y, x + w, y + h, if (active || hovered) 0xAA38BDF8.toInt() else 0x55475569.toInt())
        painter.drawText(font, comp, x + 4, y + 2, fg)
        outButtons.add(ClickRect(x, y, x + w, y + h, action))
        return x + w
    }

    private fun drawCompanionCard(
        painter: CompanionPainter,
        font: Font,
        sourceItems: List<StyledHudItem>,
        displayItems: List<Pair<StyledHudItem, Component>>,
        screenWidth: Int,
        screenHeight: Int,
        prefs: dev.vibetranslate.core.ux.UxPreferences,
        interactiveHint: Boolean,
        mouseX: Int,
        mouseY: Int,
    ): IntArray? {
        // Separate primary content from trailing short action hints so dialogue cards stay compact & stable
        val primaryDisplays = displayItems.filter { !it.first.isShortActionHint }
        val footerHints = displayItems.filter { it.first.isShortActionHint }
        val mainList = if (primaryDisplays.isNotEmpty()) primaryDisplays else displayItems
        val hasProseBody = sourceItems.any { !it.isShortActionHint && it.plainText.length >= 26 }
        val isCompactDialogueLayout = sourceItems.count { !it.isShortActionHint } <= 2 ||
            (hasProseBody && sourceItems.count { !it.isShortActionHint } <= 3)

        val maxContentW = if (isCompactDialogueLayout) {
            (screenWidth - 36).coerceIn(160, 236)
        } else {
            (screenWidth / 2).coerceIn(160, 248)
        }

        val renderedSeqs = ArrayList<Pair<FormattedCharSequence, Int>>() // (seq, defaultFallbackArgb)
        val hasSpeakerHeader = isCompactDialogueLayout &&
            mainList.size == 2 &&
            mainList[0].first.plainText.length <= 24 &&
            mainList[1].first.plainText.length >= 12

        if (hasSpeakerHeader) {
            val headerComp = Component.literal("✦ ").withStyle(Style.EMPTY.withColor(0xF2C97D))
                .append(applyDefaultColorIfUnset(mainList[0].second, 0xF2C97D))
            for (seq in font.split(headerComp, maxContentW)) {
                renderedSeqs.add(seq to 0xFFF2C97D.toInt())
            }
            for (seq in font.split(mainList[1].second, maxContentW)) {
                renderedSeqs.add(seq to 0xFFF5F2EC.toInt())
            }
        } else if (isCompactDialogueLayout) {
            for ((_, comp) in mainList.take(4)) {
                for (seq in font.split(comp, maxContentW)) {
                    renderedSeqs.add(seq to 0xFFF5F2EC.toInt())
                }
            }
        } else {
            val capped = mainList.take(8)
            for ((idx, pair) in capped.withIndex()) {
                val (src, comp) = pair
                val isTitleRow = src.primaryColorRgb != null && src.plainText.length <= 24
                val bullet = when {
                    idx == 0 && src.plainText.length <= 24 -> Component.literal("✦ ").withStyle(Style.EMPTY.withColor(0xF2C97D))
                    isTitleRow -> Component.literal("▪ ").withStyle(Style.EMPTY.withColor(src.primaryColorRgb!!))
                    else -> Component.literal("  ")
                }
                val rowComp = Component.empty().append(bullet).append(comp)
                for (seq in font.split(rowComp, maxContentW)) {
                    renderedSeqs.add(seq to 0xFFF5F2EC.toInt())
                }
            }
        }

        // Compact single muted footer line for action hints (e.g. "左键点击选择 · 滚轮浏览 · 右键返回")
        if (footerHints.isNotEmpty() && primaryDisplays.isNotEmpty()) {
            val footerComp = Component.empty()
            footerHints.take(3).forEachIndexed { i, (_, comp) ->
                if (i > 0) {
                    footerComp.append(Component.literal(" · ").withStyle(Style.EMPTY.withColor(0x64748B)))
                }
                footerComp.append(applyDefaultColorIfUnset(comp, 0x94A3B8))
            }
            for (seq in font.split(footerComp, maxContentW)) {
                renderedSeqs.add(seq to 0xFF94A3B8.toInt())
            }
        }

        if (renderedSeqs.isEmpty()) return null

        var maxLineW = 0
        for ((seq, _) in renderedSeqs) {
            val w = font.width(seq)
            if (w > maxLineW) maxLineW = w
        }
        val hintComp = if (interactiveHint) Component.literal("拖拽移动位置 · 点击调透明度/预设") else null
        if (hintComp != null) {
            maxLineW = maxOf(maxLineW, font.width(hintComp))
        }

        val padX = 8
        val padY = 5
        val lineStep = font.lineHeight + 2
        val hintH = if (hintComp != null) lineStep else 0
        // Keep dialogue cards aligned to a steady clean width (~228px) so the card never twitches horizontally!
        val minStableW = if (isCompactDialogueLayout && hasProseBody) minOf(228, screenWidth - 20) else 0
        val cardW = maxOf(maxLineW + padX * 2, minStableW).coerceAtMost(screenWidth - 16)
        val cardH = padY * 2 + renderedSeqs.size * lineStep + hintH - 2

        val (left, top) = if (cardDragging && cardDragPreviewLeft >= 0 && cardDragPreviewTop >= 0) {
            cardDragPreviewLeft.coerceIn(6, (screenWidth - cardW - 6).coerceAtLeast(6)) to
                cardDragPreviewTop.coerceIn(20, (screenHeight - cardH - 6).coerceAtLeast(20))
        } else if (prefs.hasCustomCompanionPosition) {
            val availW = (screenWidth - cardW - 12).coerceAtLeast(0)
            val availH = (screenHeight - cardH - 26).coerceAtLeast(0)
            (6 + (prefs.companionCustomX * availW).roundToInt()).coerceIn(6, (screenWidth - cardW - 6).coerceAtLeast(6)) to
                (20 + (prefs.companionCustomY * availH).roundToInt()).coerceIn(20, (screenHeight - cardH - 6).coerceAtLeast(20))
        } else {
            val dock = resolveStableDockMode(prefs.companionDock, sourceItems, activeOccupancy)
            computeCardPosition(dock, cardW, cardH, screenWidth, screenHeight)
        }

        val bgAlpha = (prefs.companionOpacity.coerceIn(0.35f, 0.95f) * 255f).roundToInt().coerceIn(80, 245)
        val borderAlpha = (bgAlpha + 20).coerceAtMost(245)
        val hoveredInFreeze = interactiveHint && (cardDragging || (mouseX in left..(left + cardW) && mouseY in top..(top + cardH)))
        val borderColor = if (hoveredInFreeze) {
            (0xEE shl 24) or 0x5CE1FF
        } else {
            (borderAlpha shl 24) or 0xC8A464
        }
        val bgColor = (bgAlpha shl 24) or 0x15121B
        val highlightBar = ((bgAlpha * 0.55f).roundToInt() shl 24) or 0xFFE2A8

        painter.fillRect(left - 1, top - 1, left + cardW + 1, top + cardH + 1, borderColor)
        painter.fillRect(left, top, left + cardW, top + cardH, bgColor)
        painter.fillRect(left, top, left + cardW, top + 1, highlightBar)

        var drawY = top + padY
        for ((seq, fallbackArgb) in renderedSeqs) {
            painter.drawSequence(font, seq, left + padX, drawY, fallbackArgb)
            drawY += lineStep
        }
        if (hintComp != null) {
            painter.drawText(font, hintComp, left + padX, drawY + 1, 0xFF7CE8FF.toInt())
        }

        return intArrayOf(left, top, left + cardW, top + cardH)
    }

    private fun applyDefaultColorIfUnset(comp: Component, rgb: Int): Component {
        return if (comp.style.color == null) {
            comp.copy().withStyle(comp.style.withColor(rgb))
        } else {
            comp
        }
    }

    /**
     * Resolves a rock-solid, zero-drift dock position strictly from the full source layout geometry
     * (NEVER from partial async translation count!) with per-episode hysteresis locking.
     */
    private fun resolveStableDockMode(
        configured: CompanionDockMode,
        sourceItems: List<StyledHudItem>,
        occ: SpatialOccupancy,
    ): CompanionDockMode {
        if (configured != CompanionDockMode.AUTO) return configured

        val primaryCount = sourceItems.count { !it.isShortActionHint }
        val hasProseBody = sourceItems.any { !it.isShortActionHint && it.plainText.length >= 26 }
        val desired = when {
            activeSurface == McComponentLayoutGuard.Surface.TITLE ||
                activeSurface == McComponentLayoutGuard.Surface.SUBTITLE -> CompanionDockMode.TOP_CENTER

            // Compact bottom/center dialogue or 1-2 block HUD -> anchor directly above bottom dialogue box!
            primaryCount <= 2 || (hasProseBody && primaryCount <= 3 && occ.centerWeight >= occ.leftWeight) -> {
                if (occ.rightWeight > occ.leftWeight * 2 && occ.centerWeight == 0) {
                    CompanionDockMode.TOP_LEFT
                } else if (occ.leftWeight > occ.rightWeight * 2 && occ.centerWeight == 0) {
                    CompanionDockMode.TOP_RIGHT
                } else {
                    CompanionDockMode.BOTTOM_CENTER
                }
            }

            // Multi-item full-screen HUD -> pick least occupied side cleanly
            occ.leftWeight > occ.rightWeight -> CompanionDockMode.TOP_RIGHT
            occ.rightWeight > occ.leftWeight -> CompanionDockMode.TOP_LEFT
            else -> CompanionDockMode.TOP_CENTER
        }

        val currentLocked = lockedAutoDock
        if (currentLocked == null) {
            lockedAutoDock = desired
            pendingDockCandidate = null
            return desired
        }
        if (desired == currentLocked) {
            pendingDockCandidate = null
            return currentLocked
        }

        // Hysteresis: require a sustained 500ms layout category shift before moving an active card!
        val now = System.currentTimeMillis()
        if (pendingDockCandidate != desired) {
            pendingDockCandidate = desired
            pendingDockSinceMs = now
            return currentLocked
        }
        if (now - pendingDockSinceMs >= 500L) {
            lockedAutoDock = desired
            pendingDockCandidate = null
            return desired
        }
        return currentLocked
    }

    private fun computeCardPosition(
        dock: CompanionDockMode,
        cardW: Int,
        cardH: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): Pair<Int, Int> {
        val margin = 8
        return when (dock) {
            CompanionDockMode.BOTTOM_CENTER, CompanionDockMode.AUTO -> {
                val left = ((screenWidth - cardW) / 2).coerceIn(margin, (screenWidth - cardW - margin).coerceAtLeast(margin))
                val bottomY = (screenHeight - 116).coerceAtLeast(cardH + 22)
                val top = (bottomY - cardH).coerceAtLeast(22)
                left to top
            }
            CompanionDockMode.TOP_CENTER -> {
                val left = ((screenWidth - cardW) / 2).coerceIn(margin, (screenWidth - cardW - margin).coerceAtLeast(margin))
                left to 24
            }
            CompanionDockMode.TOP_LEFT -> {
                margin to 24
            }
            CompanionDockMode.TOP_RIGHT -> {
                val left = (screenWidth - cardW - margin).coerceAtLeast(margin)
                left to 24
            }
        }
    }

    private fun pollOrEnqueueTranslations(
        snap: AdaptiveHudStreamDebouncer.StateSnapshot,
        sourceItems: List<StyledHudItem>,
        boundary: dev.vibetranslate.core.boundary.TranslationBoundary,
    ) {
        val boundaryChanged = lastBoundaryId != boundary.key.id
        if (boundaryChanged) {
            lastBoundaryId = boundary.key.id
            lastRequestedSignature = ""
            translatedByKey.clear()
        }

        var allHit = true
        for (item in sourceItems) {
            if (!translatedByKey.containsKey(item.cacheKey)) {
                allHit = false
                break
            }
        }
        if (allHit) return

        if (!snap.readyToTranslate) return
        val allowEnqueue = lastRequestedSignature != snap.signature
        if (allowEnqueue) {
            lastRequestedSignature = snap.signature
        }

        for (item in sourceItems) {
            if (translatedByKey.containsKey(item.cacheKey)) continue
            val astRoot = McComponentAstBridge.toAstNode(item.component)
            val res = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
                boundary = boundary,
                rootNode = astRoot,
                emptyStyle = Style.EMPTY,
                mergeStyle = McComponentAstBridge::mergeStyles,
                gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
                importance = if (item.plainText.length >= 28) TextImportance.HIGH_VALUE_LORE else TextImportance.STANDARD_UI,
                allowBoundaryProbing = true,
                priority = MicroBatchScheduler.PRIORITY_URGENT,
                onAstReady = if (allowEnqueue) { translatedAst ->
                    val built = McComponentAstBridge.fromAstNode(translatedAst)
                    if (built.string.isNotBlank()) {
                        translatedByKey[item.cacheKey] = built
                    }
                } else {
                    null
                },
            )
            if (res is TranslationCoordinator.SyncResolution.Hit) {
                val built = McComponentAstBridge.fromAstNode(res.translated)
                if (built.string.isNotBlank()) {
                    translatedByKey[item.cacheKey] = built
                }
            }
        }
    }

    private fun resolveDisplayItems(sourceItems: List<StyledHudItem>): List<Pair<StyledHudItem, Component>> {
        val out = ArrayList<Pair<StyledHudItem, Component>>(sourceItems.size)
        for (item in sourceItems) {
            val trans = translatedByKey[item.cacheKey]
            if (trans != null && trans.string.isNotBlank()) {
                out.add(item to trans)
            }
        }
        return out
    }

    private fun extractReadablePayload(
        surface: McComponentLayoutGuard.Surface,
        component: Component,
    ): ExtractedHudPayload? {
        val font = Minecraft.getInstance()?.font
        val rawEntries = ArrayList<RawHudEntry>()

        var cursorX = 0
        var lastFontId: String? = null
        var gapSinceLastText = 0
        var sawHardBoundarySinceLastText = false
        var sawWordSpaceSinceLastText = false

        component.visit(
            FormattedText.StyledContentConsumer<Unit> { effectiveStyle, rawSegment ->
                if (rawSegment.isEmpty()) return@StyledContentConsumer Optional.empty()
                val fontId = McComponentAstBridge.extractFontId(effectiveStyle)
                val profile = McResourcePackFontRegistry.getProfile(fontId)
                val segWidth = if (font != null) {
                    runCatching { font.width(Component.literal(rawSegment).withStyle(effectiveStyle)) }.getOrDefault(0)
                } else {
                    0
                }

                if (fontId != null && (FancyFontNormalizer.isSpacingOrOffsetFontId(fontId) || profile.isPureIconOrSpaceFont || profile.isInvisibleFont)) {
                    cursorX += segWidth
                    gapSinceLastText += segWidth
                    if (segWidth in 3..8 && !profile.isInvisibleFont) {
                        sawWordSpaceSinceLastText = true
                    }
                    if (abs(segWidth) > 10 || (profile.isPureIconOrSpaceFont && !profile.isInvisibleFont && profile.iconCodePoints.isNotEmpty() && segWidth >= 8)) {
                        sawHardBoundarySinceLastText = true
                    }
                    return@StyledContentConsumer Optional.empty()
                }

                McComponentAstBridge.forEachLegacyStyleSpan(rawSegment, effectiveStyle) { spanStyle, spanText ->
                    val displayStyle = stripCustomFontKeepingColors(spanStyle)
                    val spanW = if (font != null) {
                        runCatching { font.width(Component.literal(spanText).withStyle(spanStyle)) }.getOrDefault(0)
                    } else {
                        0
                    }

                    var emittedAnyPiece = false
                    forEachReadablePieceInSpan(spanText, profile) { pieceText, precededByHardBoundary, precededByWordSpace ->
                        emittedAnyPiece = true
                        val hardBreak = sawHardBoundarySinceLastText || precededByHardBoundary
                        val wordSpace = sawWordSpaceSinceLastText || precededByWordSpace
                        val canMergeWithPrev = rawEntries.isNotEmpty() &&
                            fontId == lastFontId &&
                            !hardBreak &&
                            abs(gapSinceLastText) <= 10

                        if (canMergeWithPrev) {
                            val prev = rawEntries.last()
                            val prevLastSpan = prev.spans.last()
                            val joiner = if (wordSpace && !prevLastSpan.text.endsWith(' ') && !pieceText.startsWith(' ')) " " else ""
                            if (prevLastSpan.style == displayStyle) {
                                prevLastSpan.text += joiner + pieceText
                            } else {
                                if (joiner.isNotEmpty()) prevLastSpan.text += joiner
                                prev.spans.add(StyledSpan(pieceText, displayStyle))
                            }
                            prev.xEndPx = cursorX + spanW
                        } else {
                            rawEntries.add(
                                RawHudEntry(
                                    spans = mutableListOf(StyledSpan(pieceText, displayStyle)),
                                    fontId = fontId,
                                    ascent = profile.minTextAscent,
                                    xStartPx = cursorX,
                                    xEndPx = cursorX + spanW,
                                    orderIndex = rawEntries.size,
                                ),
                            )
                        }
                        lastFontId = fontId
                        gapSinceLastText = 0
                        sawHardBoundarySinceLastText = false
                        sawWordSpaceSinceLastText = false
                    }

                    if (!emittedAnyPiece) {
                        if (spanText.any { it == ' ' || it == '\t' }) {
                            sawWordSpaceSinceLastText = true
                            if (spanText.contains("   ")) sawHardBoundarySinceLastText = true
                        }
                        if (spanText.any { it.code < 0x20 } || abs(spanW) > 10) {
                            sawHardBoundarySinceLastText = true
                        }
                        gapSinceLastText += spanW
                    }
                    cursorX += spanW
                }
                Optional.empty()
            },
            Style.EMPTY,
        )

        if (rawEntries.isEmpty()) return null

        val totalWidthPx = if (font != null) {
            runCatching { font.width(component) }.getOrDefault(cursorX)
        } else {
            cursorX
        }
        val centerOriginPx = totalWidthPx / 2

        val filtered = ArrayList<RawHudEntry>()
        val seenLower = HashSet<String>()
        var leftW = 0
        var centerW = 0
        var rightW = 0

        for (entry in rawEntries) {
            val normalizedSpans = normalizeEntrySpans(entry.spans)
            val clean = normalizedSpans.joinToString("") { it.text }.trim()
            if (clean.length < 2) continue
            if (!FancyFontNormalizer.containsTranslatableLetter(clean)) continue
            if (shortServerOrVersionRegex.matches(clean)) continue
            val guardDecision = ClientSessionRuntime.guard.inspect(clean)
            if (guardDecision !is DoNotTranslateGuard.GuardDecision.Proceed) continue
            if (!seenLower.add(clean.lowercase())) continue

            filtered.add(entry.copy(spans = normalizedSpans))
            val relX = entry.xCenterPx - centerOriginPx
            when {
                relX < -32 -> leftW++
                relX > 32 -> rightW++
                else -> centerW++
            }
        }
        if (filtered.isEmpty()) return null

        // Visual top-to-bottom ordering by real font ascent when custom Y offsets exist
        val ordered = if (filtered.size >= 2 && filtered.count { it.ascent != null } >= 2) {
            filtered.sortedWith(
                compareByDescending<RawHudEntry> { it.ascent ?: Int.MIN_VALUE }
                    .thenBy { it.xStartPx }
                    .thenBy { it.orderIndex },
            )
        } else {
            filtered
        }

        // Partition into style-homogeneous wrapped prose clusters ONLY (never merge colored titles into descriptions!)
        val finalItems = ArrayList<StyledHudItem>(ordered.size)
        var clusterStart = 0
        while (clusterStart < ordered.size) {
            var clusterEnd = clusterStart
            while (clusterEnd + 1 < ordered.size &&
                isVerticallyStackedProseContinuation(ordered[clusterEnd], ordered[clusterEnd + 1])
            ) {
                clusterEnd++
            }
            if (clusterEnd == clusterStart) {
                finalItems.add(toStyledHudItem(ordered[clusterStart], centerOriginPx))
            } else {
                val cluster = ordered.subList(clusterStart, clusterEnd + 1)
                val groups = MultiLineCohesionPlanner.planGroups(cluster.map { it.plainText }, maxGroupLines = 4)
                for (g in groups) {
                    val mergedSpans = ArrayList<StyledSpan>()
                    for (offset in 0 until g.lineCount) {
                        val lineEntry = cluster[g.startIndex + offset]
                        if (offset > 0 && mergedSpans.isNotEmpty() && !mergedSpans.last().text.endsWith(' ')) {
                            mergedSpans.last().text += " "
                        }
                        for (sp in lineEntry.spans) {
                            if (mergedSpans.isNotEmpty() && mergedSpans.last().style == sp.style) {
                                mergedSpans.last().text += sp.text
                            } else {
                                mergedSpans.add(StyledSpan(sp.text, sp.style))
                            }
                        }
                    }
                    val mergedEntry = cluster[g.startIndex].copy(spans = normalizeEntrySpans(mergedSpans))
                    finalItems.add(toStyledHudItem(mergedEntry, centerOriginPx))
                }
            }
            clusterStart = clusterEnd + 1
        }

        if (finalItems.isEmpty()) return null

        return ExtractedHudPayload(
            surface = surface,
            items = finalItems,
            occupancy = SpatialOccupancy(leftW, centerW, rightW),
        )
    }

    private fun toStyledHudItem(entry: RawHudEntry, centerOriginPx: Int): StyledHudItem {
        val comp: MutableComponent = Component.empty()
        val sigBuilder = StringBuilder()
        for (sp in entry.spans) {
            if (sp.text.isEmpty()) continue
            comp.append(Component.literal(sp.text).withStyle(sp.style))
            sigBuilder.append(sp.style.color?.value ?: -1).append(':')
                .append(if (sp.style.isBold) 'B' else 'n').append('|')
                .append(sp.text).append('\u001F')
        }
        val plain = entry.plainText.trim()
        val relCenterX = entry.xCenterPx - centerOriginPx
        val lower = plain.lowercase()
        val isShortActionHint = plain.length <= 28 && (
            lower.startsWith("to ") ||
                lower.startsWith("left-click") ||
                lower.startsWith("right-click") ||
                lower.startsWith("scroll ") ||
                lower.startsWith("press ") ||
                lower.startsWith("hold ")
            )
        return StyledHudItem(
            cacheKey = sigBuilder.toString(),
            plainText = plain,
            component = comp,
            primaryColorRgb = entry.primaryColorRgb,
            primaryBold = entry.primaryBold,
            relCenterX = relCenterX,
            isShortActionHint = isShortActionHint,
        )
    }

    /**
     * Only merges vertically adjacent HUD entries when they are genuinely wrapped lines of the SAME
     * prose paragraph (same column X, single-line ascent step, SAME color & bold style, and upper line
     * has real prose length — NEVER merging a yellow/bold title into its white description!).
     */
    private fun isVerticallyStackedProseContinuation(upper: RawHudEntry, lower: RawHudEntry): Boolean {
        if (abs(upper.xStartPx - lower.xStartPx) > 28) return false
        if (upper.primaryColorRgb != lower.primaryColorRgb || upper.primaryBold != lower.primaryBold) return false
        if (upper.plainText.trim().length < 22) return false
        val ua = upper.ascent
        val la = lower.ascent
        if (ua != null && la != null) {
            val step = ua - la
            return step in 6..18
        }
        return upper.fontId == lower.fontId
    }

    /**
     * Splits a single styled text span around hard widget boundaries (`\n`, `< 0x20` shader markers,
     * non-space PUA icons like mouse/key sprites, and `>= 3` consecutive spaces), while transparently
     * skipping negative-space kerning characters without splitting words!
     */
    private fun forEachReadablePieceInSpan(
        input: String,
        profile: dev.vibetranslate.core.pipeline.ResourcePackFontAnalyzer.ParsedFontProfile,
        consumer: (piece: String, precededByHardBoundary: Boolean, precededByWordSpace: Boolean) -> Unit,
    ) {
        val buf = StringBuilder(input.length)
        var pendingHardBoundary = false
        var pendingWordSpace = false
        var consecutiveSpaces = 0
        var i = 0

        fun flushBuf() {
            if (buf.isNotEmpty() && buf.any { !it.isWhitespace() }) {
                consumer(buf.toString(), pendingHardBoundary, pendingWordSpace)
                pendingHardBoundary = false
                pendingWordSpace = false
            }
            buf.setLength(0)
        }

        while (i < input.length) {
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            i += charCount

            when {
                cp == '\n'.code || cp == '\r'.code || cp < 0x20 -> {
                    flushBuf()
                    pendingHardBoundary = true
                    consecutiveSpaces = 0
                }
                FancyFontNormalizer.isNegativeSpaceControl(cp) -> {
                    // Kerning/offset space glyph: check advance magnitude if known
                    val adv = profile.spaceAdvanceOf(cp)
                    if (adv != null && abs(adv) > 10) {
                        flushBuf()
                        pendingHardBoundary = true
                    } else if (adv != null && adv in 3..8) {
                        if (buf.isNotEmpty()) buf.append(' ') else pendingWordSpace = true
                    }
                    consecutiveSpaces = 0
                }
                profile.isSpaceCodePoint(cp) -> {
                    val adv = profile.spaceAdvanceOf(cp) ?: 0
                    if (abs(adv) > 10) {
                        flushBuf()
                        pendingHardBoundary = true
                    } else if (adv in 3..8) {
                        if (buf.isNotEmpty()) buf.append(' ') else pendingWordSpace = true
                    }
                    consecutiveSpaces = 0
                }
                FancyFontNormalizer.isCustomTexturePua(cp) || profile.isProtectedCodePoint(cp) -> {
                    // Non-space PUA icon (e.g. mouse icon \uE000 / \uE001 / \uE002) marks a separate UI item!
                    flushBuf()
                    pendingHardBoundary = true
                    consecutiveSpaces = 0
                }
                cp == ' '.code || cp == '\t'.code -> {
                    consecutiveSpaces++
                    if (consecutiveSpaces >= 3) {
                        // Wide multi-space column gap (e.g. "Left-Click to play          Right-Click") -> split!
                        flushBuf()
                        pendingHardBoundary = true
                    } else if (buf.isNotEmpty()) {
                        buf.append(' ')
                    } else {
                        pendingWordSpace = true
                    }
                }
                else -> {
                    consecutiveSpaces = 0
                    buf.appendCodePoint(cp)
                }
            }
        }
        flushBuf()
    }

    private fun stripCustomFontKeepingColors(style: Style): Style {
        //? if >=1.21.11 {
        return style.withFont(FontDescription.DEFAULT)
        //?} else {
        /*return style.withFont(Style.DEFAULT_FONT)
        *///?}
    }

    private fun normalizeEntrySpans(rawSpans: List<StyledSpan>): MutableList<StyledSpan> {
        val out = ArrayList<StyledSpan>(rawSpans.size)
        var lastWasSpace = true // trim leading spaces
        for (sp in rawSpans) {
            val sb = StringBuilder(sp.text.length)
            for (ch in sp.text) {
                if (ch.isWhitespace()) {
                    if (!lastWasSpace) {
                        sb.append(' ')
                        lastWasSpace = true
                    }
                } else {
                    sb.append(ch)
                    lastWasSpace = false
                }
            }
            if (sb.isNotEmpty()) {
                out.add(StyledSpan(sb.toString(), sp.style))
            }
        }
        // Trim trailing space on last span
        while (out.isNotEmpty()) {
            val last = out.last()
            val trimmed = last.text.trimEnd()
            if (trimmed.isEmpty()) {
                out.removeAt(out.lastIndex)
            } else {
                last.text = trimmed
                break
            }
        }
        return out
    }

    private fun drawBorder(painter: CompanionPainter, x1: Int, y1: Int, x2: Int, y2: Int, argb: Int) {
        painter.fillRect(x1, y1, x2, y1 + 1, argb)
        painter.fillRect(x1, y2 - 1, x2, y2, argb)
        painter.fillRect(x1, y1, x1 + 1, y2, argb)
        painter.fillRect(x2 - 1, y1, x2, y2, argb)
    }
}
