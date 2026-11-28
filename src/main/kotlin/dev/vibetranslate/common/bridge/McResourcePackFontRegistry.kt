package dev.vibetranslate.common.bridge

import dev.vibetranslate.core.pipeline.ResourcePackFontAnalyzer
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import net.minecraft.client.Minecraft
//? if >=1.21.11 {
import net.minecraft.resources.Identifier
//?} else {
/*import net.minecraft.resources.ResourceLocation
*///?}

/**
 * Runtime Minecraft `ResourceManager` bridge for [ResourcePackFontAnalyzer].
 *
 * Lazily parses `assets/<namespace>/font/<path>.json` stacks from all active resource packs
 * (including downloaded server resource packs like Wynncraft, Mine In Abyss, Origin Realms,
 * ItemsAdder/Oraxen) and caches immutable [ResourcePackFontAnalyzer.ParsedFontProfile]s in RAM.
 *
 * Automatically invalidated whenever `ClientLanguage#loadFrom` runs on resource pack reload.
 */
object McResourcePackFontRegistry {

    private val profileCache = ConcurrentHashMap<String, ResourcePackFontAnalyzer.ParsedFontProfile>()

    fun onResourceReload() {
        profileCache.clear()
    }

    fun getProfile(rawFontId: String?): ResourcePackFontAnalyzer.ParsedFontProfile {
        val normalized = ResourcePackFontAnalyzer.normalizeFontId(rawFontId ?: "minecraft:default")
        profileCache[normalized]?.let { return it }

        val computed = loadAndAnalyze(normalized)
        profileCache[normalized] = computed
        return computed
    }

    private fun loadAndAnalyze(normalizedFontId: String): ResourcePackFontAnalyzer.ParsedFontProfile {
        val docs = readFontJsonStack(normalizedFontId)
        return ResourcePackFontAnalyzer.analyzeFontStack(
            fontId = normalizedFontId,
            jsonDocuments = docs,
            referenceLoader = { refId -> readFontJsonStack(refId) },
        )
    }

    private fun readFontJsonStack(normalizedFontId: String): List<String> {
        val mc = Minecraft.getInstance() ?: return emptyList()
        val rm = mc.resourceManager ?: return emptyList()

        val ns = normalizedFontId.substringBefore(':', "minecraft")
        val path = normalizedFontId.substringAfter(':', normalizedFontId)
        val resourceStr = "$ns:font/$path.json"

        return runCatching {
            //? if >=1.21.11 {
            val id = Identifier.tryParse(resourceStr) ?: return emptyList()
            //?} else {
            /*val id = ResourceLocation.tryParse(resourceStr) ?: return emptyList()
            *///?}
            val stack = rm.getResourceStack(id)
            if (stack.isEmpty()) return emptyList()
            val out = ArrayList<String>(stack.size)
            for (res in stack) {
                runCatching {
                    res.open().use { input ->
                        BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).use { reader ->
                            out.add(reader.readText())
                        }
                    }
                }
            }
            out
        }.getOrDefault(emptyList())
    }
}
