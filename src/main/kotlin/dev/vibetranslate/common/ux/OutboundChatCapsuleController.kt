package dev.vibetranslate.common.ux

import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.hook.InboundChatHook
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.auth.AuthEndpoints
import dev.vibetranslate.core.auth.AuthProviderId
import dev.vibetranslate.core.auth.LoopbackPkceAuthenticator
import dev.vibetranslate.core.boundary.BoundaryState
import dev.vibetranslate.core.diag.DiagnosticsEventCategory
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.OutboundPolicy
import dev.vibetranslate.core.model.VibeTone
import dev.vibetranslate.core.pipeline.GamerSlangGlossary
import dev.vibetranslate.core.provider.ProviderBatchRequest
import dev.vibetranslate.core.ux.DraftEscapeHatch
import dev.vibetranslate.core.ux.OutboundDraftAnalyzer
import dev.vibetranslate.core.ux.SplashCommandCategory
import dev.vibetranslate.core.ux.SplashCommandEntry
import dev.vibetranslate.core.ux.SplashCommandId
import dev.vibetranslate.core.ux.SplashCommandPaletteStateMachine
import dev.vibetranslate.core.ux.TripleSpaceDetector
import dev.vibetranslate.core.vibe.CommandIntentContext
import dev.vibetranslate.core.vibe.FastLanguageDetector
import dev.vibetranslate.core.vibe.OutboundAction
import dev.vibetranslate.core.vibe.OutboundContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.ChatScreen
import net.minecraft.network.chat.Component

/**
 * In-Place Chat Micro-Interaction & Splash Command Panel Controller:
 * 1. Single-backtick `` ` `` single-message escape hatch (sends untranslated once).
 * 2. 450ms sliding-window Triple-Space shortcut -> summons the sleek **Splash Command Panel**:
 *    - Pre-typed keyword (e.g. `diag` + `Space × 3`) jumps directly to that command so `Enter` runs it immediately.
 *    - Continuing to type normal chat text right after `Space × 3` auto-hides the panel seamlessly.
 *    - Pausing, tapping `Space`, or pressing `↑`/`↓` locks the panel open; typing filters commands, `Esc` cancels.
 * 3. First-conflict Outbound Policy Capsule Bar (`[1] ALWAYS · [2] CONTEXTUAL · [3] NEVER`).
 * 4. Clickable Developer Mode Quick-Action Toolbar above the chat box when Developer Mode (`dev`) is active.
 */
object OutboundChatCapsuleController {

    private sealed interface ClickAction {
        data class SelectPolicy(val policy: OutboundPolicy) : ClickAction
        data class ExecuteSplashCommand(val entry: SplashCommandEntry) : ClickAction
        data object TriggerJevIntentRouting : ClickAction
        data object ToggleSplashFromBadge : ClickAction
        data object OpenDevPanel : ClickAction
        data object QuickExportDiag : ClickAction
        data object QuickToggleTrace : ClickAction
        data object QuickProbe : ClickAction
        data object QuickClearCache : ClickAction
        data object ExitDevMode : ClickAction
    }

    private data class HitBox(
        val action: ClickAction,
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val hoverIndex: Int = -1,
    )

    interface CapsulePainter {
        fun fillRect(x1: Int, y1: Int, x2: Int, y2: Int, argb: Int)
        fun drawText(font: Font, text: Component, x: Int, y: Int, argb: Int)
    }

    private const val MAX_VISIBLE_COMMANDS = 9

    private val tripleSpaceDetector = TripleSpaceDetector(windowMillis = 450L)
    private val palette = SplashCommandPaletteStateMachine(idlePromoteMillis = 380L)

    @Volatile
    private var jevIntentRoutingInProgress: Boolean = false

    @Volatile
    private var jevIntentStatusHint: String? = null

    @Volatile
    private var jevIntentRequestSeq: Long = 0L

    @Volatile
    private var activeChatInput: EditBox? = null

    @Volatile
    private var conflictCapsuleVisible: Boolean = false

    @Volatile
    private var interceptedDraftPendingSend: String? = null

    @Volatile
    private var interceptedCommandPrefix: String = ""

    @Volatile
    private var bypassNextHandleInput: Boolean = false

    @Volatile
    private var translatingStatusText: String? = null

    @Volatile
    private var pkceInProgress: Boolean = false

    @Volatile
    private var suppressNextSpaceCharUntilMs: Long = 0L

    @Volatile
    private var capturedTokenForEscRestore: String? = null

    @Volatile
    private var paletteScrollTop: Int = 0

    private var currentHitBoxes: List<HitBox> = emptyList()
    private var panelBounds: IntArray? = null // [x1, y1, x2, y2]

    fun onChatScreenClosed() {
        activeChatInput = null
        conflictCapsuleVisible = false
        interceptedDraftPendingSend = null
        interceptedCommandPrefix = ""
        capturedTokenForEscRestore = null
        paletteScrollTop = 0
        currentHitBoxes = emptyList()
        panelBounds = null
        palette.close()
        jevIntentRoutingInProgress = false
        jevIntentStatusHint = null
        jevIntentRequestSeq++
        tripleSpaceDetector.reset()
    }

    /**
     * Called from `EditBoxImeMixin#charTyped` before characters reach Minecraft's chat `EditBox`.
     * Returns `true` when the character is consumed by the Splash Command Panel filter (or stray trigger space).
     */
    fun onEditBoxCharTyped(editBox: EditBox, ch: Char): Boolean {
        if (editBox !== activeChatInput) return false

        val now = System.currentTimeMillis()
        if (ch == ' ' && now <= suppressNextSpaceCharUntilMs) {
            return true
        }

        if (!palette.isOpen) return false

        if (ch == ' ') {
            // Space is already handled in onKeyPressed; swallow the companion charTyped event
            return true
        }

        return when (palette.onCharTyped(ch)) {
            SplashCommandPaletteStateMachine.CharResult.NOT_OPEN -> false
            SplashCommandPaletteStateMachine.CharResult.HIDE_AND_PASS_TO_CHAT -> {
                capturedTokenForEscRestore = null
                false
            }
            SplashCommandPaletteStateMachine.CharResult.CONSUMED_BY_FILTER -> {
                capturedTokenForEscRestore = null
                jevIntentStatusHint = null
                jevIntentRoutingInProgress = false
                syncScrollToSelection()
                true
            }
        }
    }

