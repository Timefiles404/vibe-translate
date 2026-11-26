package dev.vibetranslate.mixin;

import dev.vibetranslate.common.bridge.PlatformInputBridge;
import dev.vibetranslate.common.hook.SignCacheInvalidator;
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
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
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SignText.class)
public abstract class SignTextMixin implements SignCacheInvalidator {

    @Shadow
    private FormattedCharSequence[] renderMessages;

    @Unique
    private boolean vibetranslate$lastAltState = false;

    @Override
    public void vibetranslate$invalidateSignCache() {
        this.renderMessages = null;
    }

    @Inject(method = "getRenderMessages", at = @At("HEAD"))
    private void vibetranslate$checkAltInvalidation(
            boolean filtered,
            Function<Component, FormattedCharSequence> converter,
            CallbackInfoReturnable<FormattedCharSequence[]> cir
    ) {
        if (!Minecraft.getInstance().isSameThread()) return;
        boolean altNow = PlatformInputBridge.INSTANCE.isAltDown();
        if (altNow != this.vibetranslate$lastAltState) {
            this.vibetranslate$lastAltState = altNow;
            this.renderMessages = null;
        }
    }

    @ModifyVariable(method = "getRenderMessages", at = @At("HEAD"), argsOnly = true)
    private Function<Component, FormattedCharSequence> vibetranslate$wrapSignLineConverter(
            Function<Component, FormattedCharSequence> originalConverter
    ) {
        if (!Minecraft.getInstance().isSameThread()) {
            return originalConverter;
        }
        SignCacheInvalidator self = this;
        return line -> {
            Component translated = WorldAndHudTranslationHook.INSTANCE.translateSignLine(self, line);
            return originalConverter.apply(translated != null ? translated : line);
        };
    }
}
