package dev.vibetranslate.mixin;

import dev.vibetranslate.common.bridge.McComponentLayoutGuard;
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import dev.vibetranslate.core.model.TextImportance;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.BossEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BossEvent.class)
public abstract class BossEventMixin {

    @Inject(method = "getName", at = @At("RETURN"), cancellable = true)
    private void vibetranslate$onGetBossName(CallbackInfoReturnable<Component> cir) {
        if (!Minecraft.getInstance().isSameThread()) return;
        Component original = cir.getReturnValue();
        WorldAndHudTranslationHook.INSTANCE.recordRawBossBar(original);
        Component translated = WorldAndHudTranslationHook.INSTANCE.translateFrameComponent(
                original,
                TextImportance.EPHEMERAL_HUD,
                McComponentLayoutGuard.Surface.BOSS_BAR
        );
        if (translated != null && translated != original) {
            cir.setReturnValue(translated);
        }
    }
}
