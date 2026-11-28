package dev.vibetranslate.mixin;

import dev.vibetranslate.common.bridge.McResourcePackFontRegistry;
import dev.vibetranslate.common.hook.ClientLanguageHook;
import java.util.List;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.server.packs.resources.ResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientLanguage.class)
public abstract class ClientLanguageMixin {

    @Inject(method = "loadFrom", at = @At("HEAD"))
    private static void vibetranslate$onLoadFrom(
            ResourceManager resourceManager,
            List<String> filenames,
            boolean defaultRightToLeft,
            CallbackInfoReturnable<ClientLanguage> cir
    ) {
        ClientLanguageHook.INSTANCE.clearDynamicOverrides();
        McResourcePackFontRegistry.INSTANCE.onResourceReload();
    }

    @Inject(method = "getOrDefault", at = @At("RETURN"), cancellable = true)
    private void vibetranslate$onGetOrDefault(
            String key,
            String defaultValue,
            CallbackInfoReturnable<String> cir
    ) {
        String original = cir.getReturnValue();
        String updated = ClientLanguageHook.INSTANCE.onGetOrDefault(key, original);
        if (updated != null && !updated.equals(original)) {
            cir.setReturnValue(updated);
        }
    }
}
