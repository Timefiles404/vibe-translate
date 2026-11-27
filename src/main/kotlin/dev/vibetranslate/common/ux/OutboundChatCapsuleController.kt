package dev.vibetranslate.common.ux

import com.mojang.blaze3d.platform.InputConstants
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.hook.InboundChatHook
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.auth.AuthEndpoints
import dev.vibetranslate.core.auth.AuthProviderId
import dev.vibetranslate.core.auth.LoopbackPkceAuthenticator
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
 * Zero-GUI Outbound Chat & PKCE Micro-Interaction Controller:
 * 1. Double-backtick `` ``status `` / `` ``login `` / `` ``logout `` local zero-GUI micro-commands (never sent to server).
 * 2. Single-backtick `` ` `` single-message escape hatch.
 * 3. 450ms sliding-window Triple-Space shortcut (auto-deletes trailing spaces & summons policy + PKCE capsule).
 * 4. Translucent capsule bar directly above chat input (`[1] ALWAYS · [2] CONTEXTUAL · [3] NEVER · [4] ⚡ 升舱`).
 */
object OutboundChatCapsuleController {

    private sealed interface CapsuleAction {
        data class SelectPolicy(val policy: OutboundPolicy) : CapsuleAction
        data object TriggerPkceUpgrade : CapsuleAction
    }

    private data class CapsuleHitBox(
        val action: CapsuleAction,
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

    private const val KEY_4: Int = InputConstants.KEY_4

    private val tripleSpaceDetector = TripleSpaceDetector(windowMillis = 450L)

    @Volatile
    private var capsuleVisible: Boolean = false

    @Volatile
    private var interceptedDraftPendingSend: String? = null

    @Volatile
    private var bypassNextHandleInput: Boolean = false

    @Volatile
    private var translatingStatusText: String? = null

    @Volatile
    private var pkceInProgress: Boolean = false

    private var currentHitBoxes: List<CapsuleHitBox> = emptyList()

    fun onChatScreenClosed() {
        capsuleVisible = false
        interceptedDraftPendingSend = null
        currentHitBoxes = emptyList()
        tripleSpaceDetector.reset()
    }

    fun onKeyPressed(screen: ChatScreen, inputBox: EditBox?, keyCode: Int): Boolean {
        if (inputBox == null) return false

        // 1. Capsule active shortcuts: [1] ALWAYS, [2] CONTEXTUAL, [3] NEVER, [4] PKCE Upgrade, [ESC] dismiss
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
                KEY_4 -> {
                    capsuleVisible = false
                    startPkceUpgradeFlow(preferredProvider = null)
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

        tripleSpaceDetector.onNonSpaceKeyPressed()
        return false
    }

    fun onMouseClicked(screen: ChatScreen, inputBox: EditBox?, mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (!capsuleVisible || button != 0 || inputBox == null) return false
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        val hit = currentHitBoxes.firstOrNull { box ->
            mx in box.x1..box.x2 && my in box.y1..box.y2
        } ?: return false

        when (val act = hit.action) {
            is CapsuleAction.SelectPolicy -> applyPolicySelection(screen, inputBox, act.policy)
            CapsuleAction.TriggerPkceUpgrade -> {
                capsuleVisible = false
                startPkceUpgradeFlow(preferredProvider = null)
            }
        }
        return true
    }

    fun renderOverlay(
        screenWidth: Int,
        screenHeight: Int,
        mouseX: Int,
        mouseY: Int,
        painter: CapsulePainter,
    ) {
        val mc = Minecraft.getInstance()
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
        val hasTier2 = ClientSessionRuntime.credentialStore.getValidToken(AuthProviderId.TOKENDANCE) != null ||
            ClientSessionRuntime.credentialStore.getValidToken(AuthProviderId.OPENROUTER) != null

        val promptComp = Component.literal("等等，你需不需要翻译？ ")
        val upgradeLabel = if (hasTier2) "[4] ⚡ 已升舱" else "[4] ⚡ 升舱"
        val items: List<Pair<CapsuleAction, String>> = listOf(
            CapsuleAction.SelectPolicy(OutboundPolicy.ALWAYS) to "[1] 这个服都翻译",
            CapsuleAction.SelectPolicy(OutboundPolicy.CONTEXTUAL) to "[2] 看情况翻译",
            CapsuleAction.SelectPolicy(OutboundPolicy.NEVER) to "[3] 都不翻译",
            CapsuleAction.TriggerPkceUpgrade to upgradeLabel,
        )

        val paddingX = 6
        var cursorX = leftX + paddingX
        val promptWidth = font.width(promptComp)
        val boxes = ArrayList<CapsuleHitBox>(items.size)

        var totalWidth = paddingX + promptWidth + 4
        for ((_, label) in items) {
            totalWidth += font.width(label) + 12
        }
        val rightX = (leftX + totalWidth + paddingX).coerceAtMost(screenWidth - 4)

        painter.fillRect(leftX, barTop, rightX, barBottom, 0xD811151C.toInt())
        painter.fillRect(leftX, barTop, rightX, barTop + 1, 0x8838BDF8.toInt())

        painter.drawText(font, promptComp, cursorX, barTop + 4, 0xFFE2E8F0.toInt())
        cursorX += promptWidth + 4

        for ((action, label) in items) {
            val pillW = font.width(label) + 8
            val pillX1 = cursorX
            val pillX2 = cursorX + pillW
            val hovered = mouseX in pillX1..pillX2 && mouseY in barTop..barBottom
            val selected = (action is CapsuleAction.SelectPolicy && currentPolicy == action.policy) ||
                (action is CapsuleAction.TriggerPkceUpgrade && hasTier2)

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
            boxes.add(CapsuleHitBox(action, label, pillX1, barTop, pillX2, barBottom))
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

        // 0. Double-backtick local Zero-GUI micro-commands (``status, ``login, ``logout) — never sent to server!
        if (trimmed.startsWith("``")) {
            handleLocalMicroCommand(trimmed.removePrefix("``").trim())
            inputBox.value = ""
            closeChatScreen()
            return true
        }

        // 1. Single-backtick escape hatch (`message -> strip prefix and send untranslated once)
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

    private fun handleLocalMicroCommand(cmdLine: String) {
        val parts = cmdLine.lowercase().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val action = parts.firstOrNull() ?: "status"
        when (action) {
            "status" -> {
                val b = ClientSessionRuntime.activeDynamicBoundary()
                val userLang = ClientSessionRuntime.profiler.preferredLanguage()
                val td = ClientSessionRuntime.credentialStore.getValidToken(AuthProviderId.TOKENDANCE) != null
                val or = ClientSessionRuntime.credentialStore.getValidToken(AuthProviderId.OPENROUTER) != null
                val msg = "[Vibe] 界限=${b.key.id} | 状态=${b.state} | 主导语种=${b.dominantLanguage} | " +
                    "画像=$userLang | 发言策略=${b.outboundPolicy} | L1=${ClientSessionRuntime.l1Cache.size()} | " +
                    "PKCE=(词元跳动Jev:$td, OpenRouter免费池:$or)"
                InboundChatHook.postInternalSystemNotice(Component.literal(msg).withStyle(ChatFormatting.AQUA))
            }
            "login", "auth" -> {
                val target = when (parts.getOrNull(1)) {
                    "tokendance", "td" -> AuthProviderId.TOKENDANCE
                    "openrouter", "or" -> AuthProviderId.OPENROUTER
                    else -> null
                }
                startPkceUpgradeFlow(target)
            }
            "logout" -> {
                ClientSessionRuntime.credentialStore.removeCredential(AuthProviderId.TOKENDANCE)
                ClientSessionRuntime.credentialStore.removeCredential(AuthProviderId.OPENROUTER)
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] 已清除本地 PKCE 登录凭证，回退至免登录 Tier 1 翻译源。")
                        .withStyle(ChatFormatting.GRAY),
                )
            }
            else -> {
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] 可用本地微口令：``status（查看界限） | ``login [openrouter|tokendance]（PKCE升舱） | ``logout")
                        .withStyle(ChatFormatting.GRAY),
                )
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
                Component.literal(
                    "[Vibe] ${chosenConfig.displayName} OAuth client_id 尚未配置，可使用 ``login openrouter 或继续使用内置免登录 Bilibili 引擎。",
                ).withStyle(ChatFormatting.YELLOW),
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
                        val readyText = if (chosenConfig.providerId == AuthProviderId.TOKENDANCE) {
                            "[Vibe] 已连接词元跳动，System 1 (ateve-jev-v1 / bocha-jev-v1) 免费氛围决策已激活（正文翻译保持全免费源，绝不偷扣付费额度）！"
                        } else {
                            "[Vibe] 已成功连接 ${chosenConfig.displayName} 免费润色通道！"
                        }
                        InboundChatHook.postInternalSystemNotice(
                            Component.literal(readyText).withStyle(ChatFormatting.GREEN),
                        )
                    }
                    is LoopbackPkceAuthenticator.AuthOutcome.EndpointNotConfigured -> {
                        InboundChatHook.postInternalSystemNotice(
                            Component.literal("[Vibe] ${outcome.providerName} OAuth 端点尚未在 AuthEndpoints.kt 配置。")
                                .withStyle(ChatFormatting.YELLOW),
                        )
                    }
                    is LoopbackPkceAuthenticator.AuthOutcome.Failed -> {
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

            val mc = Minecraft.getInstance()
            when {
                decision.action == OutboundAction.AUTO_TRANSLATE || forceAutoWhenAmbiguous -> {
                    mc.execute { closeChatScreen() }
                    translateAndSendAsync(draft, sourceLang, decision.targetLanguage, decision.vibeTone)
                }
                decision.action == OutboundAction.SEND_AS_IS -> {
                    mc.execute {
                        sendPacketOnMainThread(draft, addToHistory = true)
                        closeChatScreen()
                    }
                }
                else -> {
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
            Minecraft.getInstance().execute {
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
        val mc = Minecraft.getInstance()
        if (addToHistory) {
            //? if >=26.2 {
            mc.gui.hud.chat.addRecentChat(rawHistoryEntry)
            //?}
            //? if <26.2 {
            /*mc.gui.chat.addRecentChat(rawHistoryEntry)
            *///?}
        }
        val clean = messageToSend.trim().take(256)
        if (clean.isEmpty()) return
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
