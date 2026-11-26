package dev.vibetranslate.mixin.compat.ftbquests;

import dev.vibetranslate.common.hook.ModpackCompatTranslationHook;
import java.util.List;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "dev.ftb.mods.ftbquests.quest.Quest", remap = false)
public abstract class FtbQuestCompatMixin {

    @Inject(method = "getSubtitle", at = @At("RETURN"), cancellable = true, remap = false, require = 0)
    private void vibetranslate$onGetSubtitle(CallbackInfoReturnable<Component> cir) {
        Component original = cir.getReturnValue();
        Component translated = ModpackCompatTranslationHook.INSTANCE.translateModpackComponent(original);
        if (translated != null && translated != original) {
            cir.setReturnValue(translated);
        }
    }

    @Inject(method = "getDescription", at = @At("RETURN"), cancellable = true, remap = false, require = 0)
    private void vibetranslate$onGetDescription(CallbackInfoReturnable<List<Component>> cir) {
        List<Component> original = cir.getReturnValue();
        List<Component> translated = ModpackCompatTranslationHook.INSTANCE.translateModpackComponentList(original);
        if (translated != null && translated != original) {
            cir.setReturnValue(translated);
        }
    }
}
