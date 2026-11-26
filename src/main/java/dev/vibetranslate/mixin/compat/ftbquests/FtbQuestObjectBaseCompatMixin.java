package dev.vibetranslate.mixin.compat.ftbquests;

import dev.vibetranslate.common.hook.ModpackCompatTranslationHook;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "dev.ftb.mods.ftbquests.quest.QuestObjectBase", remap = false)
public abstract class FtbQuestObjectBaseCompatMixin {

    @Inject(method = "getTitle", at = @At("RETURN"), cancellable = true, remap = false, require = 0)
    private void vibetranslate$onGetTitle(CallbackInfoReturnable<Component> cir) {
        Component original = cir.getReturnValue();
        Component translated = ModpackCompatTranslationHook.INSTANCE.translateModpackComponent(original);
        if (translated != null && translated != original) {
            cir.setReturnValue(translated);
        }
    }
}
