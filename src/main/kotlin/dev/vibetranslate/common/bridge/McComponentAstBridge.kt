package dev.vibetranslate.common.bridge

import dev.vibetranslate.core.pipeline.ComponentAstProjector
import dev.vibetranslate.core.pipeline.FancyFontNormalizer
import java.util.Optional
import net.minecraft.network.chat.Component
//? if >=1.21.11 {
import net.minecraft.network.chat.FontDescription
//?}
import net.minecraft.network.chat.FormattedText
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style
import net.minecraft.network.chat.TextColor
import net.minecraft.network.chat.contents.TranslatableContents
//? if >=1.21.1 {
import net.minecraft.network.chat.contents.PlainTextContents
//?}
//? if <=1.20.1 {
/*import net.minecraft.network.chat.contents.LiteralContents
*///?}

/**
 * Lossless semantic bridge between Minecraft [Component] trees and `:core` [ComponentAstProjector],
 * including [McStyleGradientAdapter] for per-character RGB rainbow/gradient coalescing & interpolation,
 * and [containsServerAuthoredText] to prevent client-localized vanilla UI strings from polluting
 * server `PROBING` language sampling.
 */
object McComponentAstBridge {

    private val vanillaClientKeyPrefixes = listOf(
        "item.minecraft.",
        "block.minecraft.",
        "entity.minecraft.",
        "enchantment.",
        "effect.minecraft.",
        "potion.",
        "tipped_arrow.",
        "attribute.",
        "item.modifiers.",
        "item.durability",
        "item.nbt_tags",
        "item.components",
        "item.color",
        "item.unbreakable",
        "item.dyed",
        "item.canBreak",
        "item.canPlace",
        "container.",
        "inventory.",
        "menu.",
        "gui.",
        "options.",
        "key.",
        "multiplayer.",
        "death.",
        "commands.",
        "advancements.",
        "stat.",
        "subtitles.",
        "soundCategory.",
        "narrator.",
        "debug.",
        "chat.coordinates",
        "chat.type.",
        "disconnect.",
        "connect.",
        "selectWorld.",
        "createWorld.",
        "mco.",
        "book.",
        "sign.",
        "merchant.",
        "spectatorMenu.",
        "mount.",
        "sleep.",
        "gamerule.",
        "difficulty.",
    )

    /**
     * Returns `true` when [component] contains actual server/player/plugin-authored text
     * (such as `PlainTextContents` / `LiteralContents` with real letters, custom non-vanilla translation keys,
     * or server-authored arguments inside a vanilla template like `chat.type.text`).
     *
     * Returns `false` for pure client-localized vanilla Minecraft UI/item strings (e.g. `item.minecraft.diamond_sword`,
     * `item.modifiers.mainhand`, `container.chest`), preventing them from misclassifying foreign servers as `DORMANT`.
     */
    fun containsServerAuthoredText(component: Component?, depth: Int = 0): Boolean {
        if (component == null || depth > 8) return false

        when (val contents = component.contents) {
            //? if >=1.21.1 {
            is PlainTextContents -> {
                if (hasMeaningfulLetters(contents.text())) return true
            }
            //?}
            //? if <=1.20.1 {
            /*is LiteralContents -> {
                if (hasMeaningfulLetters(contents.text())) return true
            }
            *///?}
            is TranslatableContents -> {
                val key = contents.key
                val isVanilla = vanillaClientKeyPrefixes.any { key.startsWith(it) }
                if (!isVanilla) {
                    if (hasMeaningfulLetters(contents.fallback ?: component.string)) return true
                }
                for (arg in contents.args) {
                    when (arg) {
                        is Component -> if (containsServerAuthoredText(arg, depth + 1)) return true
                        is String -> if (hasMeaningfulLetters(arg)) return true
                    }
                }
            }
        }

        for (sibling in component.siblings) {
            if (containsServerAuthoredText(sibling, depth + 1)) return true
        }
        return false
    }

    fun containsServerAuthoredTextFromFormatted(formattedText: FormattedText?): Boolean {
        if (formattedText == null) return false
        if (formattedText is Component) return containsServerAuthoredText(formattedText)
        return hasMeaningfulLetters(formattedText.string)
    }

    private fun hasMeaningfulLetters(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return FancyFontNormalizer.countTranslatableLetters(text, stopAt = 2) >= 2
    }

    private fun extractFontId(style: Style): String? {
        //? if >=1.21.11 {
        val font = style.font
        if (font == FontDescription.DEFAULT) return null
        return (font as? FontDescription.Resource)?.id()?.toString() ?: font.toString()
        //?} else {
        /*val font = style.font
        if (font == Style.DEFAULT_FONT) return null
        return font.toString()
        *///?}
    }

