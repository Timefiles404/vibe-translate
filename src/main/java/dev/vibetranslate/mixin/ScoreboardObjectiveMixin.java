package dev.vibetranslate.mixin;

import dev.vibetranslate.common.bridge.McComponentLayoutGuard;
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import dev.vibetranslate.core.model.TextImportance;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.scores.Objective;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Objective.class)
public abstract class ScoreboardObjectiveMixin {

    @Inject(method = "getDisplayName", at = @At("RETURN"), cancellable = true)
    private void vibetranslate$onGetDisplayName(CallbackInfoReturnable<Component> cir) {
        if (!Minecraft.getInstance().isSameThread()) return;
        Component original = cir.getReturnValue();
        Component translated = WorldAndHudTranslationHook.INSTANCE.translateFrameComponent(
                original,
                TextImportance.EPHEMERAL_HUD,
                McComponentLayoutGuard.Surface.SCOREBOARD
        );
        if (translated != null && translated != original) {
            cir.setReturnValue(translated);
        }
    }
}
