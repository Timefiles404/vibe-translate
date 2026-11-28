package dev.vibetranslate.mixin;

import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import dev.vibetranslate.common.runtime.ClientSessionRuntime;
import net.minecraft.client.gui.screens.inventory.BookViewScreen;
//? if >=26.2 {
import net.minecraft.client.gui.GuiGraphicsExtractor;
//?}
//? if <26.2 {
/*import net.minecraft.client.gui.GuiGraphics;
*///?}
//? if >=1.21.11 {
import net.minecraft.network.chat.Component;
//?}
//? if <=1.21.4 {
/*import net.minecraft.network.chat.FormattedText;
*///?}
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BookViewScreen.class)
public abstract class BookViewScreenMixin {

    @Shadow
    private int cachedPage;

    @Unique
    private long vibetranslate$lastBookRevision = -1L;

    @Unique
    private boolean vibetranslate$lastAltState = false;

    @Unique
    private void vibetranslate$syncPageInvalidation() {
        long rev = WorldAndHudTranslationHook.INSTANCE.currentBookRefreshRevision();
        boolean showTranslated = ClientSessionRuntime.INSTANCE.shouldDisplayTranslation();
        if (rev != this.vibetranslate$lastBookRevision || showTranslated != this.vibetranslate$lastAltState) {
            this.vibetranslate$lastBookRevision = rev;
            this.vibetranslate$lastAltState = showTranslated;
            this.cachedPage = -1;
        }
    }

    //? if >=26.2 {
    @Inject(method = "extractRenderState", at = @At("HEAD"))
    private void vibetranslate$onExtractRenderHead(
            GuiGraphicsExtractor graphics,
            int mouseX,
            int mouseY,
            float partialTick,
            CallbackInfo ci
    ) {
        vibetranslate$syncPageInvalidation();
    }
    //?}

    //? if <26.2 {
    /*@Inject(method = "render", at = @At("HEAD"))
    private void vibetranslate$onRenderHeadLegacy(
            GuiGraphics graphics,
            int mouseX,
            int mouseY,
            float partialTick,
            CallbackInfo ci
    ) {
        vibetranslate$syncPageInvalidation();
    }
    *///?}

    //? if >=1.21.11 {
    @Redirect(
            method = "visitText",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/screens/inventory/BookViewScreen$BookAccess;getPage(I)Lnet/minecraft/network/chat/Component;"
            ),
            require = 0
    )
    private Component vibetranslate$redirectBookPageModern(BookViewScreen.BookAccess access, int pageIndex) {
        Component original = access.getPage(pageIndex);
        Component translated = WorldAndHudTranslationHook.INSTANCE.translateBookPageComponent(original);
        return translated != null ? translated : original;
    }
    //?}

    //? if <=1.21.4 {
    /*@Redirect(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/screens/inventory/BookViewScreen$BookAccess;getPage(I)Lnet/minecraft/network/chat/FormattedText;"
            ),
            require = 0
    )
    private FormattedText vibetranslate$redirectBookPageLegacy(BookViewScreen.BookAccess access, int pageIndex) {
        FormattedText original = access.getPage(pageIndex);
        FormattedText translated = WorldAndHudTranslationHook.INSTANCE.translateBookPageFormatted(original);
        return translated != null ? translated : original;
    }
    *///?}
}
