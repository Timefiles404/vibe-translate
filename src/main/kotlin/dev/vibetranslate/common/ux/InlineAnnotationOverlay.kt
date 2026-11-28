package dev.vibetranslate.common.ux

import com.mojang.blaze3d.platform.InputConstants
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.hook.InboundChatHook
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.glossary.AnnotationKind
import dev.vibetranslate.core.glossary.ResolvedTerm
import dev.vibetranslate.core.glossary.VoteDirection
import dev.vibetranslate.core.ux.HighlightSource
import dev.vibetranslate.core.ux.HighlightedSpan
import dev.vibetranslate.core.ux.TermHighlightScanner
import dev.vibetranslate.core.ux.WordBoundarySnapper
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.network.chat.Component
import net.minecraft.util.FormattedCharSequence
import net.minecraft.world.item.ItemStack
//? if >=1.21.1 {
import net.minecraft.core.component.DataComponents
//?}

/**
 * In-Place Alt-Inspect, Smart Word-Boundary Drag Selection & Crowdsourced Annotation Overlay.
 *
 * Works seamlessly across both **ChatScreen** and **AbstractContainerScreen (Frozen Tooltip)**:
 * 1. Hold `Alt` -> shows sleek 1px glowing outline borders around every annotated, community,
 *    or built-in slang/glossary term on screen (0ms local lookup, zero blocking).
 * 2. Hover or click any highlighted term -> sleek floating inspection card displaying active
 *    translations, vote scores, and clickable `👍` / `👎` / `🗑` / `＋ 补充译法` actions.
 * 3. Hold `Alt` + Left-Click Drag across any chat line or frozen tooltip line -> smart
 *    word-boundary snapping hugs complete words/phrases with a smooth glowing cyan border;
 *    releasing the mouse pops open an inline translucent input box right beside the selection.
 * 4. Pressing `Enter` saves immediately to the current boundary's `crowdsourced_glossary.json`,
 *    invalidates matching L1/L2 cache entries, and refreshes translations on the spot!
 *
 * Zero GLFW constants — uses Minecraft `InputConstants` & `PlatformInputBridge` for full 1.20.1–26.3 support.
 */
object InlineAnnotationOverlay {

    interface OverlayPainter {
        fun fillRect(x1: Int, y1: Int, x2: Int, y2: Int, argb: Int)
        fun drawText(font: Font, text: Component, x: Int, y: Int, argb: Int)
    }

    /**
     * External frozen text line submitted by [HudAltInspectScreen] (Scoreboard, BossBar, ActionBar,
     * Title/Subtitle, Held-Item Name, HUD Chat, and 3D-projected Holograms/Nametags).
     */
    data class FrozenHudLineSpec(
        val component: Component?,
        val formattedSeq: FormattedCharSequence?,
        val x: Int,
        val y: Int,
        val height: Int = 10,
        val scale: Double = 1.0,
        val drawPillBackdrop: Boolean = true,
        val drawText: Boolean = true,
    )

    /**
     * Projected 2D screen coordinates of a 3D plane quadrilateral (TL, TR, BR, BL).
     */
    data class Quad2D(
        val x0: Float,
        val y0: Float,
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val x3: Float,
        val y3: Float,
    ) {
        fun interpolate(u: Float, v: Float): Pair<Float, Float> {
            val topX = x0 + (x1 - x0) * u
            val topY = y0 + (y1 - y0) * u
            val botX = x3 + (x2 - x3) * u
            val botY = y3 + (y2 - y3) * u
            return (topX + (botX - topX) * v) to (topY + (botY - topY) * v)
        }

        fun subQuad(u1: Float, u2: Float): Quad2D {
            val (tlX, tlY) = interpolate(u1, 0f)
            val (trX, trY) = interpolate(u2, 0f)
            val (brX, brY) = interpolate(u2, 1f)
            val (blX, blY) = interpolate(u1, 1f)
            return Quad2D(tlX, tlY, trX, trY, brX, brY, blX, blY)
        }

        fun center(): Pair<Int, Int> {
            return ((x0 + x1 + x2 + x3) * 0.25f).roundToInt() to ((y0 + y1 + y2 + y3) * 0.25f).roundToInt()
        }

        fun boundingBox(): IntArray {
            val minX = minOf(x0, x1, x2, x3).toInt()
            val maxX = maxOf(x0, x1, x2, x3).toInt()
            val minY = minOf(y0, y1, y2, y3).toInt()
            val maxY = maxOf(y0, y1, y2, y3).toInt()
            return intArrayOf(minX, minY, maxX, maxY)
        }
    }

    /**
     * True 3D perspective-projected text line overlaid directly onto an in-world Sign or Hologram
     * without redrawing flat duplicate text boxes.
     */
    data class Perspective3dLineSpec(
        val component: Component,
        val quad: Quad2D,
    )

    private data class RenderedTextLine(
        val plainText: String,
        val displayComponent: Component?,
        val charLeftX: FloatArray,
        val charRightX: FloatArray,
        val minVisualX: Float,
        val maxVisualX: Float,
        val x: Int,
        val y: Int,
        val height: Int,
        val scale: Double,
        val highlights: List<HighlightedSpan>,
        val perspectiveQuad: Quad2D? = null,
    )

    private data class StyledLineMetrics(
        val plainText: String,
        val charLeftX: FloatArray,
        val charRightX: FloatArray,
        val minVisualX: Float,
        val maxVisualX: Float,
    )

    private data class DragSelectionState(
        val lineIndex: Int,
        val anchorCharIndex: Int,
        val currentCharIndex: Int,
        val snapped: WordBoundarySnapper.SnappedRange?,
    )

    private data class InlineInputPopoverState(
        val term: String,
        val anchorX: Int,
        val anchorY: Int,
        var inputText: String = "",
        var kind: AnnotationKind = AnnotationKind.TERM_TRANSLATION,
        var errorHint: String? = null,
    )

    private data class PinnedInspectCardState(
        val span: HighlightedSpan,
        val anchorX: Int,
        val anchorY: Int,
    )

    private sealed interface CardButtonAction {
        data class Vote(val term: String, val candidateId: String, val dir: VoteDirection) : CardButtonAction
        data class RemoveOrHide(val term: String, val candidateId: String) : CardButtonAction
        data class OpenAddInput(val term: String, val anchorX: Int, val anchorY: Int) : CardButtonAction
        data object CyclePopoverKind : CardButtonAction
        data object SubmitPopover : CardButtonAction
        data object ClosePopover : CardButtonAction
        data object ToggleEphemeralDrawer : CardButtonAction
    }

    private data class ClickableRect(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val action: CardButtonAction,
    )

    private data class FrozenTooltipSnapshot(
        val lines: List<Component>,
        val boxX: Int,
        val boxY: Int,
        val boxW: Int,
        val boxH: Int,
    )

    private var activeSurfaceLines: List<RenderedTextLine> = emptyList()
    private var dragState: DragSelectionState? = null
    private var pendingNoAltDrag: Pair<Int, Int>? = null // (lineIdx, charIdx) for direct non-Alt drag in DEFAULT_ORIGINAL mode
    private var popover: InlineInputPopoverState? = null
    private var pinnedCard: PinnedInspectCardState? = null
    private var clickableRects: List<ClickableRect> = emptyList()
    private var activeCardBounds: IntArray? = null // [x1, y1, x2, y2]
    private var activePopoverBounds: IntArray? = null // [x1, y1, x2, y2]

    private var containerPrevAltDown: Boolean = false
    private var containerAltPressStartMs: Long = 0L
    private var containerLastShortAltTapMs: Long = 0L
    private var containerDoubleAltFrozen: Boolean = false

    private const val FROZEN_TOOLTIP_HEADER = "ALT 锁定 · 拖选词条标注 / 点击高亮词查看"

    private var frozenTooltip: FrozenTooltipSnapshot? = null
    private var lastPreAltTooltipLines: List<Component> = emptyList()
    private var lastPreAltStackRef: ItemStack? = null
    private var lastPreAltAnchorX: Int = 0
    private var lastPreAltAnchorY: Int = 0
    private var lastPreAltTimestampMs: Long = 0L

    private var ephemeralDrawerOpen: Boolean = false
    private var ephemeralDrawerToggleRect: IntArray? = null

    private var cached3dSpecsRef: List<Perspective3dLineSpec>? = null
    private var cached3dCrowdVersion: Long = -1L
    private var cached3dTargetLang: String = ""
    private var cached3dBuiltLines: List<RenderedTextLine> = emptyList()

    private var statusToastText: String? = null
    private var statusToastExpireMs: Long = 0L

    /**
     * Keeps Alt original-text peek active while the user is typing in the inline popover
     * or interacting with a pinned term card, even after they release the Alt key.
     */
    fun isKeepOriginalPeekActive(): Boolean {
        return popover != null || pinnedCard != null || dragState != null
    }

    fun isPopoverOpen(): Boolean = popover != null

    fun isFrozenTooltipActive(): Boolean = frozenTooltip != null

    fun onScreenClosed() {
        activeSurfaceLines = emptyList()
        dragState = null
        pendingNoAltDrag = null
        popover = null
        pinnedCard = null
        clickableRects = emptyList()
        activeCardBounds = null
        activePopoverBounds = null
        frozenTooltip = null
        lastPreAltTooltipLines = emptyList()
        lastPreAltStackRef = null
        containerPrevAltDown = false
        containerDoubleAltFrozen = false
        ephemeralDrawerOpen = false
        ephemeralDrawerToggleRect = null
        cached3dSpecsRef = null
        cached3dBuiltLines = emptyList()
    }

