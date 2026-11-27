package dev.vibetranslate.mixin;

import dev.vibetranslate.common.hook.WorldAndHudTranslationHook;
import dev.vibetranslate.core.model.TextImportance;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
//? if >=1.21.4 {
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
//?}
//? if <=1.21.1 {
/*import org.spongepowered.asm.mixin.injection.ModifyVariable;
*///?}

/**
 * Pure display-only entity overhead nametag translator on `EntityRenderer`.
 *
 * Intentionally NEVER mutates `Entity#getCustomName()`, preventing side effects on
 * invisible `ArmorStand` holograms, custom entity models, `EntityCulling`, or server shaders,
 * and skipping real `Player` overhead nametags.
 */
@Mixin(EntityRenderer.class)
public abstract class EntityCustomNameMixin<T extends Entity> {

    //? if >=1.21.4 {
    @Inject(method = "getNameTag", at = @At("RETURN"), cancellable = true)
    private void vibetranslate$onGetNameTag(T entity, CallbackInfoReturnable<Component> cir) {
        if (entity instanceof Player) return;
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
    //?}

    //? if <=1.21.1 {
    /*@ModifyVariable(method = "renderNameTag", at = @At("HEAD"), argsOnly = true)
    private Component vibetranslate$onRenderNameTagLegacy(Component displayName, T entity) {
        if (entity instanceof Player || displayName == null || !Minecraft.getInstance().isSameThread()) {
            return displayName;
        }
        Component translated = WorldAndHudTranslationHook.INSTANCE.translateFrameComponent(
                displayName,
                TextImportance.STANDARD_UI
        );
        return translated != null ? translated : displayName;
    }
    *///?}
}
