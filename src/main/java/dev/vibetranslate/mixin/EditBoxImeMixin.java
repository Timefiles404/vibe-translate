package dev.vibetranslate.mixin;

import dev.vibetranslate.common.bridge.EditBoxImeAccess;
import net.minecraft.client.gui.components.EditBox;
//? if >=26.2 {
import net.minecraft.client.gui.components.IMEPreeditOverlay;
import org.spongepowered.asm.mixin.Shadow;
//?}
import org.spongepowered.asm.mixin.Mixin;

@Mixin(EditBox.class)
public abstract class EditBoxImeMixin implements EditBoxImeAccess {

    //? if >=26.2 {
    @Shadow
    private IMEPreeditOverlay preeditOverlay;
    //?}

    @Override
    public boolean vibetranslate$isImePreeditActive() {
        //? if >=26.2 {
        return this.preeditOverlay != null;
        //?}
        //? if <26.2 {
        /*return false;
        *///?}
    }
}