    // -------------------------------------------------------------------------
    // Container Screen Frozen Tooltip Capture & Lifecycle
    // -------------------------------------------------------------------------

    /**
     * Called at `AbstractContainerScreen#extractTooltip` / `renderTooltip` HEAD.
     *
     * Protects against NBT/Component viewer mods (which hijack `Alt` to replace tooltips with
     * `minecraft:attribute_modifiers` dumps) by caching the clean pre-Alt raw tooltip per `ItemStack`,
     * and falling back to vanilla `hoverName` + `DataComponents.LORE` if a debug dump is detected.
     */
    fun onContainerTooltipFrame(
        hoveredStack: ItemStack?,
        rawLines: List<Component>?,
        mouseX: Int,
        mouseY: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): Boolean {
        val altDown = PlatformInputBridge.isAltDown()
        val font = Minecraft.getInstance()?.font ?: return false
        val now = System.currentTimeMillis()
        val isAltPeekTranslationMode =
            ClientSessionRuntime.uxPreferences.altDisplayMode == dev.vibetranslate.core.ux.AltDisplayMode.DEFAULT_ORIGINAL_ALT_TRANSLATED

        // Track Double-Tap Alt inside ContainerScreen so DEFAULT_ORIGINAL_ALT_TRANSLATED mode can freeze
        // tooltips for drag-annotation on Double-Tap Alt while Single-Hold Alt peeks the translated tooltip cleanly!
        if (altDown && !containerPrevAltDown) {
            containerAltPressStartMs = now
            containerDoubleAltFrozen = (now - containerLastShortAltTapMs) in 1L..420L
        } else if (!altDown && containerPrevAltDown) {
            val held = now - containerAltPressStartMs
            if (!containerDoubleAltFrozen && held in 1L..320L) {
                containerLastShortAltTapMs = now
            } else {
                containerLastShortAltTapMs = 0L
            }
            containerDoubleAltFrozen = false
        }
        containerPrevAltDown = altDown

        // Capture clean pre-Alt tooltip BEFORE any third-party NBT/Component mod intercepts Alt!
        if (!altDown && !rawLines.isNullOrEmpty() && !looksLikeComponentOrNbtDump(rawLines)) {
            lastPreAltTooltipLines = ArrayList(rawLines)
            lastPreAltStackRef = hoveredStack
            lastPreAltAnchorX = mouseX
            lastPreAltAnchorY = mouseY
            lastPreAltTimestampMs = now
        }

        val altWantsFreeze = if (isAltPeekTranslationMode) containerDoubleAltFrozen else altDown
        val shouldStayFrozen = altWantsFreeze || popover != null || pinnedCard != null || dragState != null
        if (!shouldStayFrozen) {
            frozenTooltip = null
            return false
        }

        if (frozenTooltip == null) {
            val preAltMatches = lastPreAltTooltipLines.isNotEmpty() &&
                (
                    (hoveredStack != null && lastPreAltStackRef === hoveredStack) ||
                        (now - lastPreAltTimestampMs <= 800L)
                    )

            val cleanLines: List<Component> = when {
                preAltMatches -> lastPreAltTooltipLines
                !rawLines.isNullOrEmpty() && !looksLikeComponentOrNbtDump(rawLines) -> rawLines
                hoveredStack != null && !hoveredStack.isEmpty -> extractCleanVanillaItemLines(hoveredStack)
                lastPreAltTooltipLines.isNotEmpty() -> lastPreAltTooltipLines
                else -> return false
            }
            if (cleanLines.isEmpty()) return false

            val ax = if (preAltMatches) lastPreAltAnchorX else mouseX
            val ay = if (preAltMatches) lastPreAltAnchorY else mouseY
            frozenTooltip = computeFrozenTooltipBox(cleanLines, ax, ay, screenWidth, screenHeight, font)
        }

        return frozenTooltip != null
    }

    private fun looksLikeComponentOrNbtDump(lines: List<Component>): Boolean {
        if (lines.size < 2) return false
        var componentKeyLines = 0
        for (line in lines) {
            val s = line.string.trim()
            if (s.startsWith("组件 (") || s.startsWith("Components (") || s.startsWith("NBT:")) {
                return true
            }
            if (s.startsWith("minecraft:") && !s.contains(' ')) {
                componentKeyLines++
                if (componentKeyLines >= 2) return true
            }
        }
        return false
    }

    private fun extractCleanVanillaItemLines(stack: ItemStack): List<Component> {
        val out = ArrayList<Component>()
        out.add(stack.hoverName)
        //? if >=1.21.1 {
        val lore = stack.get(DataComponents.LORE)
        if (lore != null) {
            out.addAll(lore.lines())
        }
        //?}
        return out
    }

    private fun computeFrozenTooltipBox(
        lines: List<Component>,
        anchorX: Int,
        anchorY: Int,
        screenWidth: Int,
        screenHeight: Int,
        font: Font,
    ): FrozenTooltipSnapshot {
        var maxLineW = font.width(FROZEN_TOOLTIP_HEADER) + 2
        for (line in lines) {
            val w = font.width(line)
            if (w > maxLineW) maxLineW = w
        }
        val boxW = maxLineW + 14
        val headerH = 12
        val lineH = 10
        val boxH = headerH + lines.size * lineH + 8

        var bx = anchorX + 12
        if (bx + boxW > screenWidth - 6) {
            bx = (anchorX - 12 - boxW).coerceAtLeast(6)
        }
        var by = (anchorY - 12).coerceAtLeast(6)
        if (by + boxH > screenHeight - 6) {
            by = (screenHeight - boxH - 6).coerceAtLeast(6)
        }

        return FrozenTooltipSnapshot(
            lines = ArrayList(lines),
            boxX = bx,
            boxY = by,
            boxW = boxW,
            boxH = boxH,
        )
    }

    /**
     * Renders the frozen tooltip card, term highlight outlines, active drag selection border,
     * hover/pinned inspect card, and inline annotation input popover on `AbstractContainerScreen`.
     */
    fun renderContainerOverlay(
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
        painter: OverlayPainter,
    ) {
        val altDown = PlatformInputBridge.isAltDown()
        val isAltPeekTranslationMode =
            ClientSessionRuntime.uxPreferences.altDisplayMode == dev.vibetranslate.core.ux.AltDisplayMode.DEFAULT_ORIGINAL_ALT_TRANSLATED
        val allowFrozenRender = if (isAltPeekTranslationMode) containerDoubleAltFrozen else altDown
        if (!allowFrozenRender && !isKeepOriginalPeekActive()) {
            frozenTooltip = null
            activeSurfaceLines = emptyList()
            clickableRects = emptyList()
            renderToastIfActive(painter, screenWidth, screenHeight)
            return
        }

        val frozen = frozenTooltip ?: run {
            renderToastIfActive(painter, screenWidth, screenHeight)
            return
        }
        val mc = Minecraft.getInstance() ?: return
        val font = mc.font ?: return
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val targetLang = ClientSessionRuntime.profiler.preferredLanguage()

        // 1. Render crisp dark translucent frozen tooltip card with subtle cyan locked border
        val bx = frozen.boxX
        val by = frozen.boxY
        val bw = frozen.boxW
        val bh = frozen.boxH
        painter.fillRect(bx, by, bx + bw, by + bh, 0xF2120E1D.toInt())
        drawBorderOnly(painter, bx, by, bx + bw, by + bh, 0xCC38E8C6.toInt())
        painter.fillRect(bx + 1, by + 1, bx + bw - 1, by + 12, 0x441B3A4B)
        painter.drawText(
            font,
            Component.literal("ALT 锁定 · 拖选词条标注 / 点击高亮词查看").withStyle(ChatFormatting.AQUA),
            bx + 5,
            by + 2,
            0xFF7CE8FF.toInt(),
        )

        // 2. Build interactive lines with exact styled glyph advances (respects negative spaces, custom fonts & bold)
        val rendered = ArrayList<RenderedTextLine>(frozen.lines.size)
        var curY = by + 15
        for (lineComp in frozen.lines) {
            val metrics = measureStyledLine(lineComp.visualOrderText, font)
            val spans = TermHighlightScanner.scanLine(metrics.plainText, boundary.crowdsourced, targetLang)
            val rLine = RenderedTextLine(
                plainText = metrics.plainText,
                displayComponent = lineComp,
                charLeftX = metrics.charLeftX,
                charRightX = metrics.charRightX,
                minVisualX = metrics.minVisualX,
                maxVisualX = metrics.maxVisualX,
                x = bx + 6,
                y = curY,
                height = 10,
                scale = 1.0,
                highlights = spans,
            )
            rendered.add(rLine)

            // Draw highlight borders BEFORE text so glyphs remain 100% razor-sharp!
            drawLineHighlightOutlines(painter, rLine, mouseX, mouseY)
            painter.drawText(font, lineComp, bx + 6, curY, 0xFFFFFFFF.toInt())
            curY += 10
        }
        activeSurfaceLines = rendered

        // 3. Draw active drag selection outline + hover/pinned inspect card + inline input popover
        renderSharedInteractiveLayers(painter, font, screenWidth, screenHeight, mouseX, mouseY)
        renderToastIfActive(painter, screenWidth, screenHeight)
    }

    // -------------------------------------------------------------------------
    // ChatScreen Alt-Inspect & Drag-Select Rendering
    // -------------------------------------------------------------------------

