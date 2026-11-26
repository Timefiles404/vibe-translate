package dev.vibetranslate.mixin.compat.patchouli;

import dev.vibetranslate.common.hook.ModpackCompatTranslationHook;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Pseudo
@Mixin(targets = "vazkii.patchouli.client.book.text.BookTextParser", remap = false)
public abstract class PatchouliBookTextParserCompatMixin {

    @ModifyVariable(method = "parse", at = @At("HEAD"), argsOnly = true, remap = false, require = 0)
    private Component vibetranslate$translateBeforeParse(Component text) {
        Component translated = ModpackCompatTranslationHook.INSTANCE.translatePatchouliMarkupComponent(text);
        return translated != null ? translated : text;
    }
}
