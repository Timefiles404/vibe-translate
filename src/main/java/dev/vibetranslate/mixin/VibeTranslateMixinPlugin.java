package dev.vibetranslate.mixin;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Semantic Mixin configuration plugin for Vibe Translate.
 * Allows version-gated or mod-compatibility-gated Mixin activation across 1.20.1..26.3.
 */
public final class VibeTranslateMixinPlugin implements IMixinConfigPlugin {
    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.startsWith("dev.vibetranslate.mixin.compat.ftbquests.")) {
            return isModLoadedEarly("ftbquests");
        }
        if (mixinClassName.startsWith("dev.vibetranslate.mixin.compat.patchouli.")) {
            return isModLoadedEarly("patchouli");
        }
        return true;
    }

    private static boolean isModLoadedEarly(String modId) {
        // 1. Fabric Loader
        try {
            Class<?> fabricLoader = Class.forName("net.fabricmc.loader.api.FabricLoader");
            Object instance = fabricLoader.getMethod("getInstance").invoke(null);
            return (Boolean) fabricLoader.getMethod("isModLoaded", String.class).invoke(instance, modId);
        } catch (ClassNotFoundException ignored) {
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }

        // 2. NeoForge LoadingModList (1.21.x / 26.x)
        try {
            Class<?> neoList = Class.forName("net.neoforged.fml.loading.LoadingModList");
            Object list = neoList.getMethod("get").invoke(null);
            if (list != null) {
                return list.getClass().getMethod("getModFileById", String.class).invoke(list, modId) != null;
            }
        } catch (ClassNotFoundException ignored) {
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }

        // 3. LexForge FMLLoader (1.20.1)
        try {
            Class<?> fmlLoader = Class.forName("net.minecraftforge.fml.loading.FMLLoader");
            Object list = fmlLoader.getMethod("getLoadingModList").invoke(null);
            if (list != null) {
                return list.getClass().getMethod("getModFileById", String.class).invoke(list, modId) != null;
            }
        } catch (ClassNotFoundException ignored) {
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }

        return false;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
