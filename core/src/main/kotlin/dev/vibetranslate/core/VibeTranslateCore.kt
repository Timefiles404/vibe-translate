package dev.vibetranslate.core

import kotlinx.serialization.Serializable

/**
 * Pure-Kotlin kernel metadata and protocol constants for Vibe Translate.
 * Zero Minecraft dependencies; compiled to JVM 17 bytecode for 1.20.1..26.3 compatibility.
 */
object VibeTranslateCore {
    const val MOD_ID: String = "vibetranslate"
    const val MOD_NAME: String = "Vibe Translate"
    const val AST_OPEN_DELIMITER: Char = '⟦'
    const val AST_CLOSE_DELIMITER: Char = '⟧'
    const val ESCAPE_PREFIX: Char = '`'

    @Serializable
    data class KernelMetadata(
        val modId: String = MOD_ID,
        val schemaVersion: Int = 1,
        val activeTier: Int = 1,
    )
}
