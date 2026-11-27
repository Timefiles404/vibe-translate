package dev.vibetranslate.common.hook

import dev.vibetranslate.common.VibeTranslateClient
import dev.vibetranslate.common.bridge.McComponentAstBridge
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
 */
object InboundChatHook {

    private const val MAX_RECENT_CONTEXT = 10
    private val recentMessagesLock = Any()
    private val recentMessages = ArrayDeque<String>(MAX_RECENT_CONTEXT)
    private val internalMessageGuard = ThreadLocal.withInitial { false }
    private val e2eVerboseLog: Boolean = java.lang.Boolean.getBoolean("vibetranslate.e2e.log")
    @Volatile
    private var chatHookErrorLogged = false

    fun snapshotRecentChat(): List<String> = synchronized(recentMessagesLock) {
        recentMessages.toList()
    }

    /**
     *Posts a mod-internal status hint to chat without triggering translation loops.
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
                    replaceGuiMessageInPlace(chatBridge, originalMessage, rebuilt)
                }
            },
        )

        if (resolution is TranslationCoordinator.SyncResolution.Hit) {
            val rebuilt = McComponentAstBridge.fromAstNode(resolution.translated)
            replaceGuiMessageInPlace(chatBridge, originalMessage, rebuilt)
        }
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

        val old = allMessages[index]
        //? if >=26.2 {
        allMessages[index] = GuiMessage(
            old.addedTime(),
            translatedComponent,
            old.signature(),
            old.source(),
            old.tag(),
        )
        //?}
        //? if <26.2 {
        /*allMessages[index] = GuiMessage(
            old.addedTime(),
            translatedComponent,
            old.signature(),
            old.tag(),
        )
        *///?}
        chatBridge.`vibetranslate$rescaleChat`()
        if (e2eVerboseLog) {
            VibeTranslateClient.logger.info(
                "[Vibe Translate E2E] Chat translated in-place -> {}",
                translatedComponent.string,
            )
        }
    }
}
