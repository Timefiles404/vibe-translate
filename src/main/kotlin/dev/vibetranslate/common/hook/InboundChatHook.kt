package dev.vibetranslate.common.hook

import dev.vibetranslate.common.VibeTranslateClient
import dev.vibetranslate.common.bridge.McComponentAstBridge
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.model.TextImportance
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
//? if >=26.2 {
import net.minecraft.client.multiplayer.chat.GuiMessage
//?}
//? if <26.2 {
/*import net.minecraft.client.GuiMessage
*///?}

/**
 * Duck-typed accessor implemented by `ChatComponentMixin` for in-place lossless message refresh.
 */
interface ChatComponentBridgeAccess {
    fun `vibetranslate$getAllMessages`(): MutableList<GuiMessage>
    fun `vibetranslate$rescaleChat`()
}

/**
 * Semantic inbound chat hook:
 * 1. Records recent public chat messages for System 1 `OutboundContext`.
 * 2. Translates incoming `Component` trees losslessly via AST projection.
 * 3. On L1 miss, lets original message appear immediately (zero blocking), then swaps the translated
 *    `Component` into `ChatComponent.allMessages` and triggers `rescaleChat()` on the main thread.
 * 4. Supports instant `Alt`-hold original-text peek inside the chat history (`syncChatAltPeek`).
 */
object InboundChatHook {

    private data class ChatTranslationPair(
        val original: Component,
        val translated: Component,
    )

    private const val MAX_RECENT_CONTEXT = 10
    private const val MAX_TRACKED_PAIRS = 180

    private val recentMessagesLock = Any()
    private val recentMessages = ArrayDeque<String>(MAX_RECENT_CONTEXT)
    private val trackedPairs = ArrayDeque<ChatTranslationPair>(MAX_TRACKED_PAIRS)
    private val internalMessageGuard = ThreadLocal.withInitial { false }
    private val e2eVerboseLog: Boolean = java.lang.Boolean.getBoolean("vibetranslate.e2e.log")

    @Volatile
    private var chatHookErrorLogged = false

    @Volatile
    private var lastAltPeekState: Boolean = false

    fun snapshotRecentChat(): List<String> = synchronized(recentMessagesLock) {
        recentMessages.toList()
    }

    /**
     * Toggles translated chat messages back to their original untranslated `Component` while `Alt` is held,
     * and snaps them back to translated text the instant `Alt` is released.
     * Costs a single volatile boolean comparison when `Alt` state has not changed.
     */
    fun syncChatAltPeek() {
        val altNow = PlatformInputBridge.isAltDown()
        if (altNow == lastAltPeekState) return
        val mc = Minecraft.getInstance() ?: return
        if (!mc.isSameThread) return

        lastAltPeekState = altNow
        val chatBridge = resolveChatBridge(mc) ?: return
        if (trackedPairs.isEmpty()) return

        val allMessages = chatBridge.`vibetranslate$getAllMessages`()
        var anySwapped = false

        for (i in allMessages.indices) {
            val currentContent = allMessages[i].content()
            val targetPair = if (altNow) {
                trackedPairs.firstOrNull { it.translated === currentContent || it.translated == currentContent }
            } else {
                trackedPairs.firstOrNull { it.original === currentContent || it.original == currentContent }
            }
            if (targetPair != null) {
                val replacement = if (altNow) targetPair.original else targetPair.translated
                if (replacement !== currentContent) {
                    allMessages[i] = rebuildGuiMessage(allMessages[i], replacement)
                    anySwapped = true
                }
            }
        }

        if (anySwapped) {
            chatBridge.`vibetranslate$rescaleChat`()
        }
    }

    /**
     * Posts a mod-internal status hint to chat without triggering translation loops.
     */
    fun postInternalSystemNotice(component: Component) {
        val mc = Minecraft.getInstance() ?: return
        mc.execute {
            internalMessageGuard.set(true)
            try {
                //? if >=26.2 {
                mc.gui?.hud?.chat?.addClientSystemMessage(component)
                //?}
                //? if <26.2 {
                /*mc.gui?.chat?.addMessage(component)
                *///?}
            } finally {
                internalMessageGuard.set(false)
            }
        }
    }

