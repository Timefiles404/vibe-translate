package dev.vibetranslate.mixin;

import dev.vibetranslate.common.ux.InlineAnnotationOverlay;
import dev.vibetranslate.common.ux.OutboundChatCapsuleController;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
//? if >=26.2 {
import net.minecraft.client.gui.GuiGraphicsExtractor;
//?}
//? if <26.2 {
/*import net.minecraft.client.gui.GuiGraphics;
*///?}
//? if >=1.21.11 {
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

@Mixin(ChatScreen.class)
public abstract class ChatScreenMixin extends Screen {

    @Shadow
    protected EditBox input;

    protected ChatScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "removed", at = @At("TAIL"))
    private void vibetranslate$onRemoved(CallbackInfo ci) {
        InlineAnnotationOverlay.INSTANCE.onScreenClosed();
        OutboundChatCapsuleController.INSTANCE.onChatScreenClosed();
    }

    //? if >=1.21.11 {
    @Inject(method = "keyPressed", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onKeyPressedModern(KeyEvent event, CallbackInfoReturnable<Boolean> cir) {
        if (InlineAnnotationOverlay.INSTANCE.onKeyPressed(event.key())) {
            cir.setReturnValue(true);
            cir.cancel();
            return;
        }
        ChatScreen self = (ChatScreen) (Object) this;
        if (OutboundChatCapsuleController.INSTANCE.onKeyPressed(self, this.input, event.key())) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onMouseClickedModern(
            MouseButtonEvent event,
            boolean doubleClick,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseClicked(event.x(), event.y(), event.button())) {
            cir.setReturnValue(true);
            cir.cancel();
            return;
        }
        ChatScreen self = (ChatScreen) (Object) this;
        if (OutboundChatCapsuleController.INSTANCE.onMouseClicked(
                self,
                this.input,
                event.x(),
                event.y(),
                event.button()
        )) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseDragged(event.x(), event.y(), event.button())) {
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseReleased(event.x(), event.y(), event.button())) {
            return true;
        }
        return super.mouseReleased(event);
    }
    //?}

    //? if <=1.21.4 {
    /*@Inject(method = "keyPressed", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onKeyPressedLegacy(
            int keyCode,
            int scanCode,
            int modifiers,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (InlineAnnotationOverlay.INSTANCE.onKeyPressed(keyCode)) {
            cir.setReturnValue(true);
            cir.cancel();
            return;
        }
        ChatScreen self = (ChatScreen) (Object) this;
        if (OutboundChatCapsuleController.INSTANCE.onKeyPressed(self, this.input, keyCode)) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onMouseClickedLegacy(
            double mouseX,
            double mouseY,
            int button,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseClicked(mouseX, mouseY, button)) {
            cir.setReturnValue(true);
            cir.cancel();
            return;
        }
        ChatScreen self = (ChatScreen) (Object) this;
        if (OutboundChatCapsuleController.INSTANCE.onMouseClicked(
                self,
                this.input,
                mouseX,
                mouseY,
                button
        )) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseDragged(mouseX, mouseY, button)) {
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (InlineAnnotationOverlay.INSTANCE.onMouseReleased(mouseX, mouseY, button)) {
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }
    *///?}

    //? if >=1.21.1 {
    @Inject(method = "mouseScrolled", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onMouseScrolledModern(
            double mouseX,
            double mouseY,
            double scrollX,
            double scrollY,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (OutboundChatCapsuleController.INSTANCE.onMouseScrolled(mouseX, mouseY, scrollY)) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }
    //?}

    //? if <=1.20.1 {
    /*@Inject(method = "mouseScrolled", at = @At("HEAD"), cancellable = true)
    private void vibetranslate$onMouseScrolledLegacy(
            double mouseX,
            double mouseY,
            double delta,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (OutboundChatCapsuleController.INSTANCE.onMouseScrolled(mouseX, mouseY, delta)) {
            cir.setReturnValue(true);
            cir.cancel();
        }
    }
    *///?}

    //? if >=26.2 {
    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void vibetranslate$onExtractRenderState(
            GuiGraphicsExtractor graphics,
            int mouseX,
            int mouseY,
            float partialTick,
            CallbackInfo ci
    ) {
        InlineAnnotationOverlay.INSTANCE.renderChatOverlay(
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
        OutboundChatCapsuleController.INSTANCE.renderOverlay(
                this.input,
                this.width,
                this.height,
                mouseX,
                mouseY,
                new OutboundChatCapsuleController.CapsulePainter() {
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
    /*@Inject(method = "render", at = @At("TAIL"))
    private void vibetranslate$onRenderLegacy(
            GuiGraphics graphics,
            int mouseX,
            int mouseY,
            float partialTick,
            CallbackInfo ci
    ) {
        InlineAnnotationOverlay.INSTANCE.renderChatOverlay(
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
        OutboundChatCapsuleController.INSTANCE.renderOverlay(
                this.input,
                this.width,
                this.height,
                mouseX,
                mouseY,
                new OutboundChatCapsuleController.CapsulePainter() {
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
}
