package dev.vibetranslate.mixin;

import dev.vibetranslate.common.bridge.McComponentLayoutGuard;
import dev.vibetranslate.common.hook.ScreenTitleSyncAccess;
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import dev.vibetranslate.common.runtime.ClientSessionRuntime;
import dev.vibetranslate.core.model.TextImportance;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Screen.class)
public abstract class ScreenTitleMixin implements ScreenTitleSyncAccess {

    @Shadow
    @Final
    @Mutable
    protected Component title;

    @Unique
    private Component vibetranslate$rawOriginalTitle = null;

    @Override
    public void vibetranslate$syncContainerTitle() {
        if (this.title == null) return;
        if (this.vibetranslate$rawOriginalTitle == null) {
            this.vibetranslate$rawOriginalTitle = this.title;
        }
        Component translated = WorldAndHudTranslationHook.INSTANCE.translateFrameComponent(
                this.vibetranslate$rawOriginalTitle,
                TextImportance.STANDARD_UI,
                McComponentLayoutGuard.Surface.SCREEN_TITLE
        );
        this.title = translated != null ? translated : this.vibetranslate$rawOriginalTitle;
    }

    @Inject(method = "getTitle", at = @At("RETURN"), cancellable = true)
    private void vibetranslate$onGetTitle(CallbackInfoReturnable<Component> cir) {
        if (!Minecraft.getInstance().isSameThread()) return;
        Component current = this.vibetranslate$rawOriginalTitle != null
                ? this.vibetranslate$rawOriginalTitle
                : cir.getReturnValue();
        if (current == null) return;
        Component translated = WorldAndHudTranslationHook.INSTANCE.translateFrameComponent(
                current,
                TextImportance.STANDARD_UI,
                McComponentLayoutGuard.Surface.SCREEN_TITLE
        );
        if (translated != null && translated != current) {
            cir.setReturnValue(translated);
        } else if (this.vibetranslate$rawOriginalTitle != null && !ClientSessionRuntime.INSTANCE.shouldDisplayTranslation()) {
            cir.setReturnValue(current);
        }
    }
}