    fun renderChatOverlay(
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
        painter: OverlayPainter,
    ) {
        val altDown = PlatformInputBridge.isAltDown()
        val mc = Minecraft.getInstance() ?: return
        val font = mc.font ?: return
        val ephemeralEntries = WorldAndHudTranslationHook.snapshotRecentEphemeralEntries(maxItems = 10)

        // Subtle clickable pill at top-right of ChatScreen for annotating ephemeral Titles, Subtitles, BossBars, ActionBars & Scoreboard
        ephemeralDrawerToggleRect = null
        if (ephemeralEntries.isNotEmpty()) {
            val pillLabel = if (ephemeralDrawerOpen) {
                "✦ 收起近期标题/HUD"
            } else {
                "✦ 标注近期标题/HUD (${ephemeralEntries.size})"
            }
            val pillComp = Component.literal(pillLabel).withStyle(ChatFormatting.AQUA)
            val pw = font.width(pillComp) + 10
            val px2 = screenWidth - 6
            val px1 = (px2 - pw).coerceAtLeast(6)
            val py1 = 6
            val py2 = 18
            val hovered = mouseX in px1..px2 && mouseY in py1..py2
            painter.fillRect(px1, py1, px2, py2, if (hovered || ephemeralDrawerOpen) 0xE6152942.toInt() else 0xC80F172A.toInt())
            drawBorderOnly(painter, px1, py1, px2, py2, if (hovered || ephemeralDrawerOpen) 0xEE5CE1FF.toInt() else 0x8838E8C6.toInt())
            painter.drawText(font, pillComp, px1 + 5, py1 + 2, 0xFF8BE9FD.toInt())
            ephemeralDrawerToggleRect = intArrayOf(px1, py1, px2, py2)
        } else {
            ephemeralDrawerOpen = false
        }

        val originalAnnotationActive = ClientSessionRuntime.isOriginalAnnotationActive(altDown)
        if (!originalAnnotationActive && !isKeepOriginalPeekActive() && !ephemeralDrawerOpen) {
            activeSurfaceLines = emptyList()
            clickableRects = emptyList()
            renderToastIfActive(painter, screenWidth, screenHeight)
            return
        }

        val chatBridge = InboundChatHook.resolveChatBridge(mc)
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val targetLang = ClientSessionRuntime.profiler.preferredLanguage()
        val builtLines = ArrayList<RenderedTextLine>()

        // 1. Visible Chat lines (active when holding Alt in default mode, OR directly without Alt in DEFAULT_ORIGINAL mode!)
        if ((originalAnnotationActive || isKeepOriginalPeekActive()) && chatBridge != null) {
            val trimmed = chatBridge.`vibetranslate$getTrimmedMessages`()
            val scrollPos = chatBridge.`vibetranslate$getChatScrollbarPos`().coerceAtLeast(0)
            val scale = chatBridge.`vibetranslate$getChatScale`().coerceIn(0.1, 1.0)
            val lineHeight = chatBridge.`vibetranslate$getChatLineHeight`().coerceAtLeast(8)
            val linesPerPage = chatBridge.`vibetranslate$getChatLinesPerPage`().coerceIn(1, 32)
            val baseY = screenHeight - 40
            val leftX = 4

            val visibleCount = minOf(linesPerPage, (trimmed.size - scrollPos).coerceAtLeast(0))
            for (i in 0 until visibleCount) {
                val msgLine = trimmed[i + scrollPos]
                val metrics = measureStyledLine(msgLine.content(), font)
                if (metrics.plainText.isBlank()) continue
                val yTop = (baseY - (i + 1) * lineHeight * scale).toInt()
                val yBot = (baseY - i * lineHeight * scale).toInt()
                val spans = TermHighlightScanner.scanLine(metrics.plainText, boundary.crowdsourced, targetLang)
                val rLine = RenderedTextLine(
                    plainText = metrics.plainText,
                    displayComponent = null,
                    charLeftX = metrics.charLeftX,
                    charRightX = metrics.charRightX,
                    minVisualX = metrics.minVisualX,
                    maxVisualX = metrics.maxVisualX,
                    x = leftX,
                    y = yTop,
                    height = (yBot - yTop).coerceAtLeast(8),
                    scale = scale,
                    highlights = spans,
                )
                builtLines.add(rLine)
                drawLineHighlightOutlines(painter, rLine, mouseX, mouseY)
            }

            // Show hint pill only when holding Alt (keep DEFAULT_ORIGINAL mode clutter-free during normal chatting!)
            if (altDown) {
                val hintText = Component.literal("ALT 划词标注中 · 拖拽框选词语 / 点击高亮词查看投票").withStyle(ChatFormatting.AQUA)
                val hintW = font.width(hintText) + 10
                val hintY = (baseY - (visibleCount.coerceAtLeast(1) * lineHeight * scale).toInt() - 16).coerceAtLeast(6)
                painter.fillRect(leftX, hintY, leftX + hintW, hintY + 12, 0xCC111827.toInt())
                drawBorderOnly(painter, leftX, hintY, leftX + hintW, hintY + 12, 0x9938E8C6.toInt())
                painter.drawText(font, hintText, leftX + 5, hintY + 2, 0xFF8BE9FD.toInt())
            }
        }

        // 2. Recent Ephemeral HUD / Title / Subtitle / BossBar / ActionBar / Scoreboard Mini-Drawer (top-right)
        if (ephemeralDrawerOpen && ephemeralEntries.isNotEmpty()) {
            val drawerW = 236
            val drawerH = 18 + ephemeralEntries.size * 12 + 6
            val dx = (screenWidth - drawerW - 6).coerceAtLeast(6)
            val dy = 22
            painter.fillRect(dx, dy, dx + drawerW, dy + drawerH, 0xEB0E1525.toInt())
            drawBorderOnly(painter, dx, dy, dx + drawerW, dy + drawerH, 0xBB38E8C6.toInt())
            painter.fillRect(dx + 1, dy + 1, dx + drawerW - 1, dy + 14, 0x441B3A4B)
            painter.drawText(
                font,
                Component.literal("近期标题/副标题/Boss/记分板 · 拖选即可标注").withStyle(ChatFormatting.AQUA),
                dx + 5,
                dy + 3,
                0xFF7CE8FF.toInt(),
            )

            var rowY = dy + 18
            for (entry in ephemeralEntries) {
                val tagComp = Component.literal("[${entry.tag}] ").withStyle(ChatFormatting.GRAY)
                val tagW = font.width(tagComp)
                painter.drawText(font, tagComp, dx + 5, rowY, 0xFF94A3B8.toInt())

                val textX = dx + 5 + tagW
                val maxTextW = (drawerW - 10 - tagW).coerceAtLeast(40)
                val clippedPlain = trimEndToFit(font, entry.rawComponent.string, maxTextW)
                val rowComp = Component.literal(clippedPlain).withStyle(entry.rawComponent.style)
                val metrics = measureStyledLine(rowComp.visualOrderText, font)
                val spans = TermHighlightScanner.scanLine(metrics.plainText, boundary.crowdsourced, targetLang)
                val rLine = RenderedTextLine(
                    plainText = metrics.plainText,
                    displayComponent = rowComp,
                    charLeftX = metrics.charLeftX,
                    charRightX = metrics.charRightX,
                    minVisualX = metrics.minVisualX,
                    maxVisualX = metrics.maxVisualX,
                    x = textX,
                    y = rowY,
                    height = 10,
                    scale = 1.0,
                    highlights = spans,
                )
                builtLines.add(rLine)
                drawLineHighlightOutlines(painter, rLine, mouseX, mouseY)
                painter.drawText(font, rowComp, textX, rowY, 0xFFFFFFFF.toInt())
                rowY += 12
            }
        }

        activeSurfaceLines = builtLines
        renderSharedInteractiveLayers(painter, font, screenWidth, screenHeight, mouseX, mouseY)
        renderToastIfActive(painter, screenWidth, screenHeight)
    }

