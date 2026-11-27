package dev.vibetranslate.common.ux

import com.mojang.blaze3d.platform.InputConstants
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.hook.InboundChatHook
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.glossary.AnnotationKind
import dev.vibetranslate.core.glossary.ResolvedTerm
import dev.vibetranslate.core.glossary.VoteDirection
import dev.vibetranslate.core.ux.HighlightSource
import dev.vibetranslate.core.ux.HighlightedSpan
import dev.vibetranslate.core.ux.TermHighlightScanner
import dev.vibetranslate.core.ux.WordBoundarySnapper
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.network.chat.Component
import net.minecraft.util.FormattedCharSequence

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
    private var popover: InlineInputPopoverState? = null
    private var pinnedCard: PinnedInspectCardState? = null
    private var clickableRects: List<ClickableRect> = emptyList()
    private var activeCardBounds: IntArray? = null // [x1, y1, x2, y2]
    private var activePopoverBounds: IntArray? = null // [x1, y1, x2, y2]

    private var frozenTooltip: FrozenTooltipSnapshot? = null
    private var lastLiveTooltipLines: List<Component> = emptyList()
    private var lastLiveTooltipAnchorX: Int = 0
    private var lastLiveTooltipAnchorY: Int = 0
    private var lastLiveTooltipTimestampMs: Long = 0L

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
        popover = null
        pinnedCard = null
        clickableRects = emptyList()
        activeCardBounds = null
        activePopoverBounds = null
        frozenTooltip = null
        lastLiveTooltipLines = emptyList()
    }

    // -------------------------------------------------------------------------
    // Container Screen Frozen Tooltip Capture & Lifecycle
    // -------------------------------------------------------------------------

    /**
     * Called at `AbstractContainerScreen#extractTooltip` / `renderTooltip` HEAD.
     * Returns `true` when the tooltip is frozen and vanilla moving tooltip rendering should be cancelled.
     */
    fun onContainerTooltipFrame(
        rawLines: List<Component>?,
        mouseX: Int,
        mouseY: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): Boolean {
        val altDown = PlatformInputBridge.isAltDown()
        val font = Minecraft.getInstance()?.font ?: return false

        if (!rawLines.isNullOrEmpty() && frozenTooltip == null) {
            lastLiveTooltipLines = ArrayList(rawLines)
            lastLiveTooltipAnchorX = mouseX
            lastLiveTooltipAnchorY = mouseY
            lastLiveTooltipTimestampMs = System.currentTimeMillis()
        }

        val shouldStayFrozen = altDown || popover != null || pinnedCard != null || dragState != null
        if (!shouldStayFrozen) {
            frozenTooltip = null
            return false
        }

        if (frozenTooltip == null) {
            val freshLines = when {
                !rawLines.isNullOrEmpty() -> rawLines
                System.currentTimeMillis() - lastLiveTooltipTimestampMs <= 400L && lastLiveTooltipLines.isNotEmpty() ->
                    lastLiveTooltipLines
                else -> return false
            }
            val ax = if (!rawLines.isNullOrEmpty()) mouseX else lastLiveTooltipAnchorX
            val ay = if (!rawLines.isNullOrEmpty()) mouseY else lastLiveTooltipAnchorY
            frozenTooltip = computeFrozenTooltipBox(freshLines, ax, ay, screenWidth, screenHeight, font)
        }

        return frozenTooltip != null
    }

    private fun computeFrozenTooltipBox(
        lines: List<Component>,
        anchorX: Int,
        anchorY: Int,
        screenWidth: Int,
        screenHeight: Int,
        font: Font,
    ): FrozenTooltipSnapshot {
        var maxLineW = 80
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
        if (!altDown && !isKeepOriginalPeekActive()) {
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
        if (!altDown && !isKeepOriginalPeekActive()) {
            activeSurfaceLines = emptyList()
            clickableRects = emptyList()
            renderToastIfActive(painter, screenWidth, screenHeight)
            return
        }

        val mc = Minecraft.getInstance() ?: return
        val font = mc.font ?: return
        val chatBridge = InboundChatHook.resolveChatBridge(mc) ?: return
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val targetLang = ClientSessionRuntime.profiler.preferredLanguage()

        val trimmed = chatBridge.`vibetranslate$getTrimmedMessages`()
        val scrollPos = chatBridge.`vibetranslate$getChatScrollbarPos`().coerceAtLeast(0)
        val scale = chatBridge.`vibetranslate$getChatScale`().coerceIn(0.1, 1.0)
        val lineHeight = chatBridge.`vibetranslate$getChatLineHeight`().coerceAtLeast(8)
        val linesPerPage = chatBridge.`vibetranslate$getChatLinesPerPage`().coerceIn(1, 32)
        val baseY = screenHeight - 40
        val leftX = 4

        val builtLines = ArrayList<RenderedTextLine>()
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
        activeSurfaceLines = builtLines

        // Subtle Alt-Inspect micro hint pill near top-left of chat area
        val hintText = Component.literal("ALT 划词标注中 · 拖拽框选词语 / 点击高亮词查看投票").withStyle(ChatFormatting.AQUA)
        val hintW = font.width(hintText) + 10
        val hintY = (baseY - (visibleCount.coerceAtLeast(1) * lineHeight * scale).toInt() - 16).coerceAtLeast(6)
        painter.fillRect(leftX, hintY, leftX + hintW, hintY + 12, 0xCC111827.toInt())
        drawBorderOnly(painter, leftX, hintY, leftX + hintW, hintY + 12, 0x9938E8C6.toInt())
        painter.drawText(font, hintText, leftX + 5, hintY + 2, 0xFF8BE9FD.toInt())

        renderSharedInteractiveLayers(painter, font, screenWidth, screenHeight, mouseX, mouseY)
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

        // 1. Check clickable buttons inside open popover or inspect card first
        if (button == 0) {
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

        if (!PlatformInputBridge.isAltDown() && frozenTooltip == null) {
            return false
        }

        if (button != 0) return false

        // 4. Hit-test active lines: start smart word-boundary drag (or pin clicked highlight on release)
        val hit = hitTestLineAndChar(mx, my)
        if (hit != null) {
            pinnedCard = null
            val (lineIdx, charIdx) = hit
            val line = activeSurfaceLines[lineIdx]
            val snapped = WordBoundarySnapper.snapDragSelection(line.plainText, charIdx, charIdx)
            dragState = DragSelectionState(
                lineIndex = lineIdx,
                anchorCharIndex = charIdx,
                currentCharIndex = charIdx,
                snapped = snapped,
            )
            return true
        }

        // Clicked outside while pinned/frozen
        if (pinnedCard != null) {
            pinnedCard = null
            return true
        }
        return false
    }

    fun onMouseDragged(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val current = dragState ?: return false
        if (button != 0) return false
        val line = activeSurfaceLines.getOrNull(current.lineIndex) ?: return false

        val charIdx = pixelXToCharIndex(line, mouseX.toInt())
        val snapped = WordBoundarySnapper.snapDragSelection(line.plainText, current.anchorCharIndex, charIdx)
        dragState = current.copy(currentCharIndex = charIdx, snapped = snapped)
        return true
    }

    fun onMouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val finished = dragState ?: return false
        if (button != 0) return false
        dragState = null

        val line = activeSurfaceLines.getOrNull(finished.lineIndex) ?: return true
        val mx = mouseX.toInt()
        val my = mouseY.toInt()

        val wasSimpleClick = kotlin.math.abs(finished.currentCharIndex - finished.anchorCharIndex) <= 1
        if (wasSimpleClick) {
            // Single click on a highlighted term -> open its inspect & voting card!
            val clickedHighlight = findHighlightAtChar(line, finished.anchorCharIndex)
            if (clickedHighlight != null) {
                val (hx1, _) = spanPixelRange(line, clickedHighlight.startIndex, clickedHighlight.endIndexExclusive)
                pinnedCard = PinnedInspectCardState(
                    span = clickedHighlight,
                    anchorX = hx1,
                    anchorY = line.y,
                )
                return true
            }
        }

        val snapped = finished.snapped ?: return true
        val (sx1, _) = spanPixelRange(line, snapped.startIndex, snapped.endIndexExclusive)
        openInlinePopover(
            term = snapped.selectedText,
            anchorX = sx1.coerceAtLeast(mx - 20),
            anchorY = line.y.coerceAtMost(my),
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

        // 1. Active Drag Selection glowing outline border
        val activeDrag = dragState
        if (activeDrag != null) {
            val line = activeSurfaceLines.getOrNull(activeDrag.lineIndex)
            val snapped = activeDrag.snapped
            if (line != null && snapped != null) {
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
            val minPx = line.x + (line.minVisualX * line.scale).toInt() - 2
            val maxPx = line.x + (line.maxVisualX * line.scale).toInt() + 4
            if (mouseY in (line.y - 1)..(line.y + line.height) && mouseX in minPx..maxPx) {
                val charIdx = pixelXToCharIndex(line, mouseX)
                return idx to charIdx
            }
        }
        return null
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
