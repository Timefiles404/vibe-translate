package dev.vibetranslate.common.bridge

import dev.vibetranslate.core.pipeline.ComponentAstProjector
import dev.vibetranslate.core.pipeline.FancyFontNormalizer
import java.util.Optional
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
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

    fun extractFontId(style: Style): String? {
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
    fun sanitizeFontForTranslatedText(style: Style, translatedText: String): Style {
        val fontId = extractFontId(style) ?: return style
        if (fontId == "minecraft:default" || fontId == "minecraft:uniform") return style
        val profile = McResourcePackFontRegistry.getProfile(fontId)
        if (profile.supportsCjk) return style
        if (!needsDefaultFontFallback(translatedText, profile)) return style
        //? if >=1.21.11 {
        return style.withFont(FontDescription.DEFAULT)
        //?} else {
        /*return style.withFont(Style.DEFAULT_FONT)
        *///?}
    }

    private fun needsDefaultFontFallback(
        text: String,
        profile: dev.vibetranslate.core.pipeline.ResourcePackFontAnalyzer.ParsedFontProfile,
    ): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp <= 0x7F || FancyFontNormalizer.isCustomTexturePua(cp)) continue
            if (cp in profile.textBitmapCodePoints || cp in profile.iconCodePoints || cp in profile.spaceAdvances) continue
            return true
        }
        return false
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
                    forEachLegacyStyleSpan(segmentText, effectiveStyle) { spanStyle, cleanText ->
                        appendClassifiedLeaves(cleanText, spanStyle, leaves)
                    }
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
                    forEachLegacyStyleSpan(segmentText, effectiveStyle) { spanStyle, cleanText ->
                        appendClassifiedLeaves(cleanText, spanStyle, leaves)
                    }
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

    /**
     * Expands embedded legacy Minecraft `§` formatting codes (`§0-f`, `§k-o`, `§r`, and Spigot/Bungee
     * `§x§R§R§G§G§B§B` 24-bit hex) inside a plain string into real [Style] spans BEFORE AST projection.
     *
     * This guarantees:
     * 1. Zero `§` codes ever reach any translation provider (eliminating dropped colors & stray `7/f/2/3/4` digits).
     * 2. Exact vanilla `StringDecomposer` semantics (color codes reset bold/italic/underline; `§r` resets style).
     * 3. Zero allocation fast-path when [text] does not contain `'§'`.
     */
    fun forEachLegacyStyleSpan(
        text: String,
        baseStyle: Style,
        consumer: (style: Style, cleanText: String) -> Unit,
    ) {
        if (!text.contains('§')) {
            if (text.isNotEmpty()) consumer(baseStyle, text)
            return
        }

        var currentStyle = baseStyle
        val buf = StringBuilder(text.length)
        var i = 0
        val len = text.length

        while (i < len) {
            val ch = text[i]
            if (ch == '§' && i + 1 < len) {
                val code = text[i + 1]
                // Check Spigot/Bungee hex sequence: §x§R§R§G§G§B§B (14 chars)
                if ((code == 'x' || code == 'X') && i + 13 < len) {
                    val rgb = parseBungeeHexRgb(text, i)
                    if (rgb != null) {
                        if (buf.isNotEmpty()) {
                            consumer(currentStyle, buf.toString())
                            buf.setLength(0)
                        }
                        currentStyle = resetDecorationsKeepingMeta(currentStyle).withColor(TextColor.fromRgb(rgb))
                        i += 14
                        continue
                    }
                }

                val cf = ChatFormatting.getByCode(code)
                if (cf != null) {
                    if (buf.isNotEmpty()) {
                        consumer(currentStyle, buf.toString())
                        buf.setLength(0)
                    }
                    currentStyle = if (cf == ChatFormatting.RESET) {
                        resetDecorationsKeepingMeta(baseStyle).withColor(null as TextColor?)
                    } else {
                        currentStyle.applyLegacyFormat(cf)
                    }
                    i += 2
                    continue
                }
            }
            buf.append(ch)
            i++
        }

        if (buf.isNotEmpty()) {
            consumer(currentStyle, buf.toString())
        }
    }

    private fun resetDecorationsKeepingMeta(style: Style): Style {
        return style
            .withBold(false)
            .withItalic(false)
            .withUnderlined(false)
            .withStrikethrough(false)
            .withObfuscated(false)
    }

    private fun parseBungeeHexRgb(text: String, startIdx: Int): Int? {
        var rgb = 0
        for (digitIdx in 0 until 6) {
            val secPos = startIdx + 2 + digitIdx * 2
            if (text[secPos] != '§') return null
            val hexVal = Character.digit(text[secPos + 1], 16)
            if (hexVal < 0) return null
            rgb = (rgb shl 4) or hexVal
        }
        return rgb
    }

    /**
     * Classifies each styled text segment using the live loaded resource pack's font JSON
     * profile ([McResourcePackFontRegistry]):
     * - Pure icon/pill/space/invisible fonts (e.g. `minecraft:banner/pill`, `minecraft:invisible`,
     *   `minecraft:space`, `minecraft:keybind`, `minecraft:common`) become untouched `ImmutableAtom`s
     *   so icon badges NEVER turn into tofu boxes (`□□□`).
     * - Mixed text + resource-pack icon/space runs inside `minecraft:default` (such as Wynncraft's
     *   `U+2064` `-1px` space override or `\uE010` chat icons) are cleanly split into `ImmutableAtom`
     *   vs translatable `Text` leaves.
     */
    private fun appendClassifiedLeaves(
        segmentText: String,
        effectiveStyle: Style,
        out: MutableList<ComponentAstProjector.AstNode<Style>>,
    ) {
        val fontId = extractFontId(effectiveStyle)
        val profile = McResourcePackFontRegistry.getProfile(fontId)

        if (fontId != null && (FancyFontNormalizer.isSpacingOrOffsetFontId(fontId) || profile.isPureIconOrSpaceFont || profile.isInvisibleFont)) {
            out.add(
                ComponentAstProjector.AstNode(
                    content = ComponentAstProjector.NodeContent.ImmutableAtom(segmentText),
                    style = effectiveStyle,
                ),
            )
            return
        }

        // Fast path: check whether any codepoint in this leaf is a resource-pack icon or space glyph
        var hasProtected = false
        var scanIdx = 0
        while (scanIdx < segmentText.length) {
            val cp = segmentText.codePointAt(scanIdx)
            if (profile.isProtectedCodePoint(cp)) {
                hasProtected = true
                break
            }
            scanIdx += Character.charCount(cp)
        }

        if (!hasProtected) {
            out.add(
                ComponentAstProjector.AstNode(
                    content = ComponentAstProjector.NodeContent.Text(segmentText),
                    style = effectiveStyle,
                ),
            )
            return
        }

        val buf = StringBuilder()
        var currentProtected = profile.isProtectedCodePoint(segmentText.codePointAt(0))
        var i = 0
        while (i < segmentText.length) {
            val cp = segmentText.codePointAt(i)
            val charCount = Character.charCount(cp)
            val isProt = profile.isProtectedCodePoint(cp)
            if (isProt != currentProtected && buf.isNotEmpty()) {
                val piece = buf.toString()
                out.add(
                    ComponentAstProjector.AstNode(
                        content = if (currentProtected) {
                            ComponentAstProjector.NodeContent.ImmutableAtom(piece)
                        } else {
                            ComponentAstProjector.NodeContent.Text(piece)
                        },
                        style = effectiveStyle,
                    ),
                )
                buf.setLength(0)
                currentProtected = isProt
            }
            buf.appendCodePoint(cp)
            i += charCount
        }
        if (buf.isNotEmpty()) {
            val piece = buf.toString()
            out.add(
                ComponentAstProjector.AstNode(
                    content = if (currentProtected) {
                        ComponentAstProjector.NodeContent.ImmutableAtom(piece)
                    } else {
                        ComponentAstProjector.NodeContent.Text(piece)
                    },
                    style = effectiveStyle,
                ),
            )
        }
    }

    fun fromAstNode(root: ComponentAstProjector.AstNode<Style>): MutableComponent {
        val out = Component.empty().withStyle(root.style)
        val font = Minecraft.getInstance()?.font

        fun appendSingleNode(node: ComponentAstProjector.AstNode<Style>) {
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
        }

        fun appendNodeList(nodes: List<ComponentAstProjector.AstNode<Style>>) {
            var idx = 0
            while (idx < nodes.size) {
                val node = nodes[idx]
                if (font != null && node.children.isEmpty() && !isPureSpaceAtomNode(node)) {
                    // Group a maximal contiguous column span (`colStart..colEnd`) between pure-space atoms
                    // so multi-styled columns (e.g. `[Text("0"), Text(" Points")]`) center cleanly as one unit!
                    val colStart = idx
                    var colEnd = idx
                    while (colEnd + 1 < nodes.size &&
                        nodes[colEnd + 1].children.isEmpty() &&
                        !isPureSpaceAtomNode(nodes[colEnd + 1])
                    ) {
                        colEnd++
                    }
                    val compPlan = computeColumnSpanCompensation(font, nodes, colStart, colEnd)
                    if (compPlan != null && compPlan.leftShift != null) {
                        out.append(Component.literal(compPlan.leftShift).withStyle(compPlan.spaceStyle))
                    }
                    for (k in colStart..colEnd) {
                        appendSingleNode(nodes[k])
                    }
                    if (compPlan != null && compPlan.rightShift != null) {
                        out.append(Component.literal(compPlan.rightShift).withStyle(compPlan.spaceStyle))
                    }
                    idx = colEnd + 1
                    continue
                }

                appendSingleNode(node)
                if (node.children.isNotEmpty()) {
                    appendNodeList(node.children)
                }
                idx++
            }
        }

        val rootContent = root.content
        if (rootContent !is ComponentAstProjector.NodeContent.Text || rootContent.value.isNotEmpty()) {
            appendNodeList(listOf(root))
        } else {
            appendNodeList(root.children)
        }
        return out
    }

    private data class ColumnCompPlan(
        val spaceStyle: Style,
        val leftShift: String?,
        val rightShift: String?,
    )

    private data class SpacerRunInfo(
        val totalWidthPx: Int,
        val spaceStyle: Style?,
        val spaceFontId: String?,
    )

    private fun isPureSpaceAtomNode(node: ComponentAstProjector.AstNode<Style>): Boolean {
        val atom = node.content as? ComponentAstProjector.NodeContent.ImmutableAtom ?: return false
        if (atom.label.isEmpty()) return false
        val spFontId = extractFontId(node.style)
        val spProfile = McResourcePackFontRegistry.getProfile(spFontId)
        return FancyFontNormalizer.isSpacingOrOffsetFontId(spFontId) || allCodePointsAreSpaces(atom.label, spProfile)
    }

    private fun scanSpacerRun(
        font: net.minecraft.client.gui.Font,
        nodes: List<ComponentAstProjector.AstNode<Style>>,
        startIdx: Int,
        step: Int,
    ): Pair<SpacerRunInfo, Int> {
        var j = startIdx
        var totalW = 0
        var primaryStyle: Style? = null
        var primaryFontId: String? = null
        while (j in nodes.indices && isPureSpaceAtomNode(nodes[j])) {
            val atom = nodes[j].content as ComponentAstProjector.NodeContent.ImmutableAtom
            val spFontId = extractFontId(nodes[j].style)
            val spProfile = McResourcePackFontRegistry.getProfile(spFontId)
            val w = runCatching { font.width(Component.literal(atom.label).withStyle(nodes[j].style)) }.getOrDefault(0)
            if (w <= 0) break
            totalW += w
            if (primaryStyle == null && spProfile.advanceToSpaceCodePoint.isNotEmpty()) {
                primaryStyle = nodes[j].style
                primaryFontId = spFontId
            }
            j += step
        }
        return SpacerRunInfo(totalW, primaryStyle, primaryFontId) to j
    }

    /**
     * Computes centered equal-split pixel compensation for multi-column & centered space-delimited rows
     * (e.g. `[18px] Now [89px] Next`, `[12px] [0][ Points] [56px] [1][ Point]`, `[92px] Play with your friends!`):
     * - Groups contiguous non-spacer leaves (`colStart..colEnd`) so multi-styled columns stay glued together.
     * - Middle column with leading & trailing `>= 12px` spacer: splits shrinkage `deltaPx` symmetrically
     *   (`left = deltaPx / 2`, `right = deltaPx - left`) so both columns keep their exact center axis!
     * - Final/centered column (`colEnd == lastIndex`) with leading `>= 12px` spacer: shifts left by `deltaPx / 2`
     *   so the final column or centered banner also stays centered under its header!
     */
    private fun computeColumnSpanCompensation(
        font: net.minecraft.client.gui.Font,
        nodes: List<ComponentAstProjector.AstNode<Style>>,
        colStart: Int,
        colEnd: Int,
    ): ColumnCompPlan? {
        var anyTranslated = false
        var origColPx = 0
        var transColPx = 0
        for (k in colStart..colEnd) {
            val node = nodes[k]
            when (val c = node.content) {
                is ComponentAstProjector.NodeContent.Text -> {
                    if (c.value.isEmpty()) continue
                    val safeStyle = sanitizeFontForTranslatedText(node.style, c.value)
                    val transW = runCatching { font.width(Component.literal(c.value).withStyle(safeStyle)) }.getOrDefault(0)
                    val orig = c.originalText
                    val origW = if (orig != null && orig != c.value) {
                        anyTranslated = true
                        runCatching { font.width(Component.literal(orig).withStyle(node.style)) }.getOrDefault(transW)
                    } else {
                        transW
                    }
                    origColPx += origW
                    transColPx += transW
                }
                is ComponentAstProjector.NodeContent.ImmutableAtom -> {
                    val w = if (c.label.isNotEmpty()) {
                        runCatching { font.width(Component.literal(c.label).withStyle(node.style)) }.getOrDefault(0)
                    } else {
                        0
                    }
                    origColPx += w
                    transColPx += w
                }
            }
        }
        if (!anyTranslated) return null

        val rawDeltaPx = origColPx - transColPx
        if (rawDeltaPx == 0) return null

        val (leadInfo, _) = scanSpacerRun(font, nodes, colStart - 1, step = -1)
        val (trailInfo, afterTrailIdx) = scanSpacerRun(font, nodes, colEnd + 1, step = +1)
        val hasFollowingColumn = afterTrailIdx in nodes.indices

        // Case 1: Middle column followed by a true multi-column spacer (>= 12px) and another column
        if (trailInfo.totalWidthPx >= 12 && hasFollowingColumn && trailInfo.spaceStyle != null) {
            var deltaPx = rawDeltaPx
            if (deltaPx < 0) {
                val minAllowed = -(trailInfo.totalWidthPx - 6).coerceAtLeast(0)
                if (deltaPx < minAllowed) deltaPx = minAllowed
                if (deltaPx == 0) return null
            }
            val spProfile = McResourcePackFontRegistry.getProfile(trailInfo.spaceFontId)
            return if (leadInfo.totalWidthPx > 0 && deltaPx >= 2) {
                val leftPx = deltaPx / 2
                val rightPx = deltaPx - leftPx
                val leftStr = spProfile.encodePixelShift(leftPx)
                val rightStr = spProfile.encodePixelShift(rightPx)
                if (leftStr != null && rightStr != null) {
                    ColumnCompPlan(trailInfo.spaceStyle, leftStr, rightStr)
                } else {
                    spProfile.encodePixelShift(deltaPx)?.let { ColumnCompPlan(trailInfo.spaceStyle, null, it) }
                }
            } else {
                spProfile.encodePixelShift(deltaPx)?.let { ColumnCompPlan(trailInfo.spaceStyle, null, it) }
            }
        }

        // Case 2: Final or centered column with a leading layout spacer (>= 12px)
        if (!hasFollowingColumn && leadInfo.totalWidthPx >= 12 && leadInfo.spaceStyle != null) {
            val spProfile = McResourcePackFontRegistry.getProfile(leadInfo.spaceFontId)
            val halfDelta = rawDeltaPx / 2
            val clampedLeft = if (halfDelta < 0) {
                halfDelta.coerceAtLeast(-(leadInfo.totalWidthPx - 6).coerceAtLeast(0))
            } else {
                halfDelta
            }
            if (kotlin.math.abs(clampedLeft) >= 1) {
                val leftStr = spProfile.encodePixelShift(clampedLeft)
                if (leftStr != null) {
                    return ColumnCompPlan(leadInfo.spaceStyle, leftStr, null)
                }
            }
        }

        return null
    }

    private fun allCodePointsAreSpaces(text: String, profile: dev.vibetranslate.core.pipeline.ResourcePackFontAnalyzer.ParsedFontProfile): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (!profile.isSpaceCodePoint(cp)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    fun mergeStyles(parent: Style, child: Style): Style {
        if (parent === Style.EMPTY) return child
        if (child === Style.EMPTY) return parent
        return child.applyTo(parent)
    }
}