    fun onKeyPressed(screen: ChatScreen, inputBox: EditBox?, keyCode: Int): Boolean {
        if (inputBox == null) return false
        activeChatInput = inputBox

        // 1. Splash Command Panel keyboard handling
        if (palette.isOpen) {
            palette.tickAutoPromote()
            when {
                keyCode == PlatformInputBridge.KEY_ESCAPE -> {
                    val restore = capturedTokenForEscRestore
                    capturedTokenForEscRestore = null
                    palette.onEscapePressed()
                    if (!restore.isNullOrEmpty() && inputBox.value.isEmpty()) {
                        inputBox.value = restore
                        inputBox.cursorPosition = restore.length
                    }
                    return true
                }
                keyCode == PlatformInputBridge.KEY_UP -> {
                    palette.onNavigateUp()
                    syncScrollToSelection()
                    return true
                }
                keyCode == PlatformInputBridge.KEY_DOWN || keyCode == PlatformInputBridge.KEY_TAB -> {
                    palette.onNavigateDown()
                    syncScrollToSelection()
                    return true
                }
                keyCode == PlatformInputBridge.KEY_SPACE -> {
                    suppressNextSpaceCharUntilMs = System.currentTimeMillis() + 80L
                    palette.onSpacePressed()
                    syncScrollToSelection()
                    return true
                }
                keyCode == PlatformInputBridge.KEY_BACKSPACE -> {
                    val consumed = palette.onBackspacePressed()
                    if (consumed) {
                        capturedTokenForEscRestore = null
                        jevIntentStatusHint = null
                        jevIntentRoutingInProgress = false
                        syncScrollToSelection()
                    }
                    return consumed
                }
                PlatformInputBridge.isEnterKey(keyCode) -> {
                    if (palette.filteredCommands.isEmpty()) {
                        val q = palette.filterQuery.trim()
                        if (q.isNotEmpty() && !jevIntentRoutingInProgress) {
                            triggerJevIntentRouting(q)
                        }
                        return true
                    }
                    val chosen = palette.confirmSelection()
                    capturedTokenForEscRestore = null
                    jevIntentStatusHint = null
                    jevIntentRoutingInProgress = false
                    if (chosen != null) {
                        executeSplashCommand(screen, inputBox, chosen)
                        return true
                    }
                    return true
                }
            }
            // Other keys (printable chars) flow through to onEditBoxCharTyped where PEEKING hides or FOCUSED filters.
            return false
        }

        // 2. First-conflict outbound policy capsule shortcuts: [1], [2], [3], [ESC]
        if (conflictCapsuleVisible) {
            when (keyCode) {
                PlatformInputBridge.KEY_1 -> {
                    applyPolicySelection(screen, inputBox, OutboundPolicy.ALWAYS)
                    return true
                }
                PlatformInputBridge.KEY_2 -> {
                    applyPolicySelection(screen, inputBox, OutboundPolicy.CONTEXTUAL)
                    return true
                }
                PlatformInputBridge.KEY_3 -> {
                    applyPolicySelection(screen, inputBox, OutboundPolicy.NEVER)
                    return true
                }
                PlatformInputBridge.KEY_ESCAPE -> {
                    conflictCapsuleVisible = false
                    interceptedDraftPendingSend = null
                    return true
                }
            }
        }

        // 3. 450ms Triple-Space detection (with IME preedit guard) -> summon Splash Command Panel!
        if (keyCode == PlatformInputBridge.KEY_SPACE) {
            val imeActive = PlatformInputBridge.isImeComposing(inputBox)
            if (tripleSpaceDetector.onSpacePressed(isImeComposing = imeActive)) {
                suppressNextSpaceCharUntilMs = System.currentTimeMillis() + 80L
                val currentVal = inputBox.value
                val cursor = inputBox.cursorPosition
                val (cleaned, newCursor) = tripleSpaceDetector.stripMisTypedSpaces(currentVal, cursor, maxSpaces = 3)
                if (cleaned != currentVal) {
                    inputBox.value = cleaned
                    inputBox.cursorPosition = newCursor
                }
                conflictCapsuleVisible = false
                val outcome = palette.openFromTripleSpace(cleaned)
                paletteScrollTop = 0
                if (outcome.matchedPreTypedCommand) {
                    capturedTokenForEscRestore = outcome.capturedToken
                    inputBox.value = ""
                    inputBox.cursorPosition = 0
                } else {
                    capturedTokenForEscRestore = null
                }
                return true
            }
            return false
        }

        // 4. Enter submission interception
        if (PlatformInputBridge.isEnterKey(keyCode)) {
            tripleSpaceDetector.reset()
            return handleEnterSubmission(screen, inputBox)
        }

        tripleSpaceDetector.onNonSpaceKeyPressed()
        return false
    }

    fun onMouseScrolled(mouseX: Double, mouseY: Double, deltaY: Double): Boolean {
        if (!palette.isOpen) return false
        val bounds = panelBounds ?: return false
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        if (mx !in bounds[0]..bounds[2] || my !in bounds[1]..bounds[3]) return false

        if (deltaY > 0.0) {
            palette.onNavigateUp()
        } else if (deltaY < 0.0) {
            palette.onNavigateDown()
        }
        syncScrollToSelection()
        return true
    }

