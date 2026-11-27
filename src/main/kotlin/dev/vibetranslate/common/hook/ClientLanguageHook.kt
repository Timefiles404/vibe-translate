package dev.vibetranslate.common.hook

import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.TextImportance
import dev.vibetranslate.core.pipeline.TranslationCoordinator
import java.util.concurrent.ConcurrentHashMap

/**
 * Modpack "translate-as-you-see" lazy hook on `ClientLanguage#getOrDefault`.
 *
 * Only translates keys when the player's preferred language is non-English and the resolved string
 * fell back to untranslated foreign text, writing completed translations into an in-memory overlay
 * and the `pack:<hash>` L2 cache with zero startup stall.
 */
object ClientLanguageHook {

    private val dynamicOverrides = ConcurrentHashMap<String, String>(2048)
    private val skippedKeys = ConcurrentHashMap.newKeySet<String>()
    private val pendingKeys = ConcurrentHashMap.newKeySet<String>()
    private val reentrancyGuard = ThreadLocal.withInitial { false }

    private val ignoredKeyPrefixes = listOf(
        "key.keyboard.",
        "key.mouse.",
        "options.gamma",
        "narrator.",
        "debug.",
    )

    fun onGetOrDefault(key: String?, resolvedValue: String?): String? {
        if (key.isNullOrEmpty() || resolvedValue.isNullOrEmpty()) return resolvedValue
        if (reentrancyGuard.get()) return resolvedValue

        // Fast O(1) hit for already-translated, skipped, or currently in-flight modpack keys
        dynamicOverrides[key]?.let { return it }
        if (skippedKeys.contains(key) || pendingKeys.contains(key)) return resolvedValue

        // Ignore raw unresolved translation keys (where value == key, e.g. missing resource entry)
        if (resolvedValue == key) return resolvedValue
        if (ignoredKeyPrefixes.any { key.startsWith(it) }) {
            skippedKeys.add(key)
            return resolvedValue
        }

        // Preserve strings with complex C-style positional format specifiers (%1$s, %d) from corrupting String.format;
        // simple plain localized names/descriptions without % formatters are translated safely.
        if (resolvedValue.contains('%')) {
            skippedKeys.add(key)
            return resolvedValue
        }

        reentrancyGuard.set(true)
        try {
            ClientSessionRuntime.ensureBootstrapped()
            val packBoundary = ClientSessionRuntime.packBoundary
            val userLang = ClientSessionRuntime.profiler.preferredLanguage()
            if (Languages.isSameLanguageFamily(userLang, Languages.EN)) {
                return resolvedValue
            }

            return when (
                val res = ClientSessionRuntime.coordinator.resolveSyncOrEnqueue(
                    boundary = packBoundary,
                    rawText = resolvedValue,
                    importance = TextImportance.STANDARD_UI,
                    onTranslatedReady = { translated ->
                        pendingKeys.remove(key)
                        dynamicOverrides[key] = translated
                    },
                )
            ) {
                is TranslationCoordinator.SyncResolution.Hit -> {
                    pendingKeys.remove(key)
                    dynamicOverrides[key] = res.translated
                    res.translated
                }
                is TranslationCoordinator.SyncResolution.Bypassed -> {
                    if (packBoundary.state == dev.vibetranslate.core.boundary.BoundaryState.ACTIVE) {
                        skippedKeys.add(key)
                    }
                    resolvedValue
                }
                is TranslationCoordinator.SyncResolution.MissPending -> {
                    pendingKeys.add(key)
                    resolvedValue
                }
            }
        } catch (t: Throwable) {
            ClientSessionRuntime.recordHookErrorSafely("ClientLanguageHook", t)
            return resolvedValue
        } finally {
            reentrancyGuard.set(false)
        }
    }

    fun clearDynamicOverrides() {
        dynamicOverrides.clear()
        skippedKeys.clear()
        pendingKeys.clear()
    }
}
