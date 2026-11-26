package dev.vibetranslate.mixin;

import dev.vibetranslate.common.hook.ChatComponentBridgeAccess;
import dev.vibetranslate.common.hook.InboundChatHook;
import java.util.List;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MessageSignature;
//? if >=26.2 {
import net.minecraft.client.multiplayer.chat.GuiMessage;
import net.minecraft.client.multiplayer.chat.GuiMessageTag;
//?}
//? if <26.2 {
/*import net.minecraft.client.GuiMessage;
import net.minecraft.client.GuiMessageTag;
*///?}
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChatComponent.class)
public abstract class ChatComponentMixin implements ChatComponentBridgeAccess {

    @Shadow
    @Final
    private List<GuiMessage> allMessages;

    @Shadow
    public abstract void rescaleChat();

    @Override
    @NotNull
    public List<GuiMessage> vibetranslate$getAllMessages() {
        return this.allMessages;
    }

    @Override
    public void vibetranslate$rescaleChat() {
        this.rescaleChat();
    }

    //? if >=26.2 {
    @Inject(method = "addServerSystemMessage", at = @At("TAIL"))
    private void vibetranslate$onAddServerSystemMessage(Component message, CallbackInfo ci) {
        InboundChatHook.INSTANCE.onIncomingChatAdded(this, message);
    }

    @Inject(method = "addPlayerMessage", at = @At("TAIL"))
    private void vibetranslate$onAddPlayerMessage(
            Component message,
            MessageSignature signature,
            GuiMessageTag tag,
            CallbackInfo ci
    ) {
        InboundChatHook.INSTANCE.onIncomingChatAdded(this, message);
    }
    //?}

    //? if <26.2 {
    /*@Inject(
            method = "addMessage(Lnet/minecraft/network/chat/Component;Lnet/minecraft/network/chat/MessageSignature;Lnet/minecraft/client/GuiMessageTag;)V",
            at = @At("TAIL")
    )
    private void vibetranslate$onAddMessageLegacy(
            Component message,
            MessageSignature signature,
            GuiMessageTag tag,
            CallbackInfo ci
    ) {
        InboundChatHook.INSTANCE.onIncomingChatAdded(this, message);
    }
    *///?}
}