    /**
     * Renders TRUE 3D PERSPECTIVE quadrilateral word-selection & highlight overlays directly
     * on top of in-world 3D Signs and 3D Holograms — ZERO duplicate flat text boxes!
     */
    fun renderPerspective3dOverlay(
        specs: List<Perspective3dLineSpec>,
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
        painter: OverlayPainter,
    ) {
        val mc = Minecraft.getInstance() ?: return
        val font = mc.font ?: return
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val targetLang = ClientSessionRuntime.profiler.preferredLanguage()
        val crowdVersion = boundary.crowdsourced.version()

        val builtLines: List<RenderedTextLine> = if (
            specs === cached3dSpecsRef &&
            crowdVersion == cached3dCrowdVersion &&
            targetLang == cached3dTargetLang
        ) {
            cached3dBuiltLines
        } else {
            val fresh = ArrayList<RenderedTextLine>(specs.size)
            for (spec in specs) {
                val metrics = measureStyledLine(spec.component.visualOrderText, font)
                if (metrics.plainText.isBlank()) continue
                val spans = TermHighlightScanner.scanLine(metrics.plainText, boundary.crowdsourced, targetLang)
                val bbox = spec.quad.boundingBox()
                fresh.add(
                    RenderedTextLine(
                        plainText = metrics.plainText,
                        displayComponent = spec.component,
                        charLeftX = metrics.charLeftX,
                        charRightX = metrics.charRightX,
                        minVisualX = metrics.minVisualX,
                        maxVisualX = metrics.maxVisualX,
                        x = bbox[0],
                        y = bbox[1],
                        height = (bbox[3] - bbox[1]).coerceAtLeast(8),
                        scale = 1.0,
                        highlights = spans,
                        perspectiveQuad = spec.quad,
                    ),
                )
            }
            cached3dSpecsRef = specs
            cached3dCrowdVersion = crowdVersion
            cached3dTargetLang = targetLang
            cached3dBuiltLines = fresh
            fresh
        }
        activeSurfaceLines = builtLines

        var hoverMicroLensText: String? = null
        for (rLine in builtLines) {
            val quad = rLine.perspectiveQuad ?: continue

            // Draw ultra-subtle 3D wireframe guide around each selectable 3D text line
            val lineHovered = dragState == null && popover == null && pointInQuadU(quad, mouseX.toFloat(), mouseY.toFloat()) != null
            drawQuadOutline(
                painter = painter,
                q = quad,
                argb = if (lineHovered) 0xAA7CE8FF.toInt() else 0x4438E8C6,
            )
            if (lineHovered) {
                hoverMicroLensText = rLine.plainText.trim()
            }

            // Draw true 3D perspective highlight outlines around annotated / built-in glossary words
            val totalW = (rLine.maxVisualX - rLine.minVisualX).coerceAtLeast(1.0f)
            for (span in rLine.highlights) {
                val (u1, u2) = spanFractionRange(rLine, span.startIndex, span.endIndexExclusive, totalW)
                val sub = quad.subQuad(u1, u2)
                val spanHover = dragState == null && popover == null && pointInQuadU(sub, mouseX.toFloat(), mouseY.toFloat()) != null
                val rgb = highlightColorRgb(span.source)
                drawQuadOutline(
                    painter = painter,
                    q = sub,
                    argb = ((if (spanHover) 0xFF else 0xD8) shl 24) or rgb,
                )
                if (spanHover) {
                    hoverMicroLensText = "${span.canonicalTerm} → ${span.activeTranslation}"
                }
            }
        }

        // Draw active 3D drag selection quad & micro-lens preview near cursor
        val activeDrag = dragState
        if (activeDrag != null) {
            val line = activeSurfaceLines.getOrNull(activeDrag.lineIndex)
            val snapped = activeDrag.snapped
            val quad = line?.perspectiveQuad
            if (line != null && snapped != null && quad != null) {
                val totalW = (line.maxVisualX - line.minVisualX).coerceAtLeast(1.0f)
                val (u1, u2) = spanFractionRange(line, snapped.startIndex, snapped.endIndexExclusive, totalW)
                drawQuadOutline(painter, quad.subQuad(u1, u2), 0xFF5CE1FF.toInt())
                hoverMicroLensText = "选中「${snapped.selectedText}」"
            }
        }

        renderSharedInteractiveLayers(painter, font, screenWidth, screenHeight, mouseX, mouseY)

        // Subtle magnifying micro-lens pill near cursor when hovering/dragging small distant 3D signs
        if (hoverMicroLensText != null && popover == null && pinnedCard == null) {
            val clipped = trimEndToFit(font, hoverMicroLensText, 240)
            val lensComp = Component.literal(clipped).withStyle(ChatFormatting.WHITE)
            val lw = font.width(lensComp) + 10
            val lx = (mouseX + 12).coerceIn(6, (screenWidth - lw - 6).coerceAtLeast(6))
            val ly = (mouseY - 18).coerceIn(20, (screenHeight - 18).coerceAtLeast(20))
            painter.fillRect(lx, ly, lx + lw, ly + 13, 0xDF0D1321.toInt())
            drawBorderOnly(painter, lx, ly, lx + lw, ly + 13, 0xBB5CE1FF.toInt())
            painter.drawText(font, lensComp, lx + 5, ly + 3, 0xFFE0F2FE.toInt())
        }

        renderToastIfActive(painter, screenWidth, screenHeight)
    }

    /**
     * Renders screen-wide frozen HUD & 3D-projected text elements captured by [HudAltInspectScreen],
     * reusing exact styled glyph advances, highlight outlines, click-only inspect cards, and drag popovers.
     */
    fun renderFrozenHudOverlay(
        specs: List<FrozenHudLineSpec>,
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
        painter: OverlayPainter,
    ) {
        val mc = Minecraft.getInstance() ?: return
        val font = mc.font ?: return
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val targetLang = ClientSessionRuntime.profiler.preferredLanguage()

        val builtLines = ArrayList<RenderedTextLine>(specs.size)
        for (spec in specs) {
            val seq = spec.formattedSeq ?: spec.component?.visualOrderText ?: continue
            val metrics = measureStyledLine(seq, font)
            if (metrics.plainText.isBlank()) continue
            val spans = TermHighlightScanner.scanLine(metrics.plainText, boundary.crowdsourced, targetLang)
            val rLine = RenderedTextLine(
                plainText = metrics.plainText,
                displayComponent = spec.component,
                charLeftX = metrics.charLeftX,
                charRightX = metrics.charRightX,
                minVisualX = metrics.minVisualX,
                maxVisualX = metrics.maxVisualX,
                x = spec.x,
                y = spec.y,
                height = spec.height,
                scale = spec.scale,
                highlights = spans,
            )
            builtLines.add(rLine)

            if (spec.drawPillBackdrop) {
                val px1 = spec.x + (metrics.minVisualX * spec.scale).toInt() - 3
                val px2 = spec.x + (metrics.maxVisualX * spec.scale).toInt() + 3
                if (px2 > px1) {
                    painter.fillRect(px1, spec.y - 1, px2, spec.y + spec.height, 0xCC0D1321.toInt())
                    drawBorderOnly(painter, px1, spec.y - 1, px2, spec.y + spec.height, 0x4438E8C6)
                }
            }

            drawLineHighlightOutlines(painter, rLine, mouseX, mouseY)
            if (spec.drawText && spec.component != null) {
                painter.drawText(font, spec.component, spec.x, spec.y, 0xFFFFFFFF.toInt())
            }
        }
        activeSurfaceLines = builtLines

        renderSharedInteractiveLayers(painter, font, screenWidth, screenHeight, mouseX, mouseY)
        renderToastIfActive(painter, screenWidth, screenHeight)
    }

    // -------------------------------------------------------------------------
    // Mouse & Keyboard Handlers (Shared by ChatScreen & AbstractContainerScreen)
    // -------------------------------------------------------------------------

    fun onMouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val mx = mouseX.toInt()
        val my = mouseY.toInt()

        // 1. Check clickable buttons inside open popover, inspect card, or ephemeral HUD toggle pill
        if (button == 0) {
            ephemeralDrawerToggleRect?.let { r ->
                if (mx in r[0]..r[2] && my in r[1]..r[3]) {
                    ephemeralDrawerOpen = !ephemeralDrawerOpen
                    return true
                }
            }
            for (rect in clickableRects) {
                if (mx in rect.x1..rect.x2 && my in rect.y1..rect.y2) {
                    executeCardAction(rect.action)
                    return true
                }
            }
        }

        // 2. If popover is open: click inside keeps it open, click outside closes it
        val popBounds = activePopoverBounds
        if (popover != null) {
            if (popBounds != null && mx in popBounds[0]..popBounds[2] && my in popBounds[1]..popBounds[3]) {
                return true
            }
            popover = null
            activePopoverBounds = null
            if (!PlatformInputBridge.isAltDown()) {
                pinnedCard = null
                frozenTooltip = null
            }
            return true
        }

        // 3. If pinned card is open: click inside keeps it open, click outside unpins
        val cardBounds = activeCardBounds
        if (pinnedCard != null && cardBounds != null &&
            mx in cardBounds[0]..cardBounds[2] && my in cardBounds[1]..cardBounds[3]
        ) {
            return true
        }

        val altDown = PlatformInputBridge.isAltDown()
        val directNoAltDragAllowed =
            ClientSessionRuntime.uxPreferences.altDisplayMode == dev.vibetranslate.core.ux.AltDisplayMode.DEFAULT_ORIGINAL_ALT_TRANSLATED &&
                !altDown
        if (!altDown && !directNoAltDragAllowed && frozenTooltip == null && !ephemeralDrawerOpen && activeSurfaceLines.none { it.perspectiveQuad != null }) {
            return false
        }

        if (button != 0) return false

        // 4. Hit-test active lines (both 2D and 3D perspective quads): start smart word-boundary drag
        val hit = hitTestLineAndChar(mx, my)
        if (hit != null) {
            pinnedCard = null
            val (lineIdx, charIdx) = hit
            val line = activeSurfaceLines[lineIdx]
            // In DEFAULT_ORIGINAL_ALT_TRANSLATED mode without Alt held:
            // - Clicking a highlighted term immediately opens its inspect card.
            // - Pressing on plain chat text arms `pendingNoAltDrag` without swallowing single-click links;
            //   dragging then seamlessly activates word-boundary selection!
            if (directNoAltDragAllowed && frozenTooltip == null && !ephemeralDrawerOpen && line.perspectiveQuad == null) {
                val clickedHighlight = findHighlightAtChar(line, charIdx)
                if (clickedHighlight != null) {
                    val (ax, ay) = anchorForSpan(line, clickedHighlight.startIndex, clickedHighlight.endIndexExclusive, mx, my)
                    pinnedCard = PinnedInspectCardState(span = clickedHighlight, anchorX = ax, anchorY = ay)
                    pendingNoAltDrag = null
                    return true
                }
                pendingNoAltDrag = lineIdx to charIdx
                return false
            }

            val snapped = WordBoundarySnapper.snapDragSelection(line.plainText, charIdx, charIdx)
            dragState = DragSelectionState(
                lineIndex = lineIdx,
                anchorCharIndex = charIdx,
                currentCharIndex = charIdx,
                snapped = snapped,
            )
            return true
        }