    /**
     * When a server uses a custom resource-pack bitmap font (e.g. Wynncraft tooltip/banner/pill,
     * Cake Tower, Origin Realms, ItemsAdder/Oraxen) that only draws ASCII glyphs, keeping that
     * custom font on translated CJK/non-Latin text causes missing-glyph tofu boxes (`□□□`).
     * This resets ONLY the font property back to default while preserving 100% of colors,
     * decorations, shadows, HoverEvent, ClickEvent, and Insertion.
     */
    private fun sanitizeFontForTranslatedText(style: Style, translatedText: String): Style {
        if (!FancyFontNormalizer.containsNonAsciiLetters(translatedText)) return style
        val fontId = extractFontId(style) ?: return style
        if (fontId == "minecraft:default" || fontId == "minecraft:uniform") return style
        //? if >=1.21.11 {
        return style.withFont(FontDescription.DEFAULT)
        //?} else {
        /*return style.withFont(Style.DEFAULT_FONT)
        *///?}
    }

    object McStyleGradientAdapter : ComponentAstProjector.GradientAdapter<Style> {
        override fun extractRgb(style: Style): Int? = style.color?.value

        override fun nonColorIdentity(style: Style): Any = style.withColor(null as TextColor?)

        override fun withRgb(baseStyle: Style, rgb24: Int): Style =
            baseStyle.withColor(TextColor.fromRgb(rgb24 and 0xFFFFFF))
    }

    fun toAstNode(component: Component): ComponentAstProjector.AstNode<Style> {
        val leaves = ArrayList<ComponentAstProjector.AstNode<Style>>()
        component.visit(
            FormattedText.StyledContentConsumer<Unit> { effectiveStyle, segmentText ->
                if (segmentText.isNotEmpty()) {
                    val decoded = FancyFontNormalizer.decodeFontSpecificPua(segmentText, extractFontId(effectiveStyle))
                    leaves.add(
                        ComponentAstProjector.AstNode(
                            content = ComponentAstProjector.NodeContent.Text(decoded),
                            style = effectiveStyle,
                        ),
                    )
                }
                Optional.empty()
            },
            Style.EMPTY,
        )

        return ComponentAstProjector.AstNode(
            content = ComponentAstProjector.NodeContent.Text(""),
            style = Style.EMPTY,
            children = leaves,
        )
    }

    fun toAstNodeFromFormattedText(formattedText: FormattedText): ComponentAstProjector.AstNode<Style> {
        if (formattedText is Component) return toAstNode(formattedText)
        val leaves = ArrayList<ComponentAstProjector.AstNode<Style>>()
        formattedText.visit(
            FormattedText.StyledContentConsumer<Unit> { effectiveStyle, segmentText ->
                if (segmentText.isNotEmpty()) {
                    val decoded = FancyFontNormalizer.decodeFontSpecificPua(segmentText, extractFontId(effectiveStyle))
                    leaves.add(
                        ComponentAstProjector.AstNode(
                            content = ComponentAstProjector.NodeContent.Text(decoded),
                            style = effectiveStyle,
                        ),
                    )
                }
                Optional.empty()
            },
            Style.EMPTY,
        )
        return ComponentAstProjector.AstNode(
            content = ComponentAstProjector.NodeContent.Text(""),
            style = Style.EMPTY,
            children = leaves,
        )
    }

    fun fromAstNode(root: ComponentAstProjector.AstNode<Style>): MutableComponent {
        val out = Component.empty().withStyle(root.style)

        fun appendNode(node: ComponentAstProjector.AstNode<Style>) {
            when (val c = node.content) {
                is ComponentAstProjector.NodeContent.Text -> {
                    if (c.value.isNotEmpty()) {
                        val safeStyle = sanitizeFontForTranslatedText(node.style, c.value)
                        out.append(Component.literal(c.value).withStyle(safeStyle))
                    }
                }
                is ComponentAstProjector.NodeContent.ImmutableAtom -> {
                    val payloadComponent = c.payload as? Component
                    if (payloadComponent != null) {
                        out.append(payloadComponent.copy().withStyle(node.style))
                    } else if (c.label.isNotEmpty()) {
                        out.append(Component.literal(c.label).withStyle(node.style))
                    }
                }
            }
            for (child in node.children) {
                appendNode(child)
            }
        }

        appendNode(root)
        return out
    }

    fun mergeStyles(parent: Style, child: Style): Style {
        if (parent === Style.EMPTY) return child
        if (child === Style.EMPTY) return parent
        return child.applyTo(parent)
    }
}
