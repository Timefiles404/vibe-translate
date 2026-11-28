package dev.vibetranslate.core.ux

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class AltDisplayMode {
    /** Default: display translated text; hold Alt to peek original text. */
    DEFAULT_TRANSLATED_ALT_ORIGINAL,

    /** Default: display original text; hold Alt to peek translated text (drag-annotate chat directly without Alt). */
    DEFAULT_ORIGINAL_ALT_TRANSLATED,
}

enum class CompanionDockMode(val labelZh: String) {
    AUTO("自动避让"),
    BOTTOM_CENTER("底部上方"),
    TOP_CENTER("中上方"),
    TOP_LEFT("左上"),
    TOP_RIGHT("右上"),
}

@Serializable
data class UxPreferences(
    val altDisplayMode: AltDisplayMode = AltDisplayMode.DEFAULT_TRANSLATED_ALT_ORIGINAL,
    val companionEnabled: Boolean = true,
    /** Background opacity in 0.35..0.95 (default 0.78 = comfortable translucent dark glass). */
    val companionOpacity: Float = 0.78f,
    val companionDock: CompanionDockMode = CompanionDockMode.AUTO,
    /** Normalized custom position (0..1) when user drags the companion card in Double-Alt freeze mode; <0 uses [companionDock]. */
    val companionCustomX: Float = -1f,
    val companionCustomY: Float = -1f,
) {
    val hasCustomCompanionPosition: Boolean
        get() = companionCustomX in 0f..1f && companionCustomY in 0f..1f

    fun clamped(): UxPreferences = copy(
        companionOpacity = companionOpacity.coerceIn(0.35f, 0.95f),
        companionCustomX = if (companionCustomX < 0f) -1f else companionCustomX.coerceIn(0.01f, 0.99f),
        companionCustomY = if (companionCustomY < 0f) -1f else companionCustomY.coerceIn(0.01f, 0.99f),
    )

    companion object {
        val DEFAULT = UxPreferences()
    }
}

/**
 * Atomic JSON store for lightweight client UX preferences (`<configRoot>/ux-preferences.json`).
 */
class UxPreferencesStore(private val configRoot: Path) {

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val filePath: Path = configRoot.resolve("ux-preferences.json")

    fun load(): UxPreferences {
        if (!Files.exists(filePath)) return UxPreferences.DEFAULT
        return runCatching {
            val raw = Files.readString(filePath, StandardCharsets.UTF_8)
            json.decodeFromString<UxPreferences>(raw).clamped()
        }.getOrDefault(UxPreferences.DEFAULT)
    }

    fun save(prefs: UxPreferences) {
        val clamped = prefs.clamped()
        runCatching {
            Files.createDirectories(configRoot)
            val tmp = configRoot.resolve("ux-preferences.json.tmp")
            Files.writeString(tmp, json.encodeToString(clamped), StandardCharsets.UTF_8)
            Files.move(tmp, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.onFailure {
            runCatching {
                Files.createDirectories(configRoot)
                Files.writeString(filePath, json.encodeToString(clamped), StandardCharsets.UTF_8)
            }
        }
    }
}
