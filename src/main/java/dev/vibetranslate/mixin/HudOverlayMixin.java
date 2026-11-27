package dev.vibetranslate.mixin;

import dev.vibetranslate.common.hook.HudOverlayMutator;
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import dev.vibetranslate.common.ux.HudAltInspectController;
import dev.vibetranslate.core.model.TextImportance;
import java.util.Objects;
//? if >=26.2 {
import net.minecraft.client.gui.Hud;
//?}
//? if <26.2 {
/*import net.minecraft.client.gui.Gui;
*///?}
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

//? if >=26.2 {
@Mixin(Hud.class)
//?}
//? if <26.2 {
/*@Mixin(Gui.class)
*///?}
public abstract class HudOverlayMixin implements HudOverlayMutator {

    @Shadow
    private Component overlayMessageString;

    @Shadow
    private Component title;

    @Shadow
    private Component subtitle;

    @Override
    public void vibetranslate$replaceOverlayIfMatches(@NotNull Component expectedOriginal, @NotNull Component translated) {
        if (this.overlayMessageString == expectedOriginal || Objects.equals(this.overlayMessageString, expectedOriginal)) {
            this.overlayMessageString = translated;
        }
    }

    @Override
    public void vibetranslate$replaceTitleIfMatches(@NotNull Component expectedOriginal, @NotNull Component translated) {
        if (this.title == expectedOriginal || Objects.equals(this.title, expectedOriginal)) {
            this.title = translated;
        }
    }

    @Override
    public void vibetranslate$replaceSubtitleIfMatches(@NotNull Component expectedOriginal, @NotNull Component translated) {
        if (this.subtitle == expectedOriginal || Objects.equals(this.subtitle, expectedOriginal)) {
            this.subtitle = translated;
        }
    }

    @Inject(method = "tick(Z)V", at = @At("TAIL"))
    private void vibetranslate$onHudTick(boolean paused, CallbackInfo ci) {
        HudAltInspectController.INSTANCE.onClientTick();
    }

    @ModifyVariable(method = "setOverlayMessage", at = @At("HEAD"), argsOnly = true)
    private Component vibetranslate$onSetOverlayMessage(Component message) {
        return WorldAndHudTranslationHook.INSTANCE.onHudSetOverlayMessage(this, message);
    }

    @ModifyVariable(method = "setTitle", at = @At("HEAD"), argsOnly = true)
    private Component vibetranslate$onSetTitle(Component title) {
        return WorldAndHudTranslationHook.INSTANCE.onHudSetTitle(this, title);
    }

    @ModifyVariable(method = "setSubtitle", at = @At("HEAD"), argsOnly = true)
    private Component vibetranslate$onSetSubtitle(Component subtitle) {
        return WorldAndHudTranslationHook.INSTANCE.onHudSetSubtitle(this, subtitle);
    }

    /**
     * Translates the held item's name displayed above the hotbar (`lastToolHighlight.getHoverName()`)
     * strictly during HUD rendering without touching `ItemStack#getHoverName()` for Anvil/NBT logic.
     */
    //? if >=26.2 {
    @Redirect(
            method = "extractSelectedItemName",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/item/ItemStack;getHoverName()Lnet/minecraft/network/chat/Component;"
            ),
            require = 0
    )
    private Component vibetranslate$redirectHeldItemNameModern(ItemStack stack) {
        Component original = stack.getHoverName();
        WorldAndHudTranslationHook.INSTANCE.recordRawHeldItem(original);
        Component translated = WorldAndHudTranslationHook.INSTANCE.translateFrameComponent(
                original,
                TextImportance.STANDARD_UI
        );
        return translated != null ? translated : original;
    }
    //?}

    //? if <26.2 {
    /*@Redirect(
            method = "renderSelectedItemName",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/item/ItemStack;getHoverName()Lnet/minecraft/network/chat/Component;"
            ),
            require = 0
    )
    private Component vibetranslate$redirectHeldItemNameLegacy(ItemStack stack) {
        Component original = stack.getHoverName();
        WorldAndHudTranslationHook.INSTANCE.recordRawHeldItem(original);
        Component translated = WorldAndHudTranslationHook.INSTANCE.translateFrameComponent(
                original,
                TextImportance.STANDARD_UI
        );
        return translated != null ? translated : original;
    }
    *///?}
}