    fun onMouseClicked(screen: ChatScreen, inputBox: EditBox?, mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (inputBox != null) activeChatInput = inputBox
        if (button != 0 || inputBox == null) return false

        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        val hit = currentHitBoxes.lastOrNull { box ->
            mx in box.x1..box.x2 && my in box.y1..box.y2
        }

        if (hit == null) {
            // Clicking outside the Splash Command Panel dismisses it cleanly
            if (palette.isOpen) {
                val bounds = panelBounds
                if (bounds == null || mx !in bounds[0]..bounds[2] || my !in bounds[1]..bounds[3]) {
                    palette.close()
                    capturedTokenForEscRestore = null
                }
            }
            return false
        }

        when (val act = hit.action) {
            is ClickAction.SelectPolicy -> applyPolicySelection(screen, inputBox, act.policy)
            is ClickAction.ExecuteSplashCommand -> {
                palette.close()
                capturedTokenForEscRestore = null
                jevIntentStatusHint = null
                jevIntentRoutingInProgress = false
                executeSplashCommand(screen, inputBox, act.entry)
            }
            ClickAction.TriggerJevIntentRouting -> {
                val q = palette.filterQuery.trim()
                if (q.isNotEmpty() && !jevIntentRoutingInProgress) {
                    triggerJevIntentRouting(q)
                }
            }
            ClickAction.ToggleSplashFromBadge -> {
                if (palette.isOpen) {
                    palette.close()
                } else {
                    conflictCapsuleVisible = false
                    palette.openFromTripleSpace("")
                    palette.onSpacePressed() // Lock directly into FOCUSED mode when clicked via badge
                    paletteScrollTop = 0
                }
            }
            ClickAction.OpenDevPanel -> {
                palette.close()
                DeveloperDiagnosticsScreen.openOnMainThread()
            }
            ClickAction.QuickExportDiag -> {
                palette.close()
                triggerExportDiagnosticsAndReveal()
            }
            ClickAction.QuickToggleTrace -> toggleLiveTrace()
            ClickAction.QuickProbe -> triggerConnectivityProbe()
            ClickAction.QuickClearCache -> {
                ClientSessionRuntime.clearAllVolatileCaches()
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] 已清空 L1 内存缓存与资源包覆盖。").withStyle(ChatFormatting.GREEN),
                )
            }
            ClickAction.ExitDevMode -> {
                ClientSessionRuntime.developerModeEnabled = false
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] 已退出开发者模式。").withStyle(ChatFormatting.GRAY),
                )
            }
        }
        return true
    }

    fun renderOverlay(
        inputBox: EditBox?,
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
        painter: CapsulePainter,
    ) {
        if (inputBox != null) activeChatInput = inputBox
        InboundChatHook.syncChatAltPeek()
        val mc = Minecraft.getInstance()
        val font = mc.font ?: return

        val boxes = ArrayList<HitBox>()
        panelBounds = null

        // 0. Live Outbound Language Indicator Badge at the far left of the chat input bar
        var badgeHoverTooltip: String? = null
        if (inputBox != null) {
            badgeHoverTooltip = renderOutboundLanguageBadge(
                font = font,
                inputBox = inputBox,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                mouseX = mouseX,
                mouseY = mouseY,
                painter = painter,
                boxes = boxes,
            )
        }

        var anchorBottomY = screenHeight - 16

        // 1. Developer Mode Clickable Quick-Action Toolbar (always right above chat input when Dev Mode is ON)
        if (ClientSessionRuntime.developerModeEnabled) {
            anchorBottomY = renderDeveloperQuickBar(font, screenWidth, anchorBottomY, mouseX, mouseY, painter, boxes) - 3
        }

        // 2. Translating status pill (if active and no panel/capsule open)
        val status = translatingStatusText
        if (status != null && !palette.isOpen && !conflictCapsuleVisible) {
            val comp = Component.literal("✦ $status")
            val w = font.width(comp) + 14
            val barTop = anchorBottomY - 15
            painter.fillRect(4, barTop, 4 + w, anchorBottomY, 0xD80D1522.toInt())
            painter.fillRect(4, barTop, 4 + w, barTop + 1, 0xAA38BDF8.toInt())
            painter.drawText(font, comp, 10, barTop + 4, 0xFF7DD3FC.toInt())
            currentHitBoxes = boxes
            return
        }

        // 3. Triple-Space Splash Command Panel (polished translucent command palette)
        if (palette.isOpen) {
            palette.tickAutoPromote()
            renderSplashCommandPanel(font, screenWidth, anchorBottomY, mouseX, mouseY, painter, boxes)
            currentHitBoxes = boxes
            return
        }

        // 4. First-conflict Outbound Policy Capsule Bar (minimal inline 3-choice bar)
        if (conflictCapsuleVisible) {
            renderConflictPolicyCapsule(font, screenWidth, anchorBottomY, mouseX, mouseY, painter, boxes)
            currentHitBoxes = boxes
            return
        }

        // 5. Badge hover tooltip (when hovering the left language indicator badge)
        if (badgeHoverTooltip != null) {
            val tipComp = Component.literal(trimToWidth(font, badgeHoverTooltip, screenWidth - 16))
            val tipW = font.width(tipComp) + 12
            val tipTop = anchorBottomY - 14
            painter.fillRect(4, tipTop, 4 + tipW, anchorBottomY, 0xE60B1220.toInt())
            painter.fillRect(4, tipTop, 4 + tipW, tipTop + 1, 0xAA38BDF8.toInt())
            painter.drawText(font, tipComp, 10, tipTop + 3, 0xFFE2E8F0.toInt())
        }

        currentHitBoxes = boxes
    }

    private fun renderOutboundLanguageBadge(
        font: Font,
        inputBox: EditBox,
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
        painter: CapsulePainter,
        boxes: MutableList<HitBox>,
    ): String? {
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val preview = OutboundDraftAnalyzer.previewBadge(
            rawDraft = inputBox.value,
            isBoundaryDormant = boundary.isDormant,
            boundaryDominantLang = boundary.dominantLanguage,
            outboundPolicy = boundary.outboundPolicy,
            userPreferredLang = ClientSessionRuntime.profiler.preferredLanguage(),
        )

        val badgeLabel = preview.label
        val badgeW = (font.width(badgeLabel) + 8).coerceIn(26, 58)
        val x1 = 2
        val x2 = x1 + badgeW
        val y1 = screenHeight - 14
        val y2 = screenHeight - 2

        // Neatly offset the chat EditBox to the right of our indicator badge so text/cursor never overlap
        val desiredInputX = x2 + 4
        val desiredInputW = (screenWidth - desiredInputX - 4).coerceAtLeast(60)
        if (inputBox.x != desiredInputX) {
            inputBox.x = desiredInputX
        }
        if (inputBox.width != desiredInputW) {
            inputBox.width = desiredInputW
        }

        val hovered = mouseX in x1..x2 && mouseY in y1..y2
        val (bgColor, accentColor, textColor) = when (preview.tone) {
            OutboundDraftAnalyzer.BadgeTone.TRANSLATE -> Triple(
                if (hovered) 0xEE047857.toInt() else 0xDD065F46.toInt(),
                0xFF34D399.toInt(),
                0xFFECFDF5.toInt(),
            )
            OutboundDraftAnalyzer.BadgeTone.CONTEXTUAL -> Triple(
                if (hovered) 0xEE0369A1.toInt() else 0xDD0C4A6E.toInt(),
                0xFF38BDF8.toInt(),
                0xFFE0F2FE.toInt(),
            )
            OutboundDraftAnalyzer.BadgeTone.ASK -> Triple(
                if (hovered) 0xEEB45309.toInt() else 0xDD78350F.toInt(),
                0xFFFBBF24.toInt(),
                0xFFFEF3C7.toInt(),
            )
            OutboundDraftAnalyzer.BadgeTone.BYPASS -> Triple(
                if (hovered) 0xEE92400E.toInt() else 0xDD713F12.toInt(),
                0xFFFDE047.toInt(),
                0xFFFEF9C3.toInt(),
            )
            OutboundDraftAnalyzer.BadgeTone.ORIGINAL -> Triple(
                if (hovered) 0xEE334155.toInt() else 0xDD1E293B.toInt(),
                0xFF94A3B8.toInt(),
                0xFFE2E8F0.toInt(),
            )
            OutboundDraftAnalyzer.BadgeTone.COMMAND -> Triple(
                if (hovered) 0xEE1E293B.toInt() else 0xCC0F172A.toInt(),
                0xFF475569.toInt(),
                0xFF94A3B8.toInt(),
            )
        }

        painter.fillRect(x1, y1, x2, y2, bgColor)
        painter.fillRect(x1, y1, x1 + 2, y2, accentColor)
        val tw = font.width(badgeLabel)
        val tx = x1 + 2 + ((badgeW - 2 - tw) / 2).coerceAtLeast(2)
        painter.drawText(font, Component.literal(badgeLabel), tx, y1 + 2, textColor)
        boxes.add(HitBox(ClickAction.ToggleSplashFromBadge, x1, y1, x2, y2))

        return if (hovered) preview.tooltip else null
    }

    private fun renderDeveloperQuickBar(
        font: Font,
        screenWidth: Int,
        barBottom: Int,
        mouseX: Int,
        mouseY: Int,
        painter: CapsulePainter,
        boxes: MutableList<HitBox>,
    ): Int {
        val barTop = barBottom - 15
        val leftX = 4
        val traceOn = ClientSessionRuntime.diagnostics.liveTraceEnabled
        val probeBusy = ClientSessionRuntime.probeInProgress

        val devButtons: List<Triple<ClickAction, String, Boolean>> = listOf(
            Triple(ClickAction.OpenDevPanel, "⌘ Dev面板", true),
            Triple(ClickAction.QuickExportDiag, "📄 导出诊断", false),
            Triple(ClickAction.QuickToggleTrace, if (traceOn) "◉ Trace:ON" else "○ Trace", traceOn),
            Triple(ClickAction.QuickProbe, if (probeBusy) "⚡ 探测中..." else "⚡ 探测", false),
            Triple(ClickAction.QuickClearCache, "↺ 清缓存", false),
            Triple(ClickAction.ExitDevMode, "✕", false),
        )

        val badgeText = "DEV"
        val badgeW = font.width(badgeText) + 8
        var totalW = badgeW + 6
        for ((_, label, _) in devButtons) {
            totalW += font.width(label) + 12
        }
        val rightX = (leftX + totalW + 4).coerceAtMost(screenWidth - 4)

        painter.fillRect(leftX, barTop, rightX, barBottom, 0xDD0B1220.toInt())
        painter.fillRect(leftX, barTop, rightX, barTop + 1, 0x88F59E0B.toInt())

        // Amber DEV badge
        painter.fillRect(leftX + 3, barTop + 2, leftX + 3 + badgeW, barBottom - 2, 0xFF92400E.toInt())
        painter.drawText(font, Component.literal(badgeText), leftX + 7, barTop + 4, 0xFFFDE68A.toInt())

        var cx = leftX + badgeW + 7
        for ((action, label, highlighted) in devButtons) {
            val pw = font.width(label) + 8
            if (cx + pw > rightX - 2) break
            val hovered = mouseX in cx..(cx + pw) && mouseY in barTop..barBottom
            val bg = when {
                hovered -> 0xCC0284C7.toInt()
                highlighted -> 0x881D4ED8.toInt()
                else -> 0x551E293B.toInt()
            }
            val fg = when {
                hovered -> 0xFFFFFFFF.toInt()
                highlighted -> 0xFF93C5FD.toInt()
                else -> 0xFFCBD5E1.toInt()
            }
            painter.fillRect(cx, barTop + 2, cx + pw, barBottom - 2, bg)
            painter.drawText(font, Component.literal(label), cx + 4, barTop + 4, fg)
            boxes.add(HitBox(action, cx, barTop, cx + pw, barBottom))
            cx += pw + 4
        }

        return barTop
    }

    private fun renderSplashCommandPanel(
        font: Font,
        screenWidth: Int,
        anchorBottomY: Int,
        mouseX: Int,
        mouseY: Int,
        painter: CapsulePainter,
        boxes: MutableList<HitBox>,
    ) {
        val elapsedMs = (System.currentTimeMillis() - palette.openedAtMillis).coerceIn(0L, 120L)
        val t = elapsedMs / 120.0f
        val easeOut = 1.0f - (1.0f - t) * (1.0f - t)
        val slideOffset = ((1.0f - easeOut) * 7.0f).toInt()

        val items = palette.filteredCommands
        val visibleCount = items.size.coerceIn(1, MAX_VISIBLE_COMMANDS)
        val headerH = 20
        val rowH = 16
        val footerH = 14
        val panelW = 308.coerceAtMost(screenWidth - 12).coerceAtLeast(220)
        val panelH = headerH + visibleCount * rowH + footerH + 4

        val x1 = 6
        val y2 = (anchorBottomY - 2 + slideOffset).coerceAtMost(anchorBottomY + 6)
        val y1 = (y2 - panelH).coerceAtLeast(6)
        val x2 = x1 + panelW
        panelBounds = intArrayOf(x1, y1, x2, y2)

        // Drop shadow + outer subtle frame + deep glass slate body
        painter.fillRect(x1 - 2, y1 + 2, x2 + 3, y2 + 3, 0x55000000)
        painter.fillRect(x1 - 1, y1 - 1, x2 + 1, y2 + 1, 0xCC293B54.toInt())
        painter.fillRect(x1, y1, x2, y2, 0xF00B111E.toInt())

        // Dual-tone top accent stripe (Sky -> Indigo)
        val midX = x1 + panelW / 2
        painter.fillRect(x1, y1, midX, y1 + 2, 0xFF38BDF8.toInt())
        painter.fillRect(midX, y1, x2, y1 + 2, 0xFF818CF8.toInt())

        // Header bar
        painter.fillRect(x1, y1 + 2, x2, y1 + headerH, 0xDD111A2B.toInt())
        painter.fillRect(x1, y1 + headerH, x2, y1 + headerH + 1, 0x881E293B.toInt())

        val titleText = when {
            palette.isShowingJevRecommendations -> "⚡ Jev 推荐 · 「${palette.filterQuery}」"
            palette.filterQuery.isNotEmpty() -> "✦ > ${palette.filterQuery}_"
            palette.mode == SplashCommandPaletteStateMachine.Mode.PEEKING -> "✦ Vibe"
            else -> "✦ > 键入指令或自然语言..."
        }
        val titleColor = if (palette.isShowingJevRecommendations) 0xFFC084FC.toInt()
        else if (palette.filterQuery.isNotEmpty()) 0xFF7DD3FC.toInt() else 0xFFF1F5F9.toInt()
        painter.drawText(font, Component.literal(trimToWidth(font, titleText, panelW - 108)), x1 + 7, y1 + 7, titleColor)

        // Live boundary & Jev status pills on the right of the header
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val hasJev = ClientSessionRuntime.credentialStore.getValidToken(AuthProviderId.TOKENDANCE) != null
        val boundaryBadge = when (boundary.state) {
            BoundaryState.ACTIVE -> boundary.dominantLanguage
            BoundaryState.DORMANT -> "休眠"
            BoundaryState.PROBING -> "探测"
        }
        val boundaryColor = when (boundary.state) {
            BoundaryState.ACTIVE -> 0xFF4ADE80.toInt()
            BoundaryState.DORMANT -> 0xFF94A3B8.toInt()
            BoundaryState.PROBING -> 0xFFFBBF24.toInt()
        }
        val statusPill = if (hasJev) "⚡Jev·$boundaryBadge" else boundaryBadge
        val statusW = font.width(statusPill)
        val pillX1 = x2 - statusW - 10
        painter.fillRect(pillX1, y1 + 4, x2 - 5, y1 + headerH - 3, 0x88162338.toInt())
        painter.drawText(font, Component.literal(statusPill), pillX1 + 3, y1 + 7, boundaryColor)

        // Command list body (compact single-line rows with category pill + glyph + concise title + status + shortcut)
        val listTop = y1 + headerH + 2
        if (items.isEmpty()) {
            val ry1 = listTop
            val ry2 = ry1 + rowH - 1
            val hovered = mouseX in (x1 + 3)..(x2 - 3) && mouseY in ry1..ry2
            painter.fillRect(x1 + 3, ry1, x2 - 3, ry2, if (hovered) 0xDD271C44.toInt() else 0xCC1B1633.toInt())
            painter.fillRect(x1 + 3, ry1, x1 + 5, ry2, 0xFFC084FC.toInt())

            val fallbackBadge = if (hasJev) "Jev" else "智能"
            val badgeW = font.width(fallbackBadge) + 6
            painter.fillRect(x1 + 8, ry1 + 2, x1 + 8 + badgeW, ry1 + 13, 0x66A855F7)
            painter.drawText(font, Component.literal(fallbackBadge), x1 + 11, ry1 + 4, 0xFFE9D5FF.toInt())

            val msgText = when {
                jevIntentRoutingInProgress -> "正在理解「${palette.filterQuery}」..."
                jevIntentStatusHint != null -> jevIntentStatusHint!!
                hasJev -> "让 Jev 识别「${palette.filterQuery}」对应设置"
                else -> "意图匹配「${palette.filterQuery}」（连词元跳动可启用 Jev）"
            }
            val enterChip = "Enter"
            val enterW = font.width(enterChip) + 6
            val enterX1 = x2 - 7 - enterW
            if (!jevIntentRoutingInProgress) {
                painter.fillRect(enterX1, ry1 + 2, x2 - 7, ry1 + 13, 0x88581C87.toInt())
                painter.drawText(font, Component.literal(enterChip), enterX1 + 3, ry1 + 4, 0xFFF3E8FF.toInt())
            }
            val msgMaxW = (enterX1 - (x1 + 12 + badgeW) - 4).coerceAtLeast(60)
            painter.drawText(
                font,
                Component.literal(trimToWidth(font, msgText, msgMaxW)),
                x1 + 12 + badgeW,
                ry1 + 4,
                0xFFF5F3FF.toInt(),
            )
            boxes.add(HitBox(ClickAction.TriggerJevIntentRouting, x1 + 3, ry1, x2 - 3, ry2))
        } else {
            syncScrollToSelection()
            val endIdx = (paletteScrollTop + MAX_VISIBLE_COMMANDS).coerceAtMost(items.size)
            val currentPolicy = boundary.outboundPolicy
            val hasOr = ClientSessionRuntime.credentialStore.getValidToken(AuthProviderId.OPENROUTER) != null
            val traceOn = ClientSessionRuntime.diagnostics.liveTraceEnabled
            val p2pOn = ClientSessionRuntime.p2pMesh.isEnabled

            for (i in paletteScrollTop until endIdx) {
                val entry = items[i]
                val rowIdx = i - paletteScrollTop
                val ry1 = listTop + rowIdx * rowH
                val ry2 = ry1 + rowH - 1
                val hovered = mouseX in (x1 + 2)..(x2 - 2) && mouseY in ry1..ry2
                if (hovered && palette.selectedIndex != i) {
                    palette.onHoverIndex(i)
                }
                val selected = i == palette.selectedIndex

                if (selected) {
                    painter.fillRect(x1 + 3, ry1, x2 - 3, ry2, 0xDD172E4E.toInt())
                    painter.fillRect(x1 + 3, ry1, x1 + 5, ry2, 0xFF38BDF8.toInt())
                } else if (hovered) {
                    painter.fillRect(x1 + 3, ry1, x2 - 3, ry2, 0x661E293B)
                }

                // Compact color-coded Category Tag Badge + Icon
                val (catBg, catFg) = when (entry.category) {
                    SplashCommandCategory.POLICY -> 0x440EA5E9 to 0xFF7DD3FC.toInt()
                    SplashCommandCategory.MESH -> 0x4410B981 to 0xFF6EE7B7.toInt()
                    SplashCommandCategory.AUTH -> 0x44A855F7 to 0xFFD8B4FE.toInt()
                    SplashCommandCategory.DEV -> 0x4464748B to 0xFFCBD5E1.toInt()
                }
                val catLabel = entry.category.label
                val catW = font.width(catLabel) + 6
                val catX1 = x1 + 8
                painter.fillRect(catX1, ry1 + 2, catX1 + catW, ry1 + 13, catBg)
                painter.drawText(font, Component.literal(catLabel), catX1 + 3, ry1 + 4, catFg)

                val glyphX = catX1 + catW + 4
                painter.drawText(font, Component.literal(entry.glyph), glyphX, ry1 + 4, catFg)

                // Right-side confidence/state pill + shortcut chip
                val jevProb = palette.jevScoreFor(entry.id)
                val currentAltMode = ClientSessionRuntime.uxPreferences.altDisplayMode
                val stateTag: Pair<String, Int>? = when {
                    jevProb != null -> "${(jevProb * 100).toInt()}%" to 0xFFD8B4FE.toInt()
                    entry.id == SplashCommandId.POLICY_ALWAYS && currentPolicy == OutboundPolicy.ALWAYS -> "●" to 0xFF4ADE80.toInt()
                    entry.id == SplashCommandId.POLICY_CONTEXTUAL && currentPolicy == OutboundPolicy.CONTEXTUAL -> "●" to 0xFF4ADE80.toInt()
                    entry.id == SplashCommandId.POLICY_NEVER && currentPolicy == OutboundPolicy.NEVER -> "●" to 0xFF4ADE80.toInt()
                    entry.id == SplashCommandId.ALT_PEEK_ORIGINAL && currentAltMode == dev.vibetranslate.core.ux.AltDisplayMode.DEFAULT_TRANSLATED_ALT_ORIGINAL -> "●" to 0xFF4ADE80.toInt()
                    entry.id == SplashCommandId.ALT_PEEK_TRANSLATION && currentAltMode == dev.vibetranslate.core.ux.AltDisplayMode.DEFAULT_ORIGINAL_ALT_TRANSLATED -> "●" to 0xFF4ADE80.toInt()
                    entry.id == SplashCommandId.TOGGLE_P2P -> if (p2pOn) "ON" to 0xFF4ADE80.toInt() else "OFF" to 0xFF64748B.toInt()
                    entry.id == SplashCommandId.TOGGLE_TRACE -> if (traceOn) "ON" to 0xFF4ADE80.toInt() else "OFF" to 0xFF64748B.toInt()
                    entry.id == SplashCommandId.DEV_PANEL && ClientSessionRuntime.developerModeEnabled -> "DEV" to 0xFFFBBF24.toInt()
                    entry.id == SplashCommandId.LOGIN_TOKENDANCE -> if (hasJev) "已连" to 0xFF4ADE80.toInt() else "免费" to 0xFFC084FC.toInt()
                    entry.id == SplashCommandId.LOGIN_OPENROUTER -> if (hasOr) "已连" to 0xFF4ADE80.toInt() else ":free" to 0xFF94A3B8.toInt()
                    else -> null
                }

                var rightCursor = x2 - 7
                val kwChip = entry.keyword
                val kwW = font.width(kwChip) + 6
                painter.fillRect(rightCursor - kwW, ry1 + 2, rightCursor, ry1 + 13, 0x881E293B.toInt())
                painter.drawText(
                    font,
                    Component.literal(kwChip),
                    rightCursor - kwW + 3,
                    ry1 + 4,
                    if (selected) 0xFFBAE6FD.toInt() else 0xFF94A3B8.toInt(),
                )
                rightCursor -= kwW + 4

                if (stateTag != null) {
                    val tagW = font.width(stateTag.first) + 6
                    painter.fillRect(rightCursor - tagW, ry1 + 2, rightCursor, ry1 + 13, if (jevProb != null) 0x66581C87 else 0x660F172A)
                    painter.drawText(font, Component.literal(stateTag.first), rightCursor - tagW + 3, ry1 + 4, stateTag.second)
                    rightCursor -= tagW + 4
                }

                val titleX = glyphX + 12
                val titleMaxW = (rightCursor - titleX - 2).coerceAtLeast(50)
                painter.drawText(
                    font,
                    Component.literal(trimToWidth(font, entry.title, titleMaxW)),
                    titleX,
                    ry1 + 4,
                    if (selected) 0xFFFFFFFF.toInt() else 0xFFE2E8F0.toInt(),
                )

                boxes.add(HitBox(ClickAction.ExecuteSplashCommand(entry), x1 + 3, ry1, x2 - 3, ry2, hoverIndex = i))
            }
        }

        // Footer bar
        val footerTop = y2 - footerH
        painter.fillRect(x1, footerTop, x2, footerTop + 1, 0x881E293B.toInt())
        painter.fillRect(x1, footerTop + 1, x2, y2, 0xDD090E19.toInt())
        val footerHint = when {
            palette.isShowingJevRecommendations -> "↑↓ 挑选推荐设置  Enter 执行  Esc 取消"
            items.isEmpty() -> "Enter 由 Jev 识别自然语言意图  Esc 取消"
            palette.mode == SplashCommandPaletteStateMachine.Mode.PEEKING -> "继续打字隐藏 · 空格锁定 · ↑↓选择 · 支持自然语言"
            else -> "↑↓ 选择  Enter 执行  直接打字可自然语言搜索"
        }
        painter.drawText(
            font,
            Component.literal(trimToWidth(font, footerHint, panelW - 40)),
            x1 + 7,
            footerTop + 3,
            0xFF64748B.toInt(),
        )
        if (items.isNotEmpty()) {
            val counter = "${palette.selectedIndex + 1}/${items.size}"
            val cw = font.width(counter)
            painter.drawText(font, Component.literal(counter), x2 - cw - 7, footerTop + 3, 0xFF94A3B8.toInt())
        }
    }

    private fun triggerJevIntentRouting(query: String) {
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val hasJev = ClientSessionRuntime.credentialStore.getValidToken(AuthProviderId.TOKENDANCE) != null
        val reqSeq = ++jevIntentRequestSeq
        jevIntentRoutingInProgress = true
        jevIntentStatusHint = null

        val ctx = CommandIntentContext(
            userQuery = query,
            currentPolicy = boundary.outboundPolicy.name.lowercase(),
            altDisplayMode = ClientSessionRuntime.uxPreferences.altDisplayMode.name.lowercase(),
            p2pEnabled = ClientSessionRuntime.p2pMesh.isEnabled,
            traceEnabled = ClientSessionRuntime.diagnostics.liveTraceEnabled,
            jevConnected = hasJev,
        )

        ClientSessionRuntime.scope.launch {
            val decision = runCatching {
                withTimeout(2_500L) {
                    ClientSessionRuntime.decisionEngine.routeCommandIntent(ctx)
                }
            }.getOrNull()

            Minecraft.getInstance().execute {
                if (reqSeq != jevIntentRequestSeq || !palette.isOpen) return@execute
                jevIntentRoutingInProgress = false
                val recs = decision?.candidates
                    .orEmpty()
                    .mapNotNull { cand ->
                        palette.findByActionKey(cand.actionKey)?.let { entry -> entry to cand.probability }
                    }
                if (recs.isNotEmpty()) {
                    palette.applyJevRecommendations(recs)
                    paletteScrollTop = 0
                    jevIntentStatusHint = null
                } else {
                    jevIntentStatusHint = "未识别到匹配设置，可换个说法再按 Enter"
                }
            }
        }
    }

    private fun renderConflictPolicyCapsule(
        font: Font,
        screenWidth: Int,
        barBottom: Int,
        mouseX: Int,
        mouseY: Int,
        painter: CapsulePainter,
        boxes: MutableList<HitBox>,
    ) {
        val barTop = barBottom - 15
        val leftX = 4
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val currentPolicy = boundary.outboundPolicy

        val promptComp = Component.literal("等等，你需不需要翻译？ ")
        val items = listOf(
            OutboundPolicy.ALWAYS to "[1] 这个服都翻译",
            OutboundPolicy.CONTEXTUAL to "[2] 看情况翻译",
            OutboundPolicy.NEVER to "[3] 都不翻译",
        )

        val paddingX = 6
        var cursorX = leftX + paddingX
        val promptWidth = font.width(promptComp)
        var totalWidth = paddingX + promptWidth + 4
        for ((_, label) in items) {
            totalWidth += font.width(label) + 12
        }
        val rightX = (leftX + totalWidth + paddingX).coerceAtMost(screenWidth - 4)

        painter.fillRect(leftX, barTop, rightX, barBottom, 0xE00E1420.toInt())
        painter.fillRect(leftX, barTop, rightX, barTop + 1, 0xAA38BDF8.toInt())
        painter.drawText(font, promptComp, cursorX, barTop + 4, 0xFFE2E8F0.toInt())
        cursorX += promptWidth + 4

        for ((policy, label) in items) {
            val pillW = font.width(label) + 8
            val pillX1 = cursorX
            val pillX2 = cursorX + pillW
            val hovered = mouseX in pillX1..pillX2 && mouseY in barTop..barBottom
            val selected = currentPolicy == policy

            val pillBg = when {
                hovered -> 0xCC0284C7.toInt()
                selected -> 0x881D4ED8.toInt()
                else -> 0x55262D3B.toInt()
            }
            val textColor = when {
                hovered -> 0xFFFFFFFF.toInt()
                selected -> 0xFF93C5FD.toInt()
                else -> 0xFFCBD5E1.toInt()
            }

            painter.fillRect(pillX1, barTop + 2, pillX2, barBottom - 2, pillBg)
            painter.drawText(font, Component.literal(label), pillX1 + 4, barTop + 4, textColor)
            boxes.add(HitBox(ClickAction.SelectPolicy(policy), pillX1, barTop, pillX2, barBottom))
            cursorX = pillX2 + 4
        }
    }

    private fun executeSplashCommand(screen: ChatScreen, inputBox: EditBox, entry: SplashCommandEntry) {
        ClientSessionRuntime.diagnostics.recordEvent(
            category = DiagnosticsEventCategory.UX,
            level = "INFO",
            summary = "Splash command executed: ${entry.keyword}",
        )
        when (entry.id) {
            SplashCommandId.DEV_PANEL -> {
                ClientSessionRuntime.developerModeEnabled = true
                DeveloperDiagnosticsScreen.openOnMainThread()
            }
            SplashCommandId.EXPORT_DIAG -> {
                triggerExportDiagnosticsAndReveal()
            }
            SplashCommandId.PROBE_NET -> {
                triggerConnectivityProbe()
            }
            SplashCommandId.TOGGLE_TRACE -> {
                toggleLiveTrace()
            }
            SplashCommandId.SHOW_STATUS -> {
                postStatusSummary()
            }
            SplashCommandId.POLICY_ALWAYS -> {
                applyPolicySelection(screen, inputBox, OutboundPolicy.ALWAYS)
            }
            SplashCommandId.POLICY_CONTEXTUAL -> {
                applyPolicySelection(screen, inputBox, OutboundPolicy.CONTEXTUAL)
            }
            SplashCommandId.POLICY_NEVER -> {
                applyPolicySelection(screen, inputBox, OutboundPolicy.NEVER)
            }
            SplashCommandId.ALT_PEEK_ORIGINAL -> {
                val cur = ClientSessionRuntime.uxPreferences
                ClientSessionRuntime.updateUxPreferences(
                    cur.copy(altDisplayMode = dev.vibetranslate.core.ux.AltDisplayMode.DEFAULT_TRANSLATED_ALT_ORIGINAL),
                )
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] 已切换为「默认译文 · 按住 Alt 看原文」模式。").withStyle(ChatFormatting.AQUA),
                )
            }
            SplashCommandId.ALT_PEEK_TRANSLATION -> {
                val cur = ClientSessionRuntime.uxPreferences
                ClientSessionRuntime.updateUxPreferences(
                    cur.copy(altDisplayMode = dev.vibetranslate.core.ux.AltDisplayMode.DEFAULT_ORIGINAL_ALT_TRANSLATED),
                )
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] 已切换为「默认原文 · 按住 Alt 看译文」模式（聊天原文可直接拖拽划词标注，双按 Alt 逻辑不变）。")
                        .withStyle(ChatFormatting.AQUA),
                )
            }
            SplashCommandId.LOGIN_TOKENDANCE -> {
                startPkceUpgradeFlow(AuthProviderId.TOKENDANCE)
            }
            SplashCommandId.LOGIN_OPENROUTER -> {
                startPkceUpgradeFlow(AuthProviderId.OPENROUTER)
            }
            SplashCommandId.LOGOUT_AUTH -> {
                ClientSessionRuntime.credentialStore.removeCredential(AuthProviderId.TOKENDANCE)
                ClientSessionRuntime.credentialStore.removeCredential(AuthProviderId.OPENROUTER)
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] 已清除本地 PKCE 登录凭证，回退至免登录 Tier 1 免费翻译源。")
                        .withStyle(ChatFormatting.GRAY),
                )
            }
            SplashCommandId.CLEAR_CACHE -> {
                ClientSessionRuntime.clearAllVolatileCaches()
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] 已清空 L1 内存翻译缓存与资源包覆盖。").withStyle(ChatFormatting.GREEN),
                )
            }
            SplashCommandId.TOGGLE_P2P -> {
                val nowEnabled = !ClientSessionRuntime.p2pMesh.isEnabled
                ClientSessionRuntime.p2pMesh.setEnabled(nowEnabled)
                val st = ClientSessionRuntime.p2pMesh.statusSnapshot()
                val detail = if (nowEnabled) {
                    "已开启同服 P2P 术语协作（节点=${st.connectedBroker ?: "后台连接中"}，同伴=${st.knownPeerCount}，UDP直连=${st.directUdpPeerCount}）"
                } else {
                    "已关闭 P2P 术语协作，当前仅使用本地词库与缓存。"
                }
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] $detail").withStyle(if (nowEnabled) ChatFormatting.AQUA else ChatFormatting.GRAY),
                )
            }
        }
    }

    private fun triggerExportDiagnosticsAndReveal() {
        InboundChatHook.postInternalSystemNotice(
            Component.literal("[Vibe] 正在生成脱敏诊断报告并打开文件夹...").withStyle(ChatFormatting.AQUA),
        )
        ClientSessionRuntime.exportDiagnosticsReportAsync(revealInOs = true) { path, revealed, err ->
            if (path != null) {
                val hint = if (revealed) "（已在资源管理器/访达中高亮定位）" else "（请手动打开该目录）"
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] 诊断报告已导出：$path $hint").withStyle(ChatFormatting.GREEN),
                )
            } else {
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] 导出诊断报告失败：${err ?: "未知错误"}").withStyle(ChatFormatting.RED),
                )
            }
        }
    }

    private fun triggerConnectivityProbe() {
        if (ClientSessionRuntime.probeInProgress) {
            InboundChatHook.postInternalSystemNotice(
                Component.literal("[Vibe] 正在执行连通性探测，请稍候...").withStyle(ChatFormatting.YELLOW),
            )
            return
        }
        InboundChatHook.postInternalSystemNotice(
            Component.literal("[Vibe] 开始探测代理、Bilibili 9B、Edge、Google 与词元跳动...").withStyle(ChatFormatting.AQUA),
        )
        ClientSessionRuntime.runConnectivityProbeAsync { results ->
            for (pr in results) {
                val icon = if (pr.ok) "✓" else "✕"
                val color = if (pr.ok) ChatFormatting.GREEN else ChatFormatting.RED
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe Probe] $icon ${pr.target} (${pr.latencyMs}ms): ${pr.detail}").withStyle(color),
                )
            }
        }
    }

    private fun toggleLiveTrace() {
        val next = !ClientSessionRuntime.diagnostics.liveTraceEnabled
        ClientSessionRuntime.diagnostics.liveTraceEnabled = next
        ClientSessionRuntime.diagnostics.recordEvent(
            category = DiagnosticsEventCategory.UX,
            level = "INFO",
            summary = "Live trace ${if (next) "ENABLED" else "DISABLED"}",
        )
        val msg = if (next) {
            "[Vibe] 已开启实时链路 Trace 日志（可在 logs/latest.log 或开发者面板实时查看）。"
        } else {
            "[Vibe] 已关闭实时链路 Trace 日志。"
        }
        InboundChatHook.postInternalSystemNotice(
            Component.literal(msg).withStyle(if (next) ChatFormatting.GREEN else ChatFormatting.GRAY),
        )
    }

    private fun postStatusSummary() {
        val env = ClientSessionRuntime.buildEnvironmentSnapshot()
        val b = env.activeBoundary
        val p2p = ClientSessionRuntime.p2pMesh.statusSnapshot()
        val p2pText = if (p2p.enabled) {
            "ON(${p2p.connectedBroker ?: "待连"}, 同伴=${p2p.knownPeerCount}, UDP=${p2p.directUdpPeerCount}, 收/发=${p2p.deltasReceived}/${p2p.deltasSent})"
        } else {
            "OFF"
        }
        val msg = "[Vibe] 界限=${b.boundaryId} | 状态=${b.state} | 主导=${b.dominantLanguage} | " +
            "画像=${env.preferredLanguage} | 策略=${b.outboundPolicy} | L1=${env.l1Entries} | " +
            "代理=${env.detectedProxy} | P2P=$p2pText | 词元跳动Jev=${env.tokenDanceConnected}"
        InboundChatHook.postInternalSystemNotice(Component.literal(msg).withStyle(ChatFormatting.AQUA))
    }

    private fun syncScrollToSelection() {
        val idx = palette.selectedIndex
        if (idx < paletteScrollTop) {
            paletteScrollTop = idx
        } else if (idx >= paletteScrollTop + MAX_VISIBLE_COMMANDS) {
            paletteScrollTop = idx - MAX_VISIBLE_COMMANDS + 1
        }
        val maxTop = (palette.filteredCommands.size - MAX_VISIBLE_COMMANDS).coerceAtLeast(0)
        paletteScrollTop = paletteScrollTop.coerceIn(0, maxTop)
    }

    private fun handleEnterSubmission(screen: ChatScreen, inputBox: EditBox): Boolean {
        if (bypassNextHandleInput) {
            bypassNextHandleInput = false
            return false
        }

        val rawDraft = inputBox.value
        val parsed = OutboundDraftAnalyzer.parse(rawDraft)
        val body = parsed.messageBody.trim()
        if (parsed.isCommandOnly || body.isEmpty()) {
            return false
        }

        // 1. Single-backtick escape hatch (`message or /msg Bob `message -> strip prefix and send untranslated once)
        if (parsed.isEscapeBypass) {
            ClientSessionRuntime.profiler.recordPlayerChatInput(body)
            val finalRaw = parsed.commandPrefix + body
            dispatchDirectChat(screen, finalRaw)
            return true
        }

        ClientSessionRuntime.profiler.recordPlayerChatInput(body)
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        if (boundary.isDormant || boundary.outboundPolicy == OutboundPolicy.NEVER) {
            return false
        }

        val draftDetection = FastLanguageDetector.detect(body)
        val dominantLang = boundary.dominantLanguage.takeIf { it != Languages.UNKNOWN } ?: Languages.EN

        if (draftDetection.language == Languages.UNKNOWN ||
            Languages.isSameLanguageFamily(draftDetection.language, dominantLang)
        ) {
            return false
        }

        return when (boundary.outboundPolicy) {
            OutboundPolicy.NEVER -> false
            OutboundPolicy.UNSET -> {
                interceptedDraftPendingSend = body
                interceptedCommandPrefix = parsed.commandPrefix
                conflictCapsuleVisible = true
                true
            }
            OutboundPolicy.ALWAYS -> {
                translateAndSendAsync(
                    draft = body,
                    commandPrefix = parsed.commandPrefix,
                    sourceLang = draftDetection.language,
                    targetLang = dominantLang,
                    vibeTone = VibeTone.CASUAL_GAMER,
                )
                closeChatScreen()
                true
            }
            OutboundPolicy.CONTEXTUAL -> {
                evaluateContextualAndDispatch(
                    draft = body,
                    commandPrefix = parsed.commandPrefix,
                    sourceLang = draftDetection.language,
                    dominantLang = dominantLang,
                    screen = screen,
                )
                true
            }
        }
    }

    private fun startPkceUpgradeFlow(preferredProvider: AuthProviderId?) {
        if (pkceInProgress) {
            InboundChatHook.postInternalSystemNotice(
                Component.literal("[Vibe] 正在等待浏览器完成 PKCE 授权（3分钟内有效）...").withStyle(ChatFormatting.YELLOW),
            )
            return
        }

        val chosenConfig = when (preferredProvider) {
            AuthProviderId.TOKENDANCE -> AuthEndpoints.TOKENDANCE_OAUTH
            AuthProviderId.OPENROUTER -> AuthEndpoints.OPENROUTER_OAUTH
            null -> if (AuthEndpoints.TOKENDANCE_OAUTH.isConfigured) {
                AuthEndpoints.TOKENDANCE_OAUTH
            } else {
                AuthEndpoints.OPENROUTER_OAUTH
            }
        }

        if (!chosenConfig.isConfigured) {
            InboundChatHook.postInternalSystemNotice(
                Component.literal("[Vibe] ${chosenConfig.displayName} OAuth 端点尚未配置，可继续使用内置免登录翻译源。")
                    .withStyle(ChatFormatting.YELLOW),
            )
            return
        }

        pkceInProgress = true
        InboundChatHook.postInternalSystemNotice(
            Component.literal("[Vibe] 正在唤起系统浏览器连接 ${chosenConfig.displayName} (OAuth 2.0 + S256 PKCE)...")
                .withStyle(ChatFormatting.AQUA),
        )

        ClientSessionRuntime.scope.launch {
            try {
                val outcome = ClientSessionRuntime.pkceAuthenticator.authenticate(chosenConfig) { authUrl ->
                    LoopbackPkceAuthenticator.openDefaultSystemBrowser(authUrl)
                }
                when (outcome) {
                    is LoopbackPkceAuthenticator.AuthOutcome.Success -> {
                        ClientSessionRuntime.diagnostics.recordEvent(
                            category = DiagnosticsEventCategory.AUTH,
                            level = "INFO",
                            summary = "PKCE connected: ${chosenConfig.providerId}",
                        )
                        val readyText = if (chosenConfig.providerId == AuthProviderId.TOKENDANCE) {
                            "[Vibe] 已连接词元跳动，System 1 (ateve-jev-v1 / bocha-jev-v1) 免费氛围决策已激活（正文翻译保持全免费源，绝不扣费）！"
                        } else {
                            "[Vibe] 已成功连接 ${chosenConfig.displayName} 免费润色通道！"
                        }
                        InboundChatHook.postInternalSystemNotice(
                            Component.literal(readyText).withStyle(ChatFormatting.GREEN),
                        )
                    }
                    is LoopbackPkceAuthenticator.AuthOutcome.EndpointNotConfigured -> {
                        InboundChatHook.postInternalSystemNotice(
                            Component.literal("[Vibe] ${outcome.providerName} OAuth 端点尚未配置。")
                                .withStyle(ChatFormatting.YELLOW),
                        )
                    }
                    is LoopbackPkceAuthenticator.AuthOutcome.Failed -> {
                        ClientSessionRuntime.diagnostics.recordEvent(
                            category = DiagnosticsEventCategory.AUTH,
                            level = "WARN",
                            summary = "PKCE failed: ${chosenConfig.providerId}",
                            detail = outcome.reason,
                        )
                        InboundChatHook.postInternalSystemNotice(
                            Component.literal("[Vibe] PKCE 授权未完成：${outcome.reason}（继续使用免登录瀑布流）")
                                .withStyle(ChatFormatting.GRAY),
                        )
                    }
                }
            } finally {
                pkceInProgress = false
            }
        }
    }

    private fun applyPolicySelection(screen: ChatScreen, inputBox: EditBox, chosen: OutboundPolicy) {
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        boundary.updateOutboundPolicy(chosen, ClientSessionRuntime.profiler.preferredLanguage())
        ClientSessionRuntime.persistBoundaryStateAsync(boundary)
        conflictCapsuleVisible = false

        val pending = interceptedDraftPendingSend
        val cmdPrefix = interceptedCommandPrefix
        interceptedDraftPendingSend = null
        interceptedCommandPrefix = ""

        val policyLabel = when (chosen) {
            OutboundPolicy.ALWAYS -> "这个服都翻译 (ALWAYS)"
            OutboundPolicy.CONTEXTUAL -> "看情况翻译 (CONTEXTUAL)"
            OutboundPolicy.NEVER -> "都不翻译 (NEVER)"
            OutboundPolicy.UNSET -> "未设置"
        }
        InboundChatHook.postInternalSystemNotice(
            Component.literal("[Vibe] 当前服务器发言策略已设为：$policyLabel").withStyle(ChatFormatting.GRAY),
        )

        if (pending.isNullOrBlank()) return

        val dominantLang = boundary.dominantLanguage.takeIf { it != Languages.UNKNOWN } ?: Languages.EN
        val srcLang = FastLanguageDetector.detect(pending).language.takeIf { it != Languages.UNKNOWN }
            ?: ClientSessionRuntime.profiler.preferredLanguage()

        when (chosen) {
            OutboundPolicy.NEVER -> dispatchDirectChat(screen, cmdPrefix + pending)
            OutboundPolicy.ALWAYS -> {
                inputBox.value = ""
                translateAndSendAsync(pending, cmdPrefix, srcLang, dominantLang, VibeTone.CASUAL_GAMER)
                closeChatScreen()
            }
            OutboundPolicy.CONTEXTUAL -> {
                evaluateContextualAndDispatch(pending, cmdPrefix, srcLang, dominantLang, screen, forceAutoWhenAmbiguous = true)
            }
            OutboundPolicy.UNSET -> Unit
        }
    }

    private fun evaluateContextualAndDispatch(
        draft: String,
        commandPrefix: String,
        sourceLang: String,
        dominantLang: String,
        screen: ChatScreen,
        forceAutoWhenAmbiguous: Boolean = false,
    ) {
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val recentChat = InboundChatHook.snapshotRecentChat()
        val userLang = ClientSessionRuntime.profiler.preferredLanguage()
        val capturedEpoch = ClientSessionRuntime.epochManager.currentEpoch()

        translatingStatusText = "正在感知语境..."
        ClientSessionRuntime.scope.launch {
            val decision = ClientSessionRuntime.decisionEngine.evaluateOutbound(
                OutboundContext(
                    draft = draft,
                    recentChatMessages = recentChat,
                    boundaryDominantLang = dominantLang,
                    boundaryArchetype = boundary.archetype,
                    userPrimaryLang = userLang,
                ),
            )
            translatingStatusText = null
            if (!ClientSessionRuntime.epochManager.isCallbackValid(capturedEpoch, boundary.key)) return@launch

            val mc = Minecraft.getInstance()
            when {
                decision.action == OutboundAction.AUTO_TRANSLATE || forceAutoWhenAmbiguous -> {
                    mc.execute { closeChatScreen() }
                    translateAndSendAsync(draft, commandPrefix, sourceLang, decision.targetLanguage, decision.vibeTone)
                }
                decision.action == OutboundAction.SEND_AS_IS -> {
                    mc.execute {
                        sendPacketOnMainThread(draft, commandPrefix = commandPrefix, addToHistory = true)
                        closeChatScreen()
                    }
                }
                else -> {
                    mc.execute {
                        interceptedDraftPendingSend = draft
                        interceptedCommandPrefix = commandPrefix
                        conflictCapsuleVisible = true
                        if (currentActiveScreen(mc) !== screen) {
                            sendPacketOnMainThread(draft, commandPrefix = commandPrefix, addToHistory = true)
                        }
                    }
                }
            }
        }
    }

    private fun translateAndSendAsync(
        draft: String,
        commandPrefix: String,
        sourceLang: String,
        targetLang: String,
        vibeTone: VibeTone,
    ) {
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val capturedEpoch = ClientSessionRuntime.epochManager.currentEpoch()
        val (masked, players) = ClientSessionRuntime.guard.shieldOnlinePlayers(draft)
        val boundaryHints = boundary.glossary.matchingEntriesForPrompt(listOf(masked))
        val glossaryHints = GamerSlangGlossary.matchHints(
            texts = listOf(masked),
            sourceLang = sourceLang,
            targetLang = targetLang,
            boundaryHints = boundaryHints,
        )

        ClientSessionRuntime.scope.launch {
            val finalMessage = runCatching {
                withTimeout(3_500L) {
                    val res = ClientSessionRuntime.waterfallRouter.translateBatch(
                        ProviderBatchRequest(
                            texts = listOf(masked),
                            sourceLang = sourceLang,
                            targetLang = targetLang,
                            archetype = boundary.archetype,
                            vibeTone = vibeTone,
                            glossaryHints = glossaryHints,
                        ),
                    )
                    ClientSessionRuntime.guard.restorePlayers(res.translations.first(), players)
                }
            }.getOrDefault(draft)

            if (!ClientSessionRuntime.epochManager.isCallbackValid(capturedEpoch, boundary.key)) return@launch
            Minecraft.getInstance().execute {
                sendPacketOnMainThread(
                    messageToSend = finalMessage,
                    commandPrefix = commandPrefix,
                    addToHistory = true,
                    rawHistoryEntry = commandPrefix + draft,
                )
            }
        }
    }

    private fun trimToWidth(font: Font, text: String, maxWidth: Int): String {
        if (maxWidth <= 12) return ""
        if (font.width(text) <= maxWidth) return text
        val ellipsis = "..."
        val targetW = (maxWidth - font.width(ellipsis)).coerceAtLeast(8)
        return font.plainSubstrByWidth(text, targetW) + ellipsis
    }

    private fun dispatchDirectChat(screen: ChatScreen, text: String) {
        bypassNextHandleInput = true
        screen.handleChatInput(text, true)
        closeChatScreen()
    }

    private fun sendPacketOnMainThread(
        messageToSend: String,
        commandPrefix: String = "",
        addToHistory: Boolean,
        rawHistoryEntry: String = commandPrefix + messageToSend,
    ) {
        val mc = Minecraft.getInstance()
        if (addToHistory) {
            //? if >=26.2 {
            mc.gui.hud.chat.addRecentChat(rawHistoryEntry)
            //?}
            //? if <26.2 {
            /*mc.gui.chat.addRecentChat(rawHistoryEntry)
            *///?}
        }
        val cleanBody = messageToSend.trim()
        if (cleanBody.isEmpty()) return
        if (commandPrefix.startsWith("/")) {
            val fullCmd = (commandPrefix + cleanBody).removePrefix("/").take(256)
            mc.connection?.sendCommand(fullCmd)
            return
        }
        val clean = cleanBody.take(256)
        val safeChat = if (clean.startsWith("/")) " $clean" else clean
        mc.connection?.sendChat(safeChat)
    }

    private fun currentActiveScreen(mc: Minecraft): net.minecraft.client.gui.screens.Screen? {
        //? if >=26.2 {
        return mc.gui.screen()
        //?}
        //? if <26.2 {
        /*return mc.screen
        *///?}
    }

    private fun closeChatScreen() {
        val mc = Minecraft.getInstance()
        if (currentActiveScreen(mc) is ChatScreen) {
            //? if >=26.2 {
            mc.gui.setScreen(null)
            //?}
            //? if <26.2 {
            /*mc.setScreen(null)
            *///?}
        }
    }
}
