package dev.vibetranslate.mixin;

import dev.vibetranslate.common.hook.SignCacheInvalidator;
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import dev.vibetranslate.common.runtime.ClientSessionRuntime;
//? if >=26.3 {
import java.util.List;
//?}
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.level.block.entity.SignText;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SignText.class)
public abstract class SignTextMixin implements SignCacheInvalidator {

    @Shadow
    private FormattedCharSequence[] renderMessages;

    @Shadow
    private boolean renderMessagedFiltered;

    //? if >=26.3 {
    @Shadow
    public abstract List<Component> getMessages(boolean filtered);
    //?}
    //? if <=26.2 {
    /*@Shadow
    public abstract Component[] getMessages(boolean filtered);
    *///?}

    @Unique
    private boolean vibetranslate$lastAltState = false;

    @Override
    public void vibetranslate$invalidateSignCache() {
        this.renderMessages = null;
    }

    @Inject(method = "getRenderMessages", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onGetRenderMessages(
            boolean filtered,
            Function<Component, FormattedCharSequence> converter,
            CallbackInfoReturnable<FormattedCharSequence[]> cir
    ) {
        if (!Minecraft.getInstance().isSameThread()) return;

        boolean showTranslated = ClientSessionRuntime.INSTANCE.shouldDisplayTranslation();
        if (showTranslated != this.vibetranslate$lastAltState) {
            this.vibetranslate$lastAltState = showTranslated;
            this.renderMessages = null;
        }

        if (this.renderMessages == null || this.renderMessagedFiltered != filtered) {
            this.renderMessagedFiltered = filtered;
            //? if >=26.3 {
            Component[] rawLines = this.getMessages(filtered).toArray(new Component[0]);
            //?}
            //? if <=26.2 {
            /*Component[] rawLines = this.getMessages(filtered);
            *///?}
            Component[] translatedLines = WorldAndHudTranslationHook.INSTANCE.translateSignBlock(this, rawLines);
            if (!showTranslated || translatedLines == null) {
                translatedLines = rawLines;
            }
            FormattedCharSequence[] built = new FormattedCharSequence[translatedLines.length];
            for (int i = 0; i < translatedLines.length; i++) {
                built[i] = converter.apply(translatedLines[i]);
            }
            this.renderMessages = built;
        }
        cir.setReturnValue(this.renderMessages);
        cir.cancel();
    }
}
