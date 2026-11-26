package dev.vibetranslate.mixin;

import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import dev.vibetranslate.core.model.TextImportance;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Team;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PlayerTeam.class)
public abstract class PlayerTeamMixin {

    @Inject(method = "formatNameForTeam", at = @At("RETURN"), cancellable = true)
    private static void vibetranslate$onFormatNameForTeam(
            Team team,
            Component playerName,
            CallbackInfoReturnable<MutableComponent> cir
    ) {
        if (team == null || !Minecraft.getInstance().isSameThread()) return;
        MutableComponent original = cir.getReturnValue();
        MutableComponent translated = WorldAndHudTranslationHook.INSTANCE.translateMutableFrameComponent(
                original,
                TextImportance.EPHEMERAL_HUD
        );
        if (translated != null && translated != original) {
            cir.setReturnValue(translated);
        }
    }
}
