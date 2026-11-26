package dev.vibetranslate.platform

import dev.vibetranslate.common.VibeTranslateClient

//? if fabric {
import net.fabricmc.api.ClientModInitializer

object VibeTranslateFabricClient : ClientModInitializer {
    override fun onInitializeClient() {
        VibeTranslateClient.init("Fabric")
    }
}
//?}

//? if neoforge {
/*import dev.vibetranslate.core.VibeTranslateCore
import net.neoforged.api.distmarker.Dist
import net.neoforged.fml.common.Mod

@Mod(value = VibeTranslateCore.MOD_ID, dist = [Dist.CLIENT])
class VibeTranslateNeoForge {
    init {
        VibeTranslateClient.init("NeoForge")
    }
}
*///?}

//? if forge {
/*import dev.vibetranslate.core.VibeTranslateCore
import net.minecraftforge.api.distmarker.Dist
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.loading.FMLEnvironment

@Mod(VibeTranslateCore.MOD_ID)
class VibeTranslateForge {
    init {
        if (FMLEnvironment.dist == Dist.CLIENT) {
            VibeTranslateClient.init("Forge")
        }
    }
}
*///?}