        pendingNoAltDrag = null
        // Clicked outside while pinned/frozen
        if (pinnedCard != null) {
            pinnedCard = null
            return true
        }
        return false
    }

    fun onMouseDragged(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button != 0) return false
        var current = dragState
        if (current == null) {
            val pending = pendingNoAltDrag ?: return false
            val line = activeSurfaceLines.getOrNull(pending.first) ?: run {
                pendingNoAltDrag = null
                return false
            }
            val charIdx = pixelPointToCharIndex(line, mouseX.toInt(), mouseY.toInt())
            if (abs(charIdx - pending.second) < 1) return false
            val snapped = WordBoundarySnapper.snapDragSelection(line.plainText, pending.second, charIdx)
            current = DragSelectionState(
                lineIndex = pending.first,
                anchorCharIndex = pending.second,
                currentCharIndex = charIdx,
                snapped = snapped,
            )
            dragState = current
            pendingNoAltDrag = null
            return true
        }
        val line = activeSurfaceLines.getOrNull(current.lineIndex) ?: return false

        val charIdx = pixelPointToCharIndex(line, mouseX.toInt(), mouseY.toInt())
        val snapped = WordBoundarySnapper.snapDragSelection(line.plainText, current.anchorCharIndex, charIdx)
        dragState = current.copy(currentCharIndex = charIdx, snapped = snapped)
        return true
    }

    fun onMouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        pendingNoAltDrag = null
        val finished = dragState ?: return false
        if (button != 0) return false
        dragState = null

        val line = activeSurfaceLines.getOrNull(finished.lineIndex) ?: return true
        val mx = mouseX.toInt()
        val my = mouseY.toInt()

        val wasSimpleClick = abs(finished.currentCharIndex - finished.anchorCharIndex) <= 1
        if (wasSimpleClick) {
            // Single click on a highlighted term -> open its inspect & voting card!
            val clickedHighlight = findHighlightAtChar(line, finished.anchorCharIndex)
            if (clickedHighlight != null) {
                val (ax, ay) = anchorForSpan(line, clickedHighlight.startIndex, clickedHighlight.endIndexExclusive, mx, my)
                pinnedCard = PinnedInspectCardState(
                    span = clickedHighlight,
                    anchorX = ax,
                    anchorY = ay,
                )
                return true
            }
        }

        val snapped = finished.snapped ?: return true
        val (ax, ay) = anchorForSpan(line, snapped.startIndex, snapped.endIndexExclusive, mx, my)
        openInlinePopover(
            term = snapped.selectedText,
            anchorX = ax,
            anchorY = ay,
        )
        return true
    }

    fun onKeyPressed(keyCode: Int): Boolean {
        val pop = popover
        if (pop != null) {
            return when (keyCode) {
                InputConstants.KEY_ESCAPE -> {
                    popover = null
                    activePopoverBounds = null
                    true
                }
                InputConstants.KEY_RETURN, InputConstants.KEY_NUMPADENTER -> {
                    submitPopover()
                    true
                }
                InputConstants.KEY_BACKSPACE -> {
                    if (pop.inputText.isNotEmpty()) {
                        pop.inputText = pop.inputText.dropLast(1)
                        pop.errorHint = null
                    }
                    true
                }
                InputConstants.KEY_TAB -> {
                    cyclePopoverKind()
                    true
                }
                InputConstants.KEY_V -> {
                    if (PlatformInputBridge.isControlDown()) {
                        val clip = runCatching { Minecraft.getInstance()?.keyboardHandler?.clipboard }.getOrNull().orEmpty()
                        if (clip.isNotEmpty() && pop.kind != AnnotationKind.KEEP_ORIGINAL) {
                            pop.inputText = (pop.inputText + clip.replace("\r", "").replace("\n", " ")).take(60)
                            pop.errorHint = null
                        }
                    }
                    true
                }
                else -> true // swallow other screen hotkeys (like 'E' closing inventory!) while typing annotation
            }
        }

        if (pinnedCard != null && keyCode == InputConstants.KEY_ESCAPE) {
            pinnedCard = null
            activeCardBounds = null
            return true
        }
        if (ephemeralDrawerOpen && keyCode == InputConstants.KEY_ESCAPE) {
            ephemeralDrawerOpen = false
            return true
        }
        return false
    }

    fun onCharTyped(ch: Char): Boolean {
        val pop = popover ?: return false
        if (pop.kind == AnnotationKind.KEEP_ORIGINAL) return true
        if (ch.code < 0x20 || ch.code == 0x7F) return true
        if (pop.inputText.length < 60) {
            pop.inputText += ch
            pop.errorHint = null
        }
        return true
    }

    // -------------------------------------------------------------------------
    // Shared Rendering & Action Execution
    // -------------------------------------------------------------------------

    private fun renderSharedInteractiveLayers(
        painter: OverlayPainter,
        font: Font,
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
    ) {
        val buttons = ArrayList<ClickableRect>()
        activeCardBounds = null
        activePopoverBounds = null

        // 1. Active Drag Selection glowing outline border (2D lines; 3D quads are rendered in renderPerspective3dOverlay)
        val activeDrag = dragState
        if (activeDrag != null) {
            val line = activeSurfaceLines.getOrNull(activeDrag.lineIndex)
            val snapped = activeDrag.snapped
            if (line != null && snapped != null && line.perspectiveQuad == null) {
                val (sx1, sx2) = spanPixelRange(line, snapped.startIndex, snapped.endIndexExclusive)
                drawGlowOutline(
                    painter = painter,
                    x1 = sx1 - 1,
                    y1 = line.y - 1,
                    x2 = sx2 + 1,
                    y2 = line.y + line.height,
                    borderRgb = 0x5CE1FF,
                    fillAlpha = 0x3D,
                    borderAlpha = 0xFF,
                )
            }
        }

        // 2. Inline Input Popover (highest priority layer when open)
        val pop = popover
        if (pop != null) {
            renderInlinePopover(painter, font, pop, screenWidth, screenHeight, mouseX, mouseY, buttons)
            clickableRects = buttons
            return
        }

        // 3. Click-Only Pinned Term Inspection Card (never auto-pops on hover so drag selection stays unobstructed!)
        val pinned = pinnedCard
        if (pinned != null) {
            val freshSpan = refreshSpanFromStore(pinned.span)
            if (freshSpan == null) {
                pinnedCard = null
            } else {
                renderInspectCard(
                    painter = painter,
                    font = font,
                    span = freshSpan,
                    anchorX = pinned.anchorX,
                    anchorY = pinned.anchorY,
                    isPinned = true,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    buttons = buttons,
                )
            }
        }

        clickableRects = buttons
    }

    private fun renderInlinePopover(
        painter: OverlayPainter,
        font: Font,
        pop: InlineInputPopoverState,
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
        buttons: MutableList<ClickableRect>,
    ) {
        val cardW = 224
        val cardH = if (pop.errorHint != null) 70 else 58
        val x = pop.anchorX.coerceIn(6, (screenWidth - cardW - 6).coerceAtLeast(6))
        val preferredAboveY = pop.anchorY - cardH - 6
        val y = if (preferredAboveY >= 6) preferredAboveY else (pop.anchorY + 14).coerceAtMost((screenHeight - cardH - 6).coerceAtLeast(6))

        activePopoverBounds = intArrayOf(x, y, x + cardW, y + cardH)

        painter.fillRect(x, y, x + cardW, y + cardH, 0xF5111827.toInt())
        drawBorderOnly(painter, x, y, x + cardW, y + cardH, 0xEE5CE1FF.toInt())

        // Header: term + clickable kind pill + close '×'
        val shortTerm = if (pop.term.length > 18) pop.term.take(17) + "…" else pop.term
        painter.drawText(
            font,
            Component.literal("标注「$shortTerm」").withStyle(ChatFormatting.AQUA),
            x + 6,
            y + 5,
            0xFF7CE8FF.toInt(),
        )

        val kindLabel = when (pop.kind) {
            AnnotationKind.TERM_TRANSLATION -> "[译文]"
            AnnotationKind.KEEP_ORIGINAL -> "[保留原文]"
            AnnotationKind.SOURCE_EXPANSION -> "[展开]"
        }
        val kindW = font.width(kindLabel) + 6
        val closeX2 = x + cardW - 5
        val closeX1 = closeX2 - 12
        val kindX2 = closeX1 - 4
        val kindX1 = kindX2 - kindW

        val kindHover = mouseX in kindX1..kindX2 && mouseY in (y + 3)..(y + 15)
        painter.fillRect(kindX1, y + 3, kindX2, y + 15, if (kindHover) 0x883B82F6.toInt() else 0x552563EB)
        painter.drawText(font, Component.literal(kindLabel), kindX1 + 3, y + 5, 0xFFE0F2FE.toInt())
        buttons.add(ClickableRect(kindX1, y + 3, kindX2, y + 15, CardButtonAction.CyclePopoverKind))

        val closeHover = mouseX in closeX1..closeX2 && mouseY in (y + 3)..(y + 15)
        painter.fillRect(closeX1, y + 3, closeX2, y + 15, if (closeHover) 0x99EF4444.toInt() else 0x44374151)
        painter.drawText(font, Component.literal("×"), closeX1 + 3, y + 5, 0xFFFCA5A5.toInt())
        buttons.add(ClickableRect(closeX1, y + 3, closeX2, y + 15, CardButtonAction.ClosePopover))

        // Input box + Save button
        val saveW = 34
        val boxX1 = x + 6
        val boxY1 = y + 20
        val boxX2 = x + cardW - saveW - 10
        val boxY2 = y + 36
        painter.fillRect(boxX1, boxY1, boxX2, boxY2, 0xFF090D16.toInt())
        drawBorderOnly(painter, boxX1, boxY1, boxX2, boxY2, 0xCC60A5FA.toInt())

        val blink = ((System.currentTimeMillis() / 480L) % 2L) == 0L
        val displayInput = when {
            pop.kind == AnnotationKind.KEEP_ORIGINAL ->
                Component.literal("将锁定为「保留原文不翻译」").withStyle(ChatFormatting.YELLOW)
            pop.inputText.isEmpty() ->
                Component.literal(
                    if (pop.kind == AnnotationKind.SOURCE_EXPANSION) "输入英文全称展开..." else "输入中文/目标语译文...",
                ).withStyle(ChatFormatting.DARK_GRAY)
            else -> {
                val clipped = trimStartToFit(font, pop.inputText, boxX2 - boxX1 - 12)
                Component.literal(if (blink) "$clipped|" else clipped).withStyle(ChatFormatting.WHITE)
            }
        }
        painter.drawText(font, displayInput, boxX1 + 4, boxY1 + 4, 0xFFFFFFFF.toInt())

        val saveX1 = boxX2 + 4
        val saveX2 = x + cardW - 6
        val saveHover = mouseX in saveX1..saveX2 && mouseY in boxY1..boxY2
        painter.fillRect(saveX1, boxY1, saveX2, boxY2, if (saveHover) 0xCC10B981.toInt() else 0x99059669.toInt())
        painter.drawText(font, Component.literal("保存"), saveX1 + 6, boxY1 + 4, 0xFFFFFFFF.toInt())
        buttons.add(ClickableRect(saveX1, boxY1, saveX2, boxY2, CardButtonAction.SubmitPopover))

        // Footer hint or validation error
        if (pop.errorHint != null) {
            painter.drawText(
                font,
                Component.literal(pop.errorHint!!).withStyle(ChatFormatting.RED),
                x + 6,
                y + 41,
                0xFFF87171.toInt(),
            )
            painter.drawText(
                font,
                Component.literal("Enter 保存 · Tab 切换类型 · Esc 取消").withStyle(ChatFormatting.GRAY),
                x + 6,
                y + 54,
                0xFF9CA3AF.toInt(),
            )
        } else {
            painter.drawText(
                font,
                Component.literal("Enter 保存并立即刷新 · Tab 切类型 · Esc 取消").withStyle(ChatFormatting.GRAY),
                x + 6,
                y + 42,
                0xFF9CA3AF.toInt(),
            )
        }
    }

    private fun renderInspectCard(
        painter: OverlayPainter,
        font: Font,
        span: HighlightedSpan,
        anchorX: Int,
        anchorY: Int,
        isPinned: Boolean,
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
        buttons: MutableList<ClickableRect>,
    ) {
        val resolved = span.resolvedTerm
        val candidateRows = resolved?.allVisibleCandidates?.take(3).orEmpty()
        val rowCount = if (candidateRows.isNotEmpty()) candidateRows.size else 1
        val cardW = 216
        val cardH = 22 + rowCount * 16 + 18

        val x = anchorX.coerceIn(6, (screenWidth - cardW - 6).coerceAtLeast(6))
        val preferredAboveY = anchorY - cardH - 5
        val y = if (preferredAboveY >= 6) preferredAboveY else (anchorY + 13).coerceAtMost((screenHeight - cardH - 6).coerceAtLeast(6))

        activeCardBounds = intArrayOf(x, y, x + cardW, y + cardH)

        val borderRgb = highlightColorRgb(span.source)
        painter.fillRect(x, y, x + cardW, y + cardH, 0xF210141F.toInt())
        drawBorderOnly(painter, x, y, x + cardW, y + cardH, (0xDD shl 24) or borderRgb)

        val sourceBadge = when (span.source) {
            HighlightSource.PERSONAL_LOCKED -> "个人锁定"
            HighlightSource.COMMUNITY_CONSENSUS -> "社区共识"
            HighlightSource.COMMUNITY_CANDIDATE -> "候选词条"
            HighlightSource.BUILTIN_EXPANSION -> "内置展开"
            HighlightSource.BUILTIN_GLOSSARY -> "内置术语"
        }
        val shortTerm = if (span.canonicalTerm.length > 18) span.canonicalTerm.take(17) + "…" else span.canonicalTerm
        painter.drawText(font, Component.literal(shortTerm).withStyle(ChatFormatting.WHITE), x + 6, y + 5, 0xFFFFFFFF.toInt())
        val badgeW = font.width(sourceBadge) + 6
        painter.fillRect(x + cardW - badgeW - 5, y + 3, x + cardW - 5, y + 14, (0x44 shl 24) or borderRgb)
        painter.drawText(font, Component.literal(sourceBadge), x + cardW - badgeW - 2, y + 5, (0xFF shl 24) or borderRgb)

        var rowY = y + 20
        if (candidateRows.isNotEmpty()) {
            for (sc in candidateRows) {
                val label = when (sc.candidate.kind) {
                    AnnotationKind.KEEP_ORIGINAL -> "[保留原文]"
                    AnnotationKind.SOURCE_EXPANSION -> "→ ${sc.candidate.text}"
                    AnnotationKind.TERM_TRANSLATION -> sc.candidate.text
                }
                val clippedLabel = if (label.length > 14) label.take(13) + "…" else label
                painter.drawText(font, Component.literal(clippedLabel), x + 6, rowY + 3, 0xFFE5E7EB.toInt())

                // Action pills on right: [👍 n] [👎 n] [🗑]
                val delX2 = x + cardW - 6
                val delX1 = delX2 - 16
                val downLabel = "👎${sc.downVotes}"
                val downW = font.width(downLabel) + 6
                val downX2 = delX1 - 3
                val downX1 = downX2 - downW
                val upLabel = "👍${sc.upVotes}"
                val upW = font.width(upLabel) + 6
                val upX2 = downX1 - 3
                val upX1 = upX2 - upW

                val upActive = sc.localVote == VoteDirection.UP
                val upHover = mouseX in upX1..upX2 && mouseY in rowY..(rowY + 13)
                painter.fillRect(
                    upX1, rowY, upX2, rowY + 13,
                    when {
                        upActive -> 0xAA059669.toInt()
                        upHover -> 0x7710B981
                        else -> 0x441F2937
                    },
                )
                painter.drawText(font, Component.literal(upLabel), upX1 + 3, rowY + 2, 0xFFA7F3D0.toInt())
                buttons.add(
                    ClickableRect(
                        upX1, rowY, upX2, rowY + 13,
                        CardButtonAction.Vote(span.canonicalTerm, sc.candidate.candidateId, VoteDirection.UP),
                    ),
                )

                val downActive = sc.localVote == VoteDirection.DOWN
                val downHover = mouseX in downX1..downX2 && mouseY in rowY..(rowY + 13)
                painter.fillRect(
                    downX1, rowY, downX2, rowY + 13,
                    when {
                        downActive -> 0xAAEF4444.toInt()
                        downHover -> 0x77F87171
                        else -> 0x441F2937
                    },
                )
                painter.drawText(font, Component.literal(downLabel), downX1 + 3, rowY + 2, 0xFFFECACA.toInt())
                buttons.add(
                    ClickableRect(
                        downX1, rowY, downX2, rowY + 13,
                        CardButtonAction.Vote(span.canonicalTerm, sc.candidate.candidateId, VoteDirection.DOWN),
                    ),
                )

                val delHover = mouseX in delX1..delX2 && mouseY in rowY..(rowY + 13)
                painter.fillRect(delX1, rowY, delX2, rowY + 13, if (delHover) 0x99DC2626.toInt() else 0x44374151)
                painter.drawText(font, Component.literal("×"), delX1 + 5, rowY + 2, 0xFFFCA5A5.toInt())
                buttons.add(
                    ClickableRect(
                        delX1, rowY, delX2, rowY + 13,
                        CardButtonAction.RemoveOrHide(span.canonicalTerm, sc.candidate.candidateId),
                    ),
                )

                rowY += 16
            }
        } else {
            // Built-in expansion or glossary entry
            val clippedMeaning = trimEndToFit(font, span.activeTranslation, cardW - 14)
            painter.drawText(font, Component.literal(clippedMeaning).withStyle(ChatFormatting.GOLD), x + 6, rowY + 3, 0xFFFDE68A.toInt())
            rowY += 16
        }

        // Bottom bar: [+ 添加/覆盖自定义译法] + hint
        val addLabel = "＋ 添加自定义译法"
        val addW = font.width(addLabel) + 10
        val addX1 = x + 6
        val addX2 = addX1 + addW
        val addY1 = rowY + 1
        val addY2 = rowY + 14
        val addHover = mouseX in addX1..addX2 && mouseY in addY1..addY2
        painter.fillRect(addX1, addY1, addX2, addY2, if (addHover) 0x992563EB.toInt() else 0x551D4ED8)
        painter.drawText(font, Component.literal(addLabel), addX1 + 5, addY1 + 2, 0xFFBFDBFE.toInt())
        buttons.add(ClickableRect(addX1, addY1, addX2, addY2, CardButtonAction.OpenAddInput(span.canonicalTerm, anchorX, anchorY)))

        val tipText = if (isPinned) "Esc 关闭" else "点击词条可固定操作"
        painter.drawText(font, Component.literal(tipText), x + cardW - font.width(tipText) - 6, addY1 + 2, 0xFF9CA3AF.toInt())
    }

    private fun executeCardAction(action: CardButtonAction) {
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val targetLang = ClientSessionRuntime.profiler.preferredLanguage()

        when (action) {
            is CardButtonAction.Vote -> {
                if (boundary.crowdsourced.vote(action.term, targetLang, action.candidateId, action.dir)) {
                    ClientSessionRuntime.onAnnotationMutated(boundary, action.term)
                    val label = if (action.dir == VoteDirection.UP) "👍 已赞成并优先采用" else "👎 已标记有误并降低权重"
                    showToast("$label「${action.term}」")
                }
            }
            is CardButtonAction.RemoveOrHide -> {
                if (boundary.crowdsourced.removeOrHideCandidate(action.term, targetLang, action.candidateId)) {
                    ClientSessionRuntime.onAnnotationMutated(boundary, action.term)
                    showToast("已移除/隐藏「${action.term}」的该条译法")
                }
            }
            is CardButtonAction.OpenAddInput -> {
                pinnedCard = null
                openInlinePopover(action.term, action.anchorX, action.anchorY)
            }
            CardButtonAction.CyclePopoverKind -> cyclePopoverKind()
            CardButtonAction.SubmitPopover -> submitPopover()
            CardButtonAction.ClosePopover -> {
                popover = null
                activePopoverBounds = null
            }
            CardButtonAction.ToggleEphemeralDrawer -> {
                ephemeralDrawerOpen = !ephemeralDrawerOpen
            }
        }
    }

    private fun openInlinePopover(term: String, anchorX: Int, anchorY: Int) {
        popover = InlineInputPopoverState(
            term = term,
            anchorX = anchorX,
            anchorY = anchorY,
            inputText = "",
            kind = AnnotationKind.TERM_TRANSLATION,
            errorHint = null,
        )
    }

    private fun cyclePopoverKind() {
        val pop = popover ?: return
        pop.kind = when (pop.kind) {
            AnnotationKind.TERM_TRANSLATION -> AnnotationKind.KEEP_ORIGINAL
            AnnotationKind.KEEP_ORIGINAL -> AnnotationKind.SOURCE_EXPANSION
            AnnotationKind.SOURCE_EXPANSION -> AnnotationKind.TERM_TRANSLATION
        }
        pop.errorHint = null
    }

    private fun submitPopover() {
        val pop = popover ?: return
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val targetLang = ClientSessionRuntime.profiler.preferredLanguage()

        val saved = boundary.crowdsourced.submitAnnotation(
            rawTerm = pop.term,
            rawTranslation = pop.inputText,
            targetLang = targetLang,
            kind = pop.kind,
        )
        if (saved == null) {
            pop.errorHint = "请输入有效内容（长度 1-64 字符，不含非法控制符）"
            return
        }

        popover = null
        activePopoverBounds = null
        ClientSessionRuntime.onAnnotationMutated(boundary, pop.term)
        val preview = when (pop.kind) {
            AnnotationKind.KEEP_ORIGINAL -> "保留原文"
            AnnotationKind.SOURCE_EXPANSION -> "展开 → ${saved.text}"
            AnnotationKind.TERM_TRANSLATION -> saved.text
        }
        showToast("已保存标注：${pop.term} → $preview（已自动加入本服参考表）")
    }

    private fun showToast(message: String) {
        statusToastText = message
        statusToastExpireMs = System.currentTimeMillis() + 3_200L
    }

    private fun renderToastIfActive(painter: OverlayPainter, screenWidth: Int, screenHeight: Int) {
        val msg = statusToastText ?: return
        if (System.currentTimeMillis() > statusToastExpireMs) {
            statusToastText = null
            return
        }
        val font = Minecraft.getInstance()?.font ?: return
        val comp = Component.literal("✦ $msg").withStyle(ChatFormatting.AQUA)
        val w = font.width(comp) + 14
        val x = ((screenWidth - w) / 2).coerceAtLeast(6)
        val y = (screenHeight - 58).coerceAtLeast(8)
        painter.fillRect(x, y, x + w, y + 15, 0xE60F172A.toInt())
        drawBorderOnly(painter, x, y, x + w, y + 15, 0xCC38E8C6.toInt())
        painter.drawText(font, comp, x + 7, y + 3, 0xFF7CE8FF.toInt())
    }

    // -------------------------------------------------------------------------
    // Geometry & Highlight Helpers (Exact Styled Glyph Advances)
    // -------------------------------------------------------------------------

    private fun measureStyledLine(seq: FormattedCharSequence, font: Font): StyledLineMetrics {
        val sb = StringBuilder()
        val leftList = ArrayList<Float>(64)
        val rightList = ArrayList<Float>(64)
        val splitter = font.splitter
        var cursorX = 0.0f
        var minVisual = Float.POSITIVE_INFINITY
        var maxVisual = Float.NEGATIVE_INFINITY

        seq.accept { _, style, codePoint ->
            val cpStr = String(Character.toChars(codePoint))
            val adv = splitter.stringWidth(FormattedCharSequence.forward(cpStr, style))
            val startX = cursorX
            val endX = cursorX + adv
            if (adv > 0.0f) {
                if (startX < minVisual) minVisual = startX
                if (endX > maxVisual) maxVisual = endX
            }
            for (k in 0 until cpStr.length) {
                leftList.add(startX)
                rightList.add(endX)
            }
            sb.append(cpStr)
            cursorX = endX
            true
        }

        if (!minVisual.isFinite()) minVisual = 0.0f
        if (!maxVisual.isFinite()) maxVisual = cursorX.coerceAtLeast(0.0f)

        return StyledLineMetrics(
            plainText = sb.toString(),
            charLeftX = FloatArray(leftList.size) { leftList[it] },
            charRightX = FloatArray(rightList.size) { rightList[it] },
            minVisualX = minVisual,
            maxVisualX = maxVisual,
        )
    }

    private fun drawLineHighlightOutlines(painter: OverlayPainter, line: RenderedTextLine, mouseX: Int, mouseY: Int) {
        val inRowY = mouseY in (line.y - 1)..(line.y + line.height)
        for (span in line.highlights) {
            val (x1, x2) = spanPixelRange(line, span.startIndex, span.endIndexExclusive)
            if (x2 <= x1) continue
            val hovered = inRowY && dragState == null && popover == null && mouseX in (x1 - 1)..(x2 + 1)
            drawGlowOutline(
                painter = painter,
                x1 = x1 - 1,
                y1 = line.y - 1,
                x2 = x2 + 1,
                y2 = line.y + line.height,
                borderRgb = highlightColorRgb(span.source),
                fillAlpha = if (hovered) 0x3A else 0x20,
                borderAlpha = if (hovered) 0xFF else 0xB4,
            )
        }
    }

    private fun highlightColorRgb(source: HighlightSource): Int = when (source) {
        HighlightSource.PERSONAL_LOCKED -> 0x38E8C6
        HighlightSource.COMMUNITY_CONSENSUS -> 0x42D6A4
        HighlightSource.COMMUNITY_CANDIDATE -> 0xB983FF
        HighlightSource.BUILTIN_EXPANSION -> 0xF6C453
        HighlightSource.BUILTIN_GLOSSARY -> 0xE6A938
    }

    private fun drawGlowOutline(
        painter: OverlayPainter,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        borderRgb: Int,
        fillAlpha: Int,
        borderAlpha: Int,
    ) {
        if (x2 <= x1 || y2 <= y1) return
        painter.fillRect(x1, y1, x2, y2, (fillAlpha shl 24) or (borderRgb and 0xFFFFFF))
        drawBorderOnly(painter, x1, y1, x2, y2, (borderAlpha shl 24) or (borderRgb and 0xFFFFFF))
    }

    private fun drawBorderOnly(painter: OverlayPainter, x1: Int, y1: Int, x2: Int, y2: Int, argb: Int) {
        painter.fillRect(x1, y1, x2, y1 + 1, argb)
        painter.fillRect(x1, y2 - 1, x2, y2, argb)
        painter.fillRect(x1, y1, x1 + 1, y2, argb)
        painter.fillRect(x2 - 1, y1, x2, y2, argb)
    }

    private fun spanPixelRange(line: RenderedTextLine, startIdx: Int, endIdx: Int): Pair<Int, Int> {
        val len = line.charLeftX.size
        if (len == 0) return line.x to line.x
        val safeStart = startIdx.coerceIn(0, len - 1)
        val safeEnd = endIdx.coerceIn(safeStart + 1, len)
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        for (i in safeStart until safeEnd) {
            val l = line.charLeftX[i]
            val r = line.charRightX[i]
            if (r > l) {
                if (l < minX) minX = l
                if (r > maxX) maxX = r
            }
        }
        if (!minX.isFinite() || !maxX.isFinite()) {
            val fallback = line.charLeftX[safeStart]
            minX = fallback
            maxX = fallback
        }
        return (line.x + (minX * line.scale).toInt()) to (line.x + (maxX * line.scale).toInt())
    }

    private fun hitTestLineAndChar(mouseX: Int, mouseY: Int): Pair<Int, Int>? {
        for (idx in activeSurfaceLines.indices) {
            val line = activeSurfaceLines[idx]
            val quad = line.perspectiveQuad
            if (quad != null) {
                val u = pointInQuadU(quad, mouseX.toFloat(), mouseY.toFloat())
                if (u != null) {
                    val charIdx = fractionUToCharIndex(line, u)
                    return idx to charIdx
                }
            } else {
                val minPx = line.x + (line.minVisualX * line.scale).toInt() - 2
                val maxPx = line.x + (line.maxVisualX * line.scale).toInt() + 4
                if (mouseY in (line.y - 1)..(line.y + line.height) && mouseX in minPx..maxPx) {
                    val charIdx = pixelXToCharIndex(line, mouseX)
                    return idx to charIdx
                }
            }
        }
        return null
    }

    private fun pixelPointToCharIndex(line: RenderedTextLine, mouseX: Int, mouseY: Int): Int {
        val quad = line.perspectiveQuad ?: return pixelXToCharIndex(line, mouseX)
        val u = projectPointOntoQuadU(quad, mouseX.toFloat(), mouseY.toFloat())
        return fractionUToCharIndex(line, u)
    }

    private fun fractionUToCharIndex(line: RenderedTextLine, u: Float): Int {
        val len = line.charLeftX.size
        if (len == 0) return 0
        val totalW = (line.maxVisualX - line.minVisualX).coerceAtLeast(1.0f)
        val relX = line.minVisualX + u.coerceIn(0f, 1f) * totalW
        for (i in 0 until len) {
            val l = line.charLeftX[i]
            val r = line.charRightX[i]
            if (r > l && relX >= l && relX <= r) return i
        }
        var bestIdx = 0
        var bestDist = Float.POSITIVE_INFINITY
        for (i in 0 until len) {
            val l = line.charLeftX[i]
            val r = line.charRightX[i]
            if (r <= l) continue
            val dist = abs(relX - (l + r) * 0.5f)
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun spanFractionRange(line: RenderedTextLine, startIdx: Int, endIdx: Int, totalW: Float): Pair<Float, Float> {
        val len = line.charLeftX.size
        if (len == 0) return 0f to 1f
        val safeStart = startIdx.coerceIn(0, len - 1)
        val safeEnd = endIdx.coerceIn(safeStart + 1, len)
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        for (i in safeStart until safeEnd) {
            val l = line.charLeftX[i]
            val r = line.charRightX[i]
            if (r > l) {
                if (l < minX) minX = l
                if (r > maxX) maxX = r
            }
        }
        if (!minX.isFinite() || !maxX.isFinite()) return 0f to 1f
        val u1 = ((minX - line.minVisualX) / totalW).coerceIn(0f, 1f)
        val u2 = ((maxX - line.minVisualX) / totalW).coerceIn(u1, 1f)
        return u1 to u2
    }

    private fun anchorForSpan(line: RenderedTextLine, startIdx: Int, endIdx: Int, fallbackX: Int, fallbackY: Int): Pair<Int, Int> {
        val quad = line.perspectiveQuad
        if (quad != null) {
            val totalW = (line.maxVisualX - line.minVisualX).coerceAtLeast(1.0f)
            val (u1, u2) = spanFractionRange(line, startIdx, endIdx, totalW)
            return quad.subQuad(u1, u2).center()
        }
        val (sx1, _) = spanPixelRange(line, startIdx, endIdx)
        return sx1.coerceAtLeast(fallbackX - 20) to line.y.coerceAtMost(fallbackY)
    }

    private fun pointInQuadU(q: Quad2D, px: Float, py: Float): Float? {
        // Test point against two triangles (0,1,2) and (0,2,3) with a slight 2px forgiveness margin
        val bbox = q.boundingBox()
        if (px < bbox[0] - 2 || px > bbox[2] + 2 || py < bbox[1] - 2 || py > bbox[3] + 2) return null
        val inside = pointInTriangle(px, py, q.x0, q.y0, q.x1, q.y1, q.x2, q.y2) ||
            pointInTriangle(px, py, q.x0, q.y0, q.x2, q.y2, q.x3, q.y3)
        if (!inside) return null
        return projectPointOntoQuadU(q, px, py)
    }

    private fun projectPointOntoQuadU(q: Quad2D, px: Float, py: Float): Float {
        val midLeftX = (q.x0 + q.x3) * 0.5f
        val midLeftY = (q.y0 + q.y3) * 0.5f
        val midRightX = (q.x1 + q.x2) * 0.5f
        val midRightY = (q.y1 + q.y2) * 0.5f
        val dx = midRightX - midLeftX
        val dy = midRightY - midLeftY
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-4f) return 0f
        return (((px - midLeftX) * dx + (py - midLeftY) * dy) / lenSq).coerceIn(0f, 1f)
    }

    private fun pointInTriangle(
        px: Float,
        py: Float,
        ax: Float,
        ay: Float,
        bx: Float,
        by: Float,
        cx: Float,
        cy: Float,
    ): Boolean {
        val d1 = (px - bx) * (ay - by) - (ax - bx) * (py - by)
        val d2 = (px - cx) * (by - cy) - (bx - cx) * (py - cy)
        val d3 = (px - ax) * (cy - ay) - (cx - ax) * (py - ay)
        val hasNeg = (d1 < -1.5f) || (d2 < -1.5f) || (d3 < -1.5f)
        val hasPos = (d1 > 1.5f) || (d2 > 1.5f) || (d3 > 1.5f)
        return !(hasNeg && hasPos)
    }

    private fun drawQuadOutline(painter: OverlayPainter, q: Quad2D, argb: Int) {
        drawLineSegment(painter, q.x0, q.y0, q.x1, q.y1, argb)
        drawLineSegment(painter, q.x1, q.y1, q.x2, q.y2, argb)
        drawLineSegment(painter, q.x2, q.y2, q.x3, q.y3, argb)
        drawLineSegment(painter, q.x3, q.y3, q.x0, q.y0, argb)
    }

    /**
     * Run-length batched Bresenham line rasterizer: collapses consecutive collinear pixels into
     * single horizontal/vertical `fillRect` spans (8x–40x fewer GUI draw calls than 1x1 pixels).
     */
    private fun drawLineSegment(painter: OverlayPainter, x0: Float, y0: Float, x1: Float, y1: Float, argb: Int) {
        val ix0 = x0.roundToInt()
        val iy0 = y0.roundToInt()
        val ix1 = x1.roundToInt()
        val iy1 = y1.roundToInt()
        val dx = ix1 - ix0
        val dy = iy1 - iy0
        val adx = abs(dx)
        val ady = abs(dy)

        if (adx == 0 && ady == 0) {
            painter.fillRect(ix0, iy0, ix0 + 1, iy0 + 1, argb)
            return
        }
        if (ady == 0) {
            val minX = minOf(ix0, ix1)
            val maxX = maxOf(ix0, ix1)
            painter.fillRect(minX, iy0, maxX + 1, iy0 + 1, argb)
            return
        }
        if (adx == 0) {
            val minY = minOf(iy0, iy1)
            val maxY = maxOf(iy0, iy1)
            painter.fillRect(ix0, minY, ix0 + 1, maxY + 1, argb)
            return
        }

        if (adx >= ady) {
            // Walk along X in ascending order and emit merged horizontal 1px-tall spans
            val sx = if (ix0 <= ix1) ix0 else ix1
            val sy = if (ix0 <= ix1) iy0 else iy1
            val ex = if (ix0 <= ix1) ix1 else ix0
            val ey = if (ix0 <= ix1) iy1 else iy0
            val totalDx = (ex - sx).toFloat()
            val totalDy = (ey - sy).toFloat()
            var runStartX = sx
            var runY = sy
            for (x in (sx + 1)..ex) {
                val y = (sy + totalDy * ((x - sx) / totalDx)).roundToInt()
                if (y != runY) {
                    painter.fillRect(runStartX, runY, x, runY + 1, argb)
                    runStartX = x
                    runY = y
                }
            }
            painter.fillRect(runStartX, runY, ex + 1, runY + 1, argb)
        } else {
            // Walk along Y in ascending order and emit merged vertical 1px-wide spans
            val sy = if (iy0 <= iy1) iy0 else iy1
            val sx = if (iy0 <= iy1) ix0 else ix1
            val ey = if (iy0 <= iy1) iy1 else iy0
            val ex = if (iy0 <= iy1) ix1 else ix0
            val totalDy = (ey - sy).toFloat()
            val totalDx = (ex - sx).toFloat()
            var runStartY = sy
            var runX = sx
            for (y in (sy + 1)..ey) {
                val x = (sx + totalDx * ((y - sy) / totalDy)).roundToInt()
                if (x != runX) {
                    painter.fillRect(runX, runStartY, runX + 1, y, argb)
                    runStartY = y
                    runX = x
                }
            }
            painter.fillRect(runX, runStartY, runX + 1, ey + 1, argb)
        }
    }

    private fun pixelXToCharIndex(line: RenderedTextLine, mouseX: Int): Int {
        val len = line.charLeftX.size
        if (len == 0) return 0
        val relX = ((mouseX - line.x) / line.scale).toFloat()

        // 1. Prefer exact visual hit on a visible positive-advance glyph
        for (i in 0 until len) {
            val l = line.charLeftX[i]
            val r = line.charRightX[i]
            if (r > l && relX >= l && relX <= r) {
                return i
            }
        }

        // 2. Fallback to nearest visible glyph center (strictly ignoring negative-space control chars)
        var bestIdx = 0
        var bestDist = Float.POSITIVE_INFINITY
        for (i in 0 until len) {
            val l = line.charLeftX[i]
            val r = line.charRightX[i]
            if (r <= l) continue
            val center = (l + r) * 0.5f
            val dist = kotlin.math.abs(relX - center)
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun findHighlightAtChar(line: RenderedTextLine, charIdx: Int): HighlightedSpan? {
        return line.highlights.firstOrNull { charIdx in it.startIndex until it.endIndexExclusive }
    }

    private fun refreshSpanFromStore(span: HighlightedSpan): HighlightedSpan? {
        if (span.resolvedTerm == null) return span
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val targetLang = ClientSessionRuntime.profiler.preferredLanguage()
        val fresh: ResolvedTerm = boundary.crowdsourced.resolveTerm(span.canonicalTerm, targetLang) ?: return null
        return span.copy(resolvedTerm = fresh)
    }

    private fun trimStartToFit(font: Font, text: String, maxWidth: Int): String {
        if (font.width(text) <= maxWidth) return text
        var s = text
        while (s.length > 1 && font.width("…$s") > maxWidth) {
            s = s.drop(1)
        }
        return "…$s"
    }

    private fun trimEndToFit(font: Font, text: String, maxWidth: Int): String {
        if (font.width(text) <= maxWidth) return text
        var s = text
        while (s.length > 1 && font.width("$s…") > maxWidth) {
            s = s.dropLast(1)
        }
        return "$s…"
    }
}
