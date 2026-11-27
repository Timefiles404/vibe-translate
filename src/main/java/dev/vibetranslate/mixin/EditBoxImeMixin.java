package dev.vibetranslate.mixin;

import dev.vibetranslate.common.bridge.EditBoxImeAccess;
import dev.vibetranslate.common.ux.InlineAnnotationOverlay;
import dev.vibetranslate.common.ux.OutboundChatCapsuleController;
import net.minecraft.client.gui.components.EditBox;
//? if >=26.2 {
import net.minecraft.client.gui.components.IMEPreeditOverlay;
import org.spongepowered.asm.mixin.Shadow;
//?}
//? if >=1.21.11 {
import net.minecraft.client.input.CharacterEvent;
//?}
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(EditBox.class)
public abstract class EditBoxImeMixin implements EditBoxImeAccess {

    //? if >=26.2 {
    @Shadow
    private IMEPreeditOverlay preeditOverlay;
    //?}

    @Override
    public boolean vibetranslate$isImePreeditActive() {
        //? if >=26.2 {
        return this.preeditOverlay != null;
        //?}
        //? if <26.2 {
        /*return false;
        *///?}
    }

    //? if >=1.21.11 {
    @Inject(method = "charTyped", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onCharTypedModern(CharacterEvent event, CallbackInfoReturnable<Boolean> cir) {
        EditBox self = (EditBox) (Object) this;
        int cp = event.codepoint();
        if (cp >= 0 && cp <= Character.MAX_VALUE) {
            if (InlineAnnotationOverlay.INSTANCE.onCharTyped((char) cp) ||
                    OutboundChatCapsuleController.INSTANCE.onEditBoxCharTyped(self, (char) cp)) {
                cir.setReturnValue(true);
                cir.cancel();
            }
        }
    }
    //?}

    //? if <=1.21.4 {
    /*@Inject(method = "charTyped", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onCharTypedLegacy(char codePoint, int modifiers, CallbackInfoReturnable<Boolean> cir) {
        EditBox self = (EditBox) (Object) this;
        if (InlineAnnotationOverlay.INSTANCE.onCharTyped(codePoint) ||
                OutboundChatCapsuleController.INSTANCE.onEditBoxCharTyped(self, codePoint)) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }
    *///?}
}
