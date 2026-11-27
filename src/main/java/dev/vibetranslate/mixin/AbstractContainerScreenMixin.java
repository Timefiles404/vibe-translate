package dev.vibetranslate.mixin;

import dev.vibetranslate.common.hook.ScreenTitleSyncAccess;
import dev.vibetranslate.common.hook.TooltipTranslationHook;
import dev.vibetranslate.common.ux.InlineAnnotationOverlay;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
//? if >=26.2 {
import net.minecraft.client.gui.GuiGraphicsExtractor;
//?}
//? if <26.2 {
/*import net.minecraft.client.gui.GuiGraphics;
*///?}
//? if >=1.21.11 {
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
//?}
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(AbstractContainerScreen.class)
public abstract class AbstractContainerScreenMixin extends Screen {

    @Shadow
    protected Slot hoveredSlot;

    @Shadow
    protected abstract List<Component> getTooltipFromContainerItem(ItemStack stack);

    protected AbstractContainerScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "removed", at = @At("TAIL"))
    private void vibetranslate$onContainerRemoved(CallbackInfo ci) {
        InlineAnnotationOverlay.INSTANCE.onScreenClosed();
    }

    //? if >=26.2 {
    @Inject(method = "extractLabels", at = @At("HEAD"))
    private void vibetranslate$onExtractLabels(GuiGraphicsExtractor graphics, int mouseX, int mouseY, CallbackInfo ci) {
        if (this instanceof ScreenTitleSyncAccess sync) {
            sync.vibetranslate$syncContainerTitle();
        }
    }

    @Inject(method = "extractTooltip", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onExtractTooltip(GuiGraphicsExtractor graphics, int mouseX, int mouseY, CallbackInfo ci) {
        ItemStack hoveredStack = vibetranslate$getHoveredStack();
        List<Component> rawLines = vibetranslate$captureRawHoveredTooltip(hoveredStack);
        if (InlineAnnotationOverlay.INSTANCE.onContainerTooltipFrame(
                hoveredStack,
                rawLines,
                mouseX,
                mouseY,
                this.width,
                this.height
        )) {
            ci.cancel();
        }
    }

    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void vibetranslate$onExtractRenderState(
            GuiGraphicsExtractor graphics,
            int mouseX,
            int mouseY,
            float partialTick,
            CallbackInfo ci
    ) {
        InlineAnnotationOverlay.INSTANCE.renderContainerOverlay(
                this.width,
                this.height,
                mouseX,
                mouseY,
                new InlineAnnotationOverlay.OverlayPainter() {
                    @Override
                    public void fillRect(int x1, int y1, int x2, int y2, int argb) {
                        graphics.fill(x1, y1, x2, y2, argb);
                    }

                    @Override
                    public void drawText(@NotNull Font font, @NotNull Component text, int x, int y, int argb) {
                        graphics.text(font, text, x, y, argb);
                    }
                }
        );
    }
    //?}

    //? if <26.2 {
    /*@Inject(method = "renderLabels", at = @At("HEAD"))
    private void vibetranslate$onRenderLabels(GuiGraphics graphics, int mouseX, int mouseY, CallbackInfo ci) {
        if (this instanceof ScreenTitleSyncAccess sync) {
            sync.vibetranslate$syncContainerTitle();
        }
    }

    @Inject(method = "renderTooltip", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onRenderTooltip(GuiGraphics graphics, int mouseX, int mouseY, CallbackInfo ci) {
        ItemStack hoveredStack = vibetranslate$getHoveredStack();
        List<Component> rawLines = vibetranslate$captureRawHoveredTooltip(hoveredStack);
        if (InlineAnnotationOverlay.INSTANCE.onContainerTooltipFrame(
                hoveredStack,
                rawLines,
                mouseX,
                mouseY,
                this.width,
                this.height
        )) {
            ci.cancel();
        }
    }

    @Inject(method = "render", at = @At("TAIL"))
    private void vibetranslate$onRenderContainer(
            GuiGraphics graphics,
            int mouseX,
            int mouseY,
            float partialTick,
            CallbackInfo ci
    ) {
        InlineAnnotationOverlay.INSTANCE.renderContainerOverlay(
                this.width,
                this.height,
                mouseX,
                mouseY,
                new InlineAnnotationOverlay.OverlayPainter() {
                    @Override
                    public void fillRect(int x1, int y1, int x2, int y2, int argb) {
                        graphics.fill(x1, y1, x2, y2, argb);
                    }

                    @Override
                    public void drawText(@NotNull Font font, @NotNull Component text, int x, int y, int argb) {
                        graphics.drawString(font, text, x, y, argb);
                    }
                }
        );
    }
    *///?}

    //? if >=1.21.11 {
    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onContainerMouseClickedModern(
            MouseButtonEvent event,
            boolean doubleClick,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseClicked(event.x(), event.y(), event.button())) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Inject(method = "mouseDragged", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onContainerMouseDraggedModern(
            MouseButtonEvent event,
            double dragX,
            double dragY,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseDragged(event.x(), event.y(), event.button())) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Inject(method = "mouseReleased", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onContainerMouseReleasedModern(
            MouseButtonEvent event,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseReleased(event.x(), event.y(), event.button())) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Inject(method = "keyPressed", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onContainerKeyPressedModern(
            KeyEvent event,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (InlineAnnotationOverlay.INSTANCE.onKeyPressed(event.key())) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        int cp = event.codepoint();
        if (cp >= 0 && cp <= Character.MAX_VALUE && InlineAnnotationOverlay.INSTANCE.onCharTyped((char) cp)) {
            return true;
        }
        return super.charTyped(event);
    }
    //?}

    //? if <=1.21.4 {
    /*@Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onContainerMouseClickedLegacy(
            double mouseX,
            double mouseY,
            int button,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseClicked(mouseX, mouseY, button)) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Inject(method = "mouseDragged", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onContainerMouseDraggedLegacy(
            double mouseX,
            double mouseY,
            int button,
            double dragX,
            double dragY,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseDragged(mouseX, mouseY, button)) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Inject(method = "mouseReleased", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onContainerMouseReleasedLegacy(
            double mouseX,
            double mouseY,
            int button,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseReleased(mouseX, mouseY, button)) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Inject(method = "keyPressed", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onContainerKeyPressedLegacy(
            int keyCode,
            int scanCode,
            int modifiers,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (InlineAnnotationOverlay.INSTANCE.onKeyPressed(keyCode)) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Override
    public boolean charTyped(char codePoint, int modifiers) {
        if (InlineAnnotationOverlay.INSTANCE.onCharTyped(codePoint)) {
            return true;
        }
        return super.charTyped(codePoint, modifiers);
    }
    *///?}

    private ItemStack vibetranslate$getHoveredStack() {
        if (this.hoveredSlot == null || !this.hoveredSlot.hasItem()) {
            return null;
        }
        ItemStack stack = this.hoveredSlot.getItem();
        return stack.isEmpty() ? null : stack;
    }

    private List<Component> vibetranslate$captureRawHoveredTooltip(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        return TooltipTranslationHook.INSTANCE.withForcedRawPeek(() -> this.getTooltipFromContainerItem(stack));
    }
}
