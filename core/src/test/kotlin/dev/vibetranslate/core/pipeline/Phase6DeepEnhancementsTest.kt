package dev.vibetranslate.core.pipeline

import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.net.HttpRequestSpec
import dev.vibetranslate.core.net.HttpResponseData
import dev.vibetranslate.core.net.HttpTransport
import dev.vibetranslate.core.provider.BilibiliOutputSanitizer
import dev.vibetranslate.core.provider.MyMemoryTranslateProvider
import dev.vibetranslate.core.provider.ProviderBatchRequest
import dev.vibetranslate.core.provider.ProviderException
import dev.vibetranslate.core.vibe.FastLanguageDetector
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Phase6DeepEnhancementsTest {

    private data class RgbMockStyle(
        val rgb: Int? = null,
        val bold: Boolean = false,
        val hoverId: String? = null,
    )

    private val rgbAdapter = object : ComponentAstProjector.GradientAdapter<RgbMockStyle> {
        override fun extractRgb(style: RgbMockStyle): Int? = style.rgb
        override fun nonColorIdentity(style: RgbMockStyle): Any = style.copy(rgb = null)
        override fun withRgb(baseStyle: RgbMockStyle, rgb24: Int): RgbMockStyle = baseStyle.copy(rgb = rgb24)
    }

    @Test
    fun `gradient span coalescer merges per-character rainbow word into single slot and interpolates RGB on translation`() {
        val letters = listOf(
            "S" to 0xFF0000,
            "l" to 0xFF3300,
            "a" to 0xFF6600,
            "y" to 0xFF9900,
            "e" to 0xFFCC00,
            "r" to 0xFFFF00,
        )
        val root = ComponentAstProjector.AstNode(
            content = ComponentAstProjector.NodeContent.Text(""),
            style = RgbMockStyle(),
            children = letters.map { (ch, hex) ->
                ComponentAstProjector.AstNode(
                    content = ComponentAstProjector.NodeContent.Text(ch),
                    style = RgbMockStyle(rgb = hex, bold = true, hoverId = "epic_weapon"),
                )
            } + ComponentAstProjector.AstNode(
                content = ComponentAstProjector.NodeContent.Text(" +20 DMG"),
                style = RgbMockStyle(rgb = 0x55FF55, bold = false),
            ),
        )

        val projected = ComponentAstProjector.project(
            root = root,
            emptyStyle = RgbMockStyle(),
            mergeStyle = { parent, child ->
                RgbMockStyle(
                    rgb = child.rgb ?: parent.rgb,
                    bold = child.bold || parent.bold,
                    hoverId = child.hoverId ?: parent.hoverId,
                )
            },
            gradientAdapter = rgbAdapter,
        )

        // All 6 rainbow letters of "Slayer" must coalesce into ONE single slot ⟦0⟧Slayer!
        assertEquals("⟦0⟧Slayer⟦1⟧ +20 DMG", projected.encodedText)
        assertEquals(2, projected.styleTable.size)

        val rebuilt = ComponentAstProjector.reassemble(projected, "⟦0⟧屠龙宝刀⟦1⟧ +20 伤害", rgbAdapter)
        // 4 characters for "屠龙宝刀" + 1 node for " +20 伤害" = 5 children
        assertEquals(5, rebuilt.children.size)

        val firstChar = rebuilt.children[0]
        val lastRainbowChar = rebuilt.children[3]
        assertEquals("屠", (firstChar.content as ComponentAstProjector.NodeContent.Text).value)
        assertEquals(0xFF0000, firstChar.style.rgb)
        assertTrue(firstChar.style.bold)
        assertEquals("epic_weapon", firstChar.style.hoverId)

        assertEquals("刀", (lastRainbowChar.content as ComponentAstProjector.NodeContent.Text).value)
        assertEquals(0xFFFF00, lastRainbowChar.style.rgb)
        assertEquals("epic_weapon", lastRainbowChar.style.hoverId)
    }

    @Test
    fun `upgraded language detector handles pinyin slang, kaomoji, and romance or germanic trigrams`() {
        assertEquals(Languages.ZH_CN, FastLanguageDetector.detect("yyds").language)
        assertEquals(Languages.UNKNOWN, FastLanguageDetector.detect("QAQ").language)
        assertEquals(Languages.DE, FastLanguageDetector.detect("Schwert der Dunkelheit").language)
        assertEquals(Languages.ES, FastLanguageDetector.detect("Espada de protección").language)
        assertEquals(Languages.PT, FastLanguageDetector.detect("Poção de proteção").language)
    }

    @Test
    fun `mymemory provider rejects HTTP 200 quota exhaustion warning payloads`() = runTest {
        val warningTransport = object : HttpTransport {
            override suspend fun execute(request: HttpRequestSpec): HttpResponseData {
                return HttpResponseData(
                    statusCode = 200,
                    body = """{"responseData":{"translatedText":"MYMEMORY WARNING: YOU USED ALL AVAILABLE FREE TRANSLATIONS FOR TODAY."},"responseStatus":429}""",
                )
            }
        }
        val provider = MyMemoryTranslateProvider(warningTransport)
        assertThrows(ProviderException::class.java) {
            kotlinx.coroutines.runBlocking {
                provider.translateBatch(ProviderBatchRequest(listOf("Diamond Sword"), "en", "zh-CN"))
            }
        }
    }

    @Test
    fun `modpack markup shield preserves Patchouli hyperlinks and FTB embeds across normalization and sanitizer`() {
        val rawPatchouli = "Craft $(l:basics/altar)Runic Altar$(/l) using $(item)Livingrock$()$(br2)Needs 500 Mana."
        val shielded = ModpackMarkupShield.shield(rawPatchouli)
        assertEquals("Craft §M0§Runic Altar§M1§ using §M2§Livingrock§M3§§M4§Needs 500 Mana.", shielded.maskedText)

        val norm = TemplateNormalizer.normalize(shielded.maskedText)
        assertEquals("Craft §M0§Runic Altar§M1§ using §M2§Livingrock§M3§§M4§Needs {0} Mana.", norm.template)
        assertEquals(listOf("500"), norm.arguments)

        val cleanCheck = BilibiliOutputSanitizer.sanitize(
            norm.template,
            "使用 §M2§活石§M3§ 制作 §M0§符文祭坛§M1§§M4§需要 {0} 法力值。",
        )
        assertTrue(cleanCheck is BilibiliOutputSanitizer.SanitizeResult.Clean)

        val restoredArgs = TemplateNormalizer.restore(
            (cleanCheck as BilibiliOutputSanitizer.SanitizeResult.Clean).text,
            norm.arguments,
        )
        val restoredMarkup = ModpackMarkupShield.restore(restoredArgs, shielded.macros)
        assertEquals(
            "使用 $(item)活石$() 制作 $(l:basics/altar)符文祭坛$(/l)$(br2)需要 500 法力值。",
            restoredMarkup,
        )
    }
}