    fun onIncomingChatAdded(chatBridge: ChatComponentBridgeAccess, originalMessage: Component) {
        if (internalMessageGuard.get()) return
        try {
            handleIncomingChatInternal(chatBridge, originalMessage)
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("InboundChatHook", t)
            if (!chatHookErrorLogged) {
                chatHookErrorLogged = true
                VibeTranslateClient.logger.error("[Vibe Translate] Error in InboundChatHook", t)
            }
        }
    }

    private fun handleIncomingChatInternal(chatBridge: ChatComponentBridgeAccess, originalMessage: Component) {
        val plainString = runCatching { originalMessage.string.trim() }.getOrNull().orEmpty()
        if (plainString.isEmpty()) return

        synchronized(recentMessagesLock) {
            if (recentMessages.size >= MAX_RECENT_CONTEXT) {
                recentMessages.removeFirst()
            }
            recentMessages.addLast(plainString)
        }

        val boundary = ClientSessionRuntime.activeDynamicBoundary()
        val isServerAuthored = McComponentAstBridge.containsServerAuthoredText(originalMessage)
        if (boundary.isDormant && !isServerAuthored) return

        val astRoot = McComponentAstBridge.toAstNode(originalMessage)
        val resolution = ClientSessionRuntime.coordinator.resolveAstOrEnqueue(
            boundary = boundary,
            rootNode = astRoot,
            emptyStyle = Style.EMPTY,
            mergeStyle = McComponentAstBridge::mergeStyles,
            gradientAdapter = McComponentAstBridge.McStyleGradientAdapter,
            importance = TextImportance.CHAT,
            allowBoundaryProbing = isServerAuthored,
            onAstReady = { translatedAst ->
                val mc = Minecraft.getInstance() ?: return@resolveAstOrEnqueue
                mc.execute {
                    val rebuilt = McComponentAstBridge.fromAstNode(translatedAst)
                    registerPairAndApply(chatBridge, originalMessage, rebuilt)
                }
            },
        )

        if (resolution is TranslationCoordinator.SyncResolution.Hit) {
            val rebuilt = McComponentAstBridge.fromAstNode(resolution.translated)
            registerPairAndApply(chatBridge, originalMessage, rebuilt)
        }
    }

    private fun registerPairAndApply(
        chatBridge: ChatComponentBridgeAccess,
        targetOriginal: Component,
        translatedComponent: Component,
    ) {
        if (trackedPairs.size >= MAX_TRACKED_PAIRS) {
            trackedPairs.removeFirst()
        }
        trackedPairs.addLast(ChatTranslationPair(original = targetOriginal, translated = translatedComponent))

        // If the user is currently holding Alt to peek originals, keep original displayed until Alt is released.
        if (PlatformInputBridge.isAltDown()) {
            lastAltPeekState = true
            return
        }
        replaceGuiMessageInPlace(chatBridge, targetOriginal, translatedComponent)
    }

    private fun replaceGuiMessageInPlace(
        chatBridge: ChatComponentBridgeAccess,
        targetOriginal: Component,
        translatedComponent: Component,
    ) {
        val allMessages = chatBridge.`vibetranslate$getAllMessages`()
        val index = allMessages.indexOfFirst { msg ->
            msg.content() === targetOriginal || msg.content() == targetOriginal
        }
        if (index < 0) return

        allMessages[index] = rebuildGuiMessage(allMessages[index], translatedComponent)
        chatBridge.`vibetranslate$rescaleChat`()
        if (e2eVerboseLog) {
            VibeTranslateClient.logger.info(
                "[Vibe Translate E2E] Chat translated in-place -> {}",
                translatedComponent.string,
            )
        }
    }

    private fun rebuildGuiMessage(old: GuiMessage, newContent: Component): GuiMessage {
        //? if >=26.2 {
        return GuiMessage(
            old.addedTime(),
            newContent,
            old.signature(),
            old.source(),
            old.tag(),
        )
        //?}
        //? if <26.2 {
        /*return GuiMessage(
            old.addedTime(),
            newContent,
            old.signature(),
            old.tag(),
        )
        *///?}
    }

    private fun resolveChatBridge(mc: Minecraft): ChatComponentBridgeAccess? {
        //? if >=26.2 {
        return mc.gui?.hud?.chat as? ChatComponentBridgeAccess
        //?}
        //? if <26.2 {
        /*return mc.gui?.chat as? ChatComponentBridgeAccess
        *///?}
    }
}
