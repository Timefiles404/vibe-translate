package dev.vibetranslate.mixin;

import dev.vibetranslate.common.hook.ScreenTitleSyncAccess;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
//? if >=26.2 {
import net.minecraft.client.gui.GuiGraphicsExtractor;
//?}
//? if <26.2 {
/*import net.minecraft.client.gui.GuiGraphics;
*///?}
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractContainerScreen.class)
public abstract class AbstractContainerScreenMixin {

    //? if >=26.2 {
    @Inject(method = "extractLabels", at = @At("HEAD"))
    private void vibetranslate$onExtractLabels(GuiGraphicsExtractor graphics, int mouseX, int mouseY, CallbackInfo ci) {
        if (this instanceof ScreenTitleSyncAccess sync) {
            sync.vibetranslate$syncContainerTitle();
        }
    }
    //?}

    //? if <26.2 {
    /*@Inject(method = "renderLabels", at = @At("HEAD"))
    private void vibetranslate$onRenderLabels(GuiGraphics graphics, int mouseX, int mouseY, CallbackInfo ci) {
        if (this instanceof ScreenTitleSyncAccess sync) {
            sync.vibetranslate$syncContainerTitle();
        }
    }
    *///?}
}
