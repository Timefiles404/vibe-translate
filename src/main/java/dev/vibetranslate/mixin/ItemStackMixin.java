package dev.vibetranslate.mixin;

import dev.vibetranslate.common.hook.TooltipTranslationHook;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
//? if >=1.21.1 {
import net.minecraft.world.item.Item;
//?}
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ItemStack.class)
public abstract class ItemStackMixin {

    //? if >=1.21.1 {
    @Inject(method = "getTooltipLines", at = @At("RETURN"), cancellable = true)
    private void vibetranslate$onGetTooltipLines(
            Item.TooltipContext tooltipContext,
            Player player,
            TooltipFlag tooltipFlag,
            CallbackInfoReturnable<List<Component>> cir
    ) {
        List<Component> current = cir.getReturnValue();
        List<Component> transformed = TooltipTranslationHook.INSTANCE.transformTooltipLines(current);
        if (transformed != null && transformed != current) {
            cir.setReturnValue(transformed);
        }
    }
    //?}

    //? if 1.20.1 {
    /*@Inject(method = "getTooltipLines", at = @At("RETURN"), cancellable = true)
    private void vibetranslate$onGetTooltipLinesLegacy(
            Player player,
            TooltipFlag tooltipFlag,
            CallbackInfoReturnable<List<Component>> cir
    ) {
        List<Component> current = cir.getReturnValue();
        List<Component> transformed = TooltipTranslationHook.INSTANCE.transformTooltipLines(current);
        if (transformed != null && transformed != current) {
            cir.setReturnValue(transformed);
        }
    }
    *///?}
}
