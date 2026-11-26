package dev.vibetranslate.mixin.compat.patchouli;

import dev.vibetranslate.common.hook.ModpackCompatTranslationHook;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "vazkii.patchouli.client.book.BookCategory", remap = false)
public abstract class PatchouliBookCategoryCompatMixin {

    @Inject(method = "getName", at = @At("RETURN"), cancellable = true, remap = false, require = 0)
    private void vibetranslate$onGetName(CallbackInfoReturnable<Component> cir) {
        Component original = cir.getReturnValue();
        Component translated = ModpackCompatTranslationHook.INSTANCE.translateModpackComponent(original);
        if (translated != null && translated != original) {
            cir.setReturnValue(translated);
        }
    }
}
