package dev.vibetranslate.common

import dev.vibetranslate.core.VibeTranslateCore
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Shared client bootstrap invoked by Fabric, NeoForge, and Legacy Forge entrypoints.
 */
object VibeTranslateClient {
    val logger: Logger = LoggerFactory.getLogger(VibeTranslateCore.MOD_ID)

    @Volatile
    var initialized: Boolean = false
        private set

    fun init(platformName: String) {
        if (initialized) return
        initialized = true
        logger.info(
            "[{}] Initialized zero-GUI client runtime on {} (schema v{})",
            VibeTranslateCore.MOD_NAME,
            platformName,
            VibeTranslateCore.KernelMetadata().schemaVersion,
        )
    }
}
