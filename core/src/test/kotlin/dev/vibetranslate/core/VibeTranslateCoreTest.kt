package dev.vibetranslate.core

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VibeTranslateCoreTest {
    private val json = Json { encodeDefaults = true }

    @Test
    fun `kernel metadata round-trips through kotlinx serialization`() = runTest {
        val original = VibeTranslateCore.KernelMetadata(activeTier = 2)
        val encoded = json.encodeToString(original)
        assertTrue(encoded.contains("\"modId\":\"vibetranslate\""))

        val decoded = json.decodeFromString<VibeTranslateCore.KernelMetadata>(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun `mod id satisfies neoforge 26 strict lowercase identifier rule`() {
        assertTrue(VibeTranslateCore.MOD_ID.matches(Regex("^[a-z][a-z0-9_]{1,63}$")))
    }
}
