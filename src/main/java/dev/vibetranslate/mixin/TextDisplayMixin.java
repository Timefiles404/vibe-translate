package dev.vibetranslate.mixin;

import dev.vibetranslate.common.bridge.PlatformInputBridge;
import dev.vibetranslate.common.hook.TextDisplayCacheInvalidator;
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Display.TextDisplay.class)
public abstract class TextDisplayMixin implements TextDisplayCacheInvalidator {

    @Shadow
    private Display.TextDisplay.CachedInfo clientDisplayCache;

    @Unique
    private boolean vibetranslate$lastAltState = false;

    @Override
    public void vibetranslate$invalidateDisplayCache() {
        this.clientDisplayCache = null;
    }

    @Inject(method = "cacheDisplay", at = @At("HEAD"))
    private void vibetranslate$checkAltOnCacheDisplay(
            Display.TextDisplay.LineSplitter splitter,
            CallbackInfoReturnable<Display.TextDisplay.CachedInfo> cir
    ) {
        if (!Minecraft.getInstance().isSameThread()) return;
        boolean altNow = PlatformInputBridge.INSTANCE.isAltDown();
        if (altNow != this.vibetranslate$lastAltState) {
            this.vibetranslate$lastAltState = altNow;
            this.clientDisplayCache = null;
        }
    }

    @Inject(method = "getText", at = @At("RETURN"), cancellable = true)
    private void vibetranslate$onGetText(CallbackInfoReturnable<Component> cir) {
        if (!Minecraft.getInstance().isSameThread()) return;
        Component original = cir.getReturnValue();
        Component translated = WorldAndHudTranslationHook.INSTANCE.translateTextDisplay(this, original);
        if (translated != null && translated != original) {
            cir.setReturnValue(translated);
        }
    }
}
