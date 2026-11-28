package dev.vibetranslate.mixin;

import dev.vibetranslate.common.hook.TextDisplayCacheInvalidator;
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import dev.vibetranslate.common.runtime.ClientSessionRuntime;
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

    @Unique
    private boolean vibetranslate$awaitingTranslation = false;

    @Unique
    private boolean vibetranslate$gazeBoosted = false;

    @Override
    public void vibetranslate$invalidateDisplayCache() {
        this.clientDisplayCache = null;
        this.vibetranslate$awaitingTranslation = false;
        this.vibetranslate$gazeBoosted = false;
    }

    @Override
    public void vibetranslate$markDisplayPending(boolean pending) {
        this.vibetranslate$awaitingTranslation = pending;
        if (!pending) {
            this.vibetranslate$gazeBoosted = false;
        }
    }

    @Inject(method = "cacheDisplay", at = @At("HEAD"))
    private void vibetranslate$checkAltOnCacheDisplay(
            Display.TextDisplay.LineSplitter splitter,
            CallbackInfoReturnable<Display.TextDisplay.CachedInfo> cir
    ) {
        if (!Minecraft.getInstance().isSameThread()) return;
        boolean showTranslated = ClientSessionRuntime.INSTANCE.shouldDisplayTranslation();
        if (showTranslated != this.vibetranslate$lastAltState) {
            this.vibetranslate$lastAltState = showTranslated;
            this.clientDisplayCache = null;
            return;
        }
        // If this hologram was queued while behind the player, instantly promote it when player looks at it!
        if (this.vibetranslate$awaitingTranslation && !this.vibetranslate$gazeBoosted && this.clientDisplayCache != null) {
            if (WorldAndHudTranslationHook.INSTANCE.maybeBoostPendingTextDisplay(this)) {
                this.vibetranslate$gazeBoosted = true;
                this.clientDisplayCache = null;
            }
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
