package dev.vibetranslate.mixin;

import dev.vibetranslate.common.bridge.McComponentLayoutGuard;
import dev.vibetranslate.common.hook.HudOverlayMutator;
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import dev.vibetranslate.common.runtime.ClientSessionRuntime;
import dev.vibetranslate.common.ux.HudAltInspectController;
import dev.vibetranslate.common.ux.HudCompanionOverlay;
import dev.vibetranslate.core.model.TextImportance;
import java.util.Objects;
import net.minecraft.client.gui.Font;
import net.minecraft.util.FormattedCharSequence;
//? if >=1.21.1 {
import net.minecraft.client.DeltaTracker;
//?}
//? if >=26.2 {
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
//?}
//? if <26.2 {
/*import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
*///?}
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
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
    private int overlayMessageTime;

    @Shadow
    private Component title;

    @Shadow
    private Component subtitle;

    @Unique
    private Component vibetranslate$rawOverlay = null;
    @Unique
    private Component vibetranslate$translatedOverlay = null;
    @Unique
    private Component vibetranslate$rawTitle = null;
    @Unique
    private Component vibetranslate$translatedTitle = null;
    @Unique
    private Component vibetranslate$rawSubtitle = null;
    @Unique
    private Component vibetranslate$translatedSubtitle = null;
    @Unique
    private boolean vibetranslate$lastAltShowTranslated = true;

    @Unique
    private void vibetranslate$syncActiveHudAltPeek() {
        boolean showNow = ClientSessionRuntime.INSTANCE.shouldDisplayTranslation();
        if (showNow == this.vibetranslate$lastAltShowTranslated) return;
        this.vibetranslate$lastAltShowTranslated = showNow;

        if (this.vibetranslate$rawOverlay != null && this.vibetranslate$translatedOverlay != null &&
                (this.overlayMessageString == this.vibetranslate$rawOverlay ||
                        this.overlayMessageString == this.vibetranslate$translatedOverlay ||
                        Objects.equals(this.overlayMessageString, this.vibetranslate$rawOverlay) ||
                        Objects.equals(this.overlayMessageString, this.vibetranslate$translatedOverlay))) {
            this.overlayMessageString = showNow ? this.vibetranslate$translatedOverlay : this.vibetranslate$rawOverlay;
        }
        if (this.vibetranslate$rawTitle != null && this.vibetranslate$translatedTitle != null &&
                (this.title == this.vibetranslate$rawTitle ||
                        this.title == this.vibetranslate$translatedTitle ||
                        Objects.equals(this.title, this.vibetranslate$rawTitle) ||
                        Objects.equals(this.title, this.vibetranslate$translatedTitle))) {
            this.title = showNow ? this.vibetranslate$translatedTitle : this.vibetranslate$rawTitle;
        }
        if (this.vibetranslate$rawSubtitle != null && this.vibetranslate$translatedSubtitle != null &&
                (this.subtitle == this.vibetranslate$rawSubtitle ||
                        this.subtitle == this.vibetranslate$translatedSubtitle ||
                        Objects.equals(this.subtitle, this.vibetranslate$rawSubtitle) ||
                        Objects.equals(this.subtitle, this.vibetranslate$translatedSubtitle))) {
            this.subtitle = showNow ? this.vibetranslate$translatedSubtitle : this.vibetranslate$rawSubtitle;
        }
    }

    @Override
    public void vibetranslate$replaceOverlayIfMatches(@NotNull Component expectedOriginal, @NotNull Component translated) {
        if (this.vibetranslate$rawOverlay == expectedOriginal || Objects.equals(this.vibetranslate$rawOverlay, expectedOriginal)) {
            this.vibetranslate$translatedOverlay = translated;
        }
        if (ClientSessionRuntime.INSTANCE.shouldDisplayTranslation() &&
                (this.overlayMessageString == expectedOriginal || Objects.equals(this.overlayMessageString, expectedOriginal))) {
            this.overlayMessageString = translated;
        }
    }

    @Override
    public void vibetranslate$replaceTitleIfMatches(@NotNull Component expectedOriginal, @NotNull Component translated) {
        if (this.vibetranslate$rawTitle == expectedOriginal || Objects.equals(this.vibetranslate$rawTitle, expectedOriginal)) {
            this.vibetranslate$translatedTitle = translated;
        }
        if (ClientSessionRuntime.INSTANCE.shouldDisplayTranslation() &&
                (this.title == expectedOriginal || Objects.equals(this.title, expectedOriginal))) {
            this.title = translated;
        }
    }

    @Override
    public void vibetranslate$replaceSubtitleIfMatches(@NotNull Component expectedOriginal, @NotNull Component translated) {
        if (this.vibetranslate$rawSubtitle == expectedOriginal || Objects.equals(this.vibetranslate$rawSubtitle, expectedOriginal)) {
            this.vibetranslate$translatedSubtitle = translated;
        }
        if (ClientSessionRuntime.INSTANCE.shouldDisplayTranslation() &&
                (this.subtitle == expectedOriginal || Objects.equals(this.subtitle, expectedOriginal))) {
            this.subtitle = translated;
        }
    }

    @Inject(method = "tick(Z)V", at = @At("TAIL"))
    private void vibetranslate$onHudTick(boolean paused, CallbackInfo ci) {
        HudAltInspectController.INSTANCE.onClientTick();
        vibetranslate$syncActiveHudAltPeek();
    }

    //? if >=26.2 {
    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void vibetranslate$onHudExtractRenderState(
            GuiGraphicsExtractor graphics,
            DeltaTracker deltaTracker,
            CallbackInfo ci
    ) {
        HudCompanionOverlay.INSTANCE.renderOnHud(
                new HudCompanionOverlay.CompanionPainter() {
                    @Override
                    public void fillRect(int x1, int y1, int x2, int y2, int argb) {
                        graphics.fill(x1, y1, x2, y2, argb);
                    }

                    @Override
                    public void drawText(@NotNull Font font, @NotNull Component text, int x, int y, int argb) {
                        graphics.text(font, text, x, y, argb);
                    }

                    @Override
                    public void drawSequence(@NotNull Font font, @NotNull FormattedCharSequence seq, int x, int y, int argb) {
                        graphics.text(font, seq, x, y, argb);
                    }
                },
                graphics.guiWidth(),
                graphics.guiHeight(),
                this.overlayMessageTime
        );
    }
    //?}

    //? if >=1.21.1 && <26.2 {
    /*@Inject(method = "render", at = @At("TAIL"))
    private void vibetranslate$onGuiRender(
            GuiGraphics graphics,
            DeltaTracker deltaTracker,
            CallbackInfo ci
    ) {
        HudCompanionOverlay.INSTANCE.renderOnHud(
                new HudCompanionOverlay.CompanionPainter() {
                    @Override
                    public void fillRect(int x1, int y1, int x2, int y2, int argb) {
                        graphics.fill(x1, y1, x2, y2, argb);
                    }

                    @Override
                    public void drawText(@NotNull Font font, @NotNull Component text, int x, int y, int argb) {
                        graphics.drawString(font, text, x, y, argb);
                    }

                    @Override
                    public void drawSequence(@NotNull Font font, @NotNull FormattedCharSequence seq, int x, int y, int argb) {
                        graphics.drawString(font, seq, x, y, argb);
                    }
                },
                graphics.guiWidth(),
                graphics.guiHeight(),
                this.overlayMessageTime
        );
    }
    *///?}

    //? if <=1.20.1 {
    /*@Inject(method = "render", at = @At("TAIL"))
    private void vibetranslate$onGuiRenderLegacy(
            GuiGraphics graphics,
            float partialTick,
            CallbackInfo ci
    ) {
        HudCompanionOverlay.INSTANCE.renderOnHud(
                new HudCompanionOverlay.CompanionPainter() {
                    @Override
                    public void fillRect(int x1, int y1, int x2, int y2, int argb) {
                        graphics.fill(x1, y1, x2, y2, argb);
                    }

                    @Override
                    public void drawText(@NotNull Font font, @NotNull Component text, int x, int y, int argb) {
                        graphics.drawString(font, text, x, y, argb);
                    }

                    @Override
                    public void drawSequence(@NotNull Font font, @NotNull FormattedCharSequence seq, int x, int y, int argb) {
                        graphics.drawString(font, seq, x, y, argb);
                    }
                },
                graphics.guiWidth(),
                graphics.guiHeight(),
                this.overlayMessageTime
        );
    }
    *///?}

    @ModifyVariable(method = "setOverlayMessage", at = @At("HEAD"), argsOnly = true)
    private Component vibetranslate$onSetOverlayMessage(Component message) {
        this.vibetranslate$rawOverlay = message;
        this.vibetranslate$translatedOverlay = null;
        this.vibetranslate$lastAltShowTranslated = ClientSessionRuntime.INSTANCE.shouldDisplayTranslation();
        return WorldAndHudTranslationHook.INSTANCE.onHudSetOverlayMessage(this, message);
    }

    @ModifyVariable(method = "setTitle", at = @At("HEAD"), argsOnly = true)
    private Component vibetranslate$onSetTitle(Component title) {
        this.vibetranslate$rawTitle = title;
        this.vibetranslate$translatedTitle = null;
        this.vibetranslate$lastAltShowTranslated = ClientSessionRuntime.INSTANCE.shouldDisplayTranslation();
        return WorldAndHudTranslationHook.INSTANCE.onHudSetTitle(this, title);
    }

    @ModifyVariable(method = "setSubtitle", at = @At("HEAD"), argsOnly = true)
    private Component vibetranslate$onSetSubtitle(Component subtitle) {
        this.vibetranslate$rawSubtitle = subtitle;
        this.vibetranslate$translatedSubtitle = null;
        this.vibetranslate$lastAltShowTranslated = ClientSessionRuntime.INSTANCE.shouldDisplayTranslation();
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
                TextImportance.STANDARD_UI,
                McComponentLayoutGuard.Surface.HELD_ITEM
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
                TextImportance.STANDARD_UI,
                McComponentLayoutGuard.Surface.HELD_ITEM
        );
        return translated != null ? translated : original;
    }
    *///?}
}
