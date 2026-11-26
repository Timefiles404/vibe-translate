package dev.vibetranslate.mixin;

import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import dev.vibetranslate.core.model.TextImportance;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Entity.class)
public abstract class EntityCustomNameMixin {

    @Inject(method = "getCustomName", at = @At("RETURN"), cancellable = true)
    private void vibetranslate$onGetCustomName(CallbackInfoReturnable<Component> cir) {
        Component original = cir.getReturnValue();
        if (original == null || !Minecraft.getInstance().isSameThread()) return;
        Component translated = WorldAndHudTranslationHook.INSTANCE.translateFrameComponent(
                original,
                TextImportance.STANDARD_UI
        );
        if (translated != null && translated != original) {
            cir.setReturnValue(translated);
        }
    }
}
