package dev.vibetranslate.common.ux

import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.hook.InboundChatHook
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.OutboundPolicy
import dev.vibetranslate.core.model.VibeTone
import dev.vibetranslate.core.provider.ProviderBatchRequest
import dev.vibetranslate.core.ux.DraftEscapeHatch
import dev.vibetranslate.core.ux.TripleSpaceDetector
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
 * Zero-GUI Outbound Chat Micro-Interaction Controller:
 * 1. Backtick `` ` `` single-message escape hatch.
 * 2. 450ms sliding-window Triple-Space shortcut (auto-deletes 3 trailing spaces & summons policy capsule).
 * 3. Translucent 3-option capsule bar directly above chat input (`[1] ALWAYS · [2] CONTEXTUAL · [3] NEVER`).
 * 4. Client-side pre-send translation dispatch (preserving valid 1.19.1+ chat cryptographic signing!).
 */
object OutboundChatCapsuleController {

    private data class CapsuleHitBox(
        val policy: OutboundPolicy,
        val label: String,
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
    )

    interface CapsulePainter {
        fun fillRect(x1: Int, y1: Int, x2: Int, y2: Int, argb: Int)
        fun drawText(font: Font, text: Component, x: Int, y: Int, argb: Int)
    }

    private val tripleSpaceDetector = TripleSpaceDetector(windowMillis = 450L)

    @Volatile
    private var capsuleVisible: Boolean = false

    @Volatile
    private var interceptedDraftPendingSend: String? = null

    @Volatile
    private var bypassNextHandleInput: Boolean = false

    @Volatile
    private var translatingStatusText: String? = null

    private var currentHitBoxes: List<CapsuleHitBox> = emptyList()

    fun onChatScreenClosed() {
        capsuleVisible = false
        interceptedDraftPendingSend = null
        currentHitBoxes = emptyList()
        tripleSpaceDetector.reset()
    }

    /**
     * Handles keyboard events in [ChatScreen]. Returns `true` if consumed (cancelling vanilla handling).
     */
    fun onKeyPressed(screen: ChatScreen, inputBox: EditBox?, keyCode: Int): Boolean {
        if (inputBox == null) return false

        // 1. Capsule active shortcuts: [1] ALWAYS, [2] CONTEXTUAL, [3] NEVER, [ESC] dismiss capsule
        if (capsuleVisible) {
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
                    capsuleVisible = false
                    interceptedDraftPendingSend = null
                    return true
                }
            }
        }

        // 2. 450ms Triple-Space detection (with IME preedit guard)
        if (keyCode == PlatformInputBridge.KEY_SPACE) {
            val imeActive = PlatformInputBridge.isImeComposing(inputBox)
            if (tripleSpaceDetector.onSpacePressed(isImeComposing = imeActive)) {
                // Note: keyPressed in ChatScreen runs BEFORE charTyped inserts the 3rd space,
                // so up to 2 spaces were already inserted in inputBox; strip up to 3 trailing spaces cleanly
                // and consume this 3rd Space press so it is never inserted!
                val currentVal = inputBox.value
                val cursor = inputBox.cursorPosition
                val (cleaned, newCursor) = tripleSpaceDetector.stripMisTypedSpaces(currentVal, cursor, maxSpaces = 3)
                if (cleaned != currentVal) {
                    inputBox.value = cleaned
                    inputBox.cursorPosition = newCursor
                }
                capsuleVisible = true
                return true
            }
            return false
        }

        // 3. Enter submission interception
        if (PlatformInputBridge.isEnterKey(keyCode)) {
            tripleSpaceDetector.reset()
            return handleEnterSubmission(screen, inputBox)
        }

        // Any other key resets the consecutive Space streak
        tripleSpaceDetector.onNonSpaceKeyPressed()
        return false
    }

    /**
     * Handles mouse clicks on the floating capsule bar options.
     */
    fun onMouseClicked(screen: ChatScreen, inputBox: EditBox?, mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (!capsuleVisible || button != 0 || inputBox == null) return false
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        val hit = currentHitBoxes.firstOrNull { box ->
            mx in box.x1..box.x2 && my in box.y1..box.y2
        } ?: return false

        applyPolicySelection(screen, inputBox, hit.policy)
        return true
    }

    /**
     * Renders the minimalist translucent capsule bar directly above the chat input box (`height - 29`).
     */
    fun renderOverlay(
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
        painter: CapsulePainter,
    ) {
        val mc = Minecraft.getInstance() ?: return
        val font = mc.font ?: return

        val status = translatingStatusText
        if (!capsuleVisible && status == null) return

        val barBottom = screenHeight - 16
        val barTop = barBottom - 15
        val leftX = 4

        if (status != null && !capsuleVisible) {
            val comp = Component.literal(status)
            val width = font.width(comp) + 12
            painter.fillRect(leftX, barTop, leftX + width, barBottom, 0xCC12161F.toInt())
            painter.drawText(font, comp, leftX + 6, barTop + 4, 0xFF7DD3FC.toInt())
            return
        }

        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val currentPolicy = boundary.outboundPolicy

        val promptComp = Component.literal("等等，你需不需要翻译？ ")
        val options = listOf(
            OutboundPolicy.ALWAYS to "[1] 这个服都翻译",
            OutboundPolicy.CONTEXTUAL to "[2] 看情况翻译",
            OutboundPolicy.NEVER to "[3] 都不翻译",
        )

        val paddingX = 6
        var cursorX = leftX + paddingX
        val promptWidth = font.width(promptComp)
        val boxes = ArrayList<CapsuleHitBox>(3)

        var totalWidth = paddingX + promptWidth + 4
        for ((_, label) in options) {
            totalWidth += font.width(label) + 12
        }
        val rightX = (leftX + totalWidth + paddingX).coerceAtMost(screenWidth - 4)

        // Capsule backdrop + subtle top accent line
        painter.fillRect(leftX, barTop, rightX, barBottom, 0xD811151C.toInt())
        painter.fillRect(leftX, barTop, rightX, barTop + 1, 0x8838BDF8.toInt())

        painter.drawText(font, promptComp, cursorX, barTop + 4, 0xFFE2E8F0.toInt())
        cursorX += promptWidth + 4

        for ((policy, label) in options) {
            val pillW = font.width(label) + 8
            val pillX1 = cursorX
            val pillX2 = cursorX + pillW
            val hovered = mouseX in pillX1..pillX2 && mouseY in barTop..barBottom
            val selected = currentPolicy == policy

            val pillBg = when {
                hovered -> 0xAA2563EB.toInt()
                selected -> 0x661D4ED8.toInt()
                else -> 0x44262D3B.toInt()
            }
            val textColor = when {
                hovered -> 0xFFFFFFFF.toInt()
                selected -> 0xFF93C5FD.toInt()
                else -> 0xFFCBD5E1.toInt()
            }

            painter.fillRect(pillX1, barTop + 2, pillX2, barBottom - 2, pillBg)
            painter.drawText(font, Component.literal(label), pillX1 + 4, barTop + 4, textColor)
            boxes.add(CapsuleHitBox(policy, label, pillX1, barTop, pillX2, barBottom))
            cursorX = pillX2 + 4
        }

        currentHitBoxes = boxes
    }

    private fun handleEnterSubmission(screen: ChatScreen, inputBox: EditBox): Boolean {
        if (bypassNextHandleInput) {
            bypassNextHandleInput = false
            return false
        }

        val rawDraft = inputBox.value
        val trimmed = rawDraft.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/")) {
            return false
        }

        // 1. Backtick escape hatch (`message -> strip prefix and send untranslated immediately)
        when (val escape = DraftEscapeHatch.inspect(rawDraft)) {
            is DraftEscapeHatch.Result.BypassOnce -> {
                ClientSessionRuntime.profiler.recordPlayerChatInput(escape.strippedMessage)
                dispatchDirectChat(screen, escape.strippedMessage)
                return true
            }
            is DraftEscapeHatch.Result.NormalDraft -> Unit
        }

        ClientSessionRuntime.profiler.recordPlayerChatInput(trimmed)
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        if (boundary.isDormant || boundary.outboundPolicy == OutboundPolicy.NEVER) {
            return false
        }

        val draftDetection = FastLanguageDetector.detect(trimmed)
        val dominantLang = boundary.dominantLanguage.takeIf { it != Languages.UNKNOWN } ?: Languages.EN

        // If draft is already in the server's dominant language (or pure numbers/slang), send immediately
        if (draftDetection.language == Languages.UNKNOWN ||
            Languages.isSameLanguageFamily(draftDetection.language, dominantLang)
        ) {
            return false
        }

        return when (boundary.outboundPolicy) {
            OutboundPolicy.NEVER -> false
            OutboundPolicy.UNSET -> {
                interceptedDraftPendingSend = trimmed
                capsuleVisible = true
                true
            }
            OutboundPolicy.ALWAYS -> {
                translateAndSendAsync(
                    draft = trimmed,
                    sourceLang = draftDetection.language,
                    targetLang = dominantLang,
                    vibeTone = VibeTone.CASUAL_GAMER,
                )
                closeChatScreen()
                true
            }
            OutboundPolicy.CONTEXTUAL -> {
                evaluateContextualAndDispatch(trimmed, draftDetection.language, dominantLang, screen)
                true
            }
        }
    }

    private fun applyPolicySelection(screen: ChatScreen, inputBox: EditBox, chosen: OutboundPolicy) {
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        boundary.updateOutboundPolicy(chosen)
        ClientSessionRuntime.persistBoundaryStateAsync(boundary)
        capsuleVisible = false

        val pending = interceptedDraftPendingSend
        interceptedDraftPendingSend = null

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
            OutboundPolicy.NEVER -> dispatchDirectChat(screen, pending)
            OutboundPolicy.ALWAYS -> {
                inputBox.value = ""
                translateAndSendAsync(pending, srcLang, dominantLang, VibeTone.CASUAL_GAMER)
                closeChatScreen()
            }
            OutboundPolicy.CONTEXTUAL -> {
                evaluateContextualAndDispatch(pending, srcLang, dominantLang, screen, forceAutoWhenAmbiguous = true)
            }
            OutboundPolicy.UNSET -> Unit
        }
    }

    private fun evaluateContextualAndDispatch(
        draft: String,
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

            val mc = Minecraft.getInstance() ?: return@launch
            when {
                decision.action == OutboundAction.AUTO_TRANSLATE || forceAutoWhenAmbiguous -> {
                    mc.execute { closeChatScreen() }
                    translateAndSendAsync(draft, sourceLang, decision.targetLanguage, decision.vibeTone)
                }
                decision.action == OutboundAction.SEND_AS_IS -> {
                    mc.execute { sendPacketOnMainThread(draft, addToHistory = true) }
                    mc.execute { closeChatScreen() }
                }
                else -> {
                    // 0.25..0.85 ambiguous interval -> keep ChatScreen open and show capsule bar
                    mc.execute {
                        interceptedDraftPendingSend = draft
                        capsuleVisible = true
                        if (currentActiveScreen(mc) !== screen) {
                            sendPacketOnMainThread(draft, addToHistory = true)
                        }
                    }
                }
            }
        }
    }

    private fun translateAndSendAsync(
        draft: String,
        sourceLang: String,
        targetLang: String,
        vibeTone: VibeTone,
    ) {
        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val capturedEpoch = ClientSessionRuntime.epochManager.currentEpoch()
        val (masked, players) = ClientSessionRuntime.guard.shieldOnlinePlayers(draft)
        val glossaryHints = boundary.glossary.matchingEntriesForPrompt(listOf(masked))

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
            val mc = Minecraft.getInstance() ?: return@launch
            mc.execute {
                sendPacketOnMainThread(finalMessage, addToHistory = true, rawHistoryEntry = draft)
            }
        }
    }

    private fun dispatchDirectChat(screen: ChatScreen, text: String) {
        bypassNextHandleInput = true
        screen.handleChatInput(text, true)
        closeChatScreen()
    }

    private fun sendPacketOnMainThread(
        messageToSend: String,
        addToHistory: Boolean,
        rawHistoryEntry: String = messageToSend,
    ) {
        val mc = Minecraft.getInstance() ?: return
        if (addToHistory) {
            //? if >=26.2 {
            mc.gui?.hud?.chat?.addRecentChat(rawHistoryEntry)
            //?}
            //? if <26.2 {
            /*mc.gui?.chat?.addRecentChat(rawHistoryEntry)
            *///?}
        }
        val clean = messageToSend.trim().take(256)
        if (clean.isEmpty()) return
        // Security: never allow translated output to execute a slash command
        val safeChat = if (clean.startsWith("/")) " $clean" else clean
        mc.connection?.sendChat(safeChat)
    }

    private fun currentActiveScreen(mc: Minecraft): net.minecraft.client.gui.screens.Screen? {
        //? if >=26.2 {
        return mc.gui?.screen()
        //?}
        //? if <26.2 {
        /*return mc.screen
        *///?}
    }

    private fun closeChatScreen() {
        val mc = Minecraft.getInstance() ?: return
        if (currentActiveScreen(mc) is ChatScreen) {
            //? if >=26.2 {
            mc.gui?.setScreen(null)
            //?}
            //? if <26.2 {
            /*mc.setScreen(null)
            *///?}
        }
    }
}
