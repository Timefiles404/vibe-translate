package dev.vibetranslate.core.pipeline

import kotlin.math.roundToInt

/**
 * System 0 Lossless Component AST Projection Protocol (generic over platform Style type S),
 * upgraded with **GradientSpanCoalescer** for per-character RGB rainbow/gradient text!
 *
 * When a server or modpack splits a word like "Slayer" into 6 per-letter RGB nodes sharing
 * identical non-color style attributes (font, bold, HoverEvent, ClickEvent), [GradientAdapter]
 * merges them into a single semantic slot (`⟦0⟧Slayer`) for accurate translation, and smoothly
 * interpolates the original RGB color stops across the translated characters (`屠戮之剑`).
 */
object ComponentAstProjector {

    interface GradientAdapter<S> {
        fun extractRgb(style: S): Int?
        fun nonColorIdentity(style: S): Any
        fun withRgb(baseStyle: S, rgb24: Int): S
    }

    sealed interface NodeContent {
        data class Text(val value: String, val originalText: String? = null) : NodeContent
        data class ImmutableAtom(val label: String, val payload: Any? = null) : NodeContent
    }

    data class AstNode<S>(
        val content: NodeContent,
        val style: S,
        val children: List<AstNode<S>> = emptyList(),
    )

    sealed interface FlatPiece<S> {
        data class TranslatableSlot<S>(
            val slotIndex: Int,
            val originalText: String,
            val effectiveStyle: S,
            val gradientRgbStops: List<Int>? = null,
        ) : FlatPiece<S>

        data class FixedPiece<S>(
            val content: NodeContent,
            val effectiveStyle: S,
        ) : FlatPiece<S>
    }

    data class ProjectedAst<S>(
        val originalRoot: AstNode<S>,
        val encodedText: String,
        val pieces: List<FlatPiece<S>>,
        val styleTable: List<S>,
        val gradientTable: Map<Int, List<Int>>,
        val rootStyle: S,
    ) {
        val hasTranslatableSlots: Boolean get() = styleTable.isNotEmpty()
    }

    private data class RawLeaf<S>(
        val content: NodeContent,
        val effectiveStyle: S,
    )

    private val MARKER_REGEX = Regex("""⟦(\d+)⟧""")
    private val CJK_BETWEEN_SPACES_REGEX = Regex("""([\u3000-\u303F\u3040-\u30FF\u3400-\u4DBF\u4E00-\u9FFF\uFF01-\uFF0F\uFF1A-\uFF20])[ \t]+([\u3000-\u303F\u3040-\u30FF\u3400-\u4DBF\u4E00-\u9FFF\uFF01-\uFF0F\uFF1A-\uFF20])""")

    fun <S> project(
        root: AstNode<S>,
        emptyStyle: S,
        mergeStyle: (parent: S, child: S) -> S,
    ): ProjectedAst<S> = project(root, emptyStyle, mergeStyle, null)

    fun <S> project(
        root: AstNode<S>,
        emptyStyle: S,
        mergeStyle: (parent: S, child: S) -> S,
        gradientAdapter: GradientAdapter<S>?,
    ): ProjectedAst<S> {
        val rawLeaves = ArrayList<RawLeaf<S>>()

        fun traverse(node: AstNode<S>, inheritedStyle: S) {
            val effective = mergeStyle(inheritedStyle, node.style)
            when (val c = node.content) {
                is NodeContent.ImmutableAtom -> rawLeaves.add(RawLeaf(c, effective))
                is NodeContent.Text -> {
                    if (c.value.isNotEmpty()) {
                        appendTextSplittingPuaRuns(c.value, effective, rawLeaves)
                    }
                }
            }
            for (child in node.children) {
                traverse(child, effective)
            }
        }

        traverse(root, emptyStyle)

        val pieces = ArrayList<FlatPiece<S>>()
        val styleTable = ArrayList<S>()
        val gradientTable = HashMap<Int, List<Int>>()

        var i = 0
        while (i < rawLeaves.size) {
            val current = rawLeaves[i]
            val currentText = (current.content as? NodeContent.Text)?.value

            // Attempt per-character / short-fragment RGB gradient coalescing if adapter is provided
            if (gradientAdapter != null && currentText != null && currentText.length <= 3) {
                val firstRgb = gradientAdapter.extractRgb(current.effectiveStyle)
                if (firstRgb != null) {
                    val baseId = gradientAdapter.nonColorIdentity(current.effectiveStyle)
                    var j = i + 1
                    val mergedBuilder = StringBuilder(currentText)
                    val rgbStops = ArrayList<Int>()
                    repeat(currentText.length.coerceAtLeast(1)) { rgbStops.add(firstRgb) }

                    while (j < rawLeaves.size) {
                        val nextLeaf = rawLeaves[j]
                        val nextText = (nextLeaf.content as? NodeContent.Text)?.value ?: break
                        if (nextText.length > 3) break
                        val nextRgb = gradientAdapter.extractRgb(nextLeaf.effectiveStyle) ?: break
                        if (gradientAdapter.nonColorIdentity(nextLeaf.effectiveStyle) != baseId) break

                        mergedBuilder.append(nextText)
                        repeat(nextText.length.coerceAtLeast(1)) { rgbStops.add(nextRgb) }
                        j++
                    }

                    val mergedString = mergedBuilder.toString()
                    val distinctColors = rgbStops.distinct().size
                    if (j - i >= 3 && distinctColors >= 2 && isTranslatableChunk(mergedString)) {
                        val slotIdx = styleTable.size
                        styleTable.add(current.effectiveStyle)
                        gradientTable[slotIdx] = rgbStops
                        pieces.add(FlatPiece.TranslatableSlot(slotIdx, mergedString, current.effectiveStyle, rgbStops))
                        i = j
                        continue
                    }
                }
            }

            // Standard leaf classification
            if (currentText != null && isTranslatableChunk(currentText)) {
                val slotIdx = styleTable.size
                styleTable.add(current.effectiveStyle)
                pieces.add(FlatPiece.TranslatableSlot(slotIdx, currentText, current.effectiveStyle))
            } else {
                pieces.add(FlatPiece.FixedPiece(current.content, current.effectiveStyle))
            }
            i++
        }

        val encoded = buildString {
            for (piece in pieces) {
                if (piece is FlatPiece.TranslatableSlot) {
                    append('⟦').append(piece.slotIndex).append('⟧').append(piece.originalText)
                }
            }
        }

        return ProjectedAst(
            originalRoot = root,
            encodedText = encoded,
            pieces = pieces,
            styleTable = styleTable,
            gradientTable = gradientTable,
            rootStyle = emptyStyle,
        )
    }

    fun <S> reassemble(
        projected: ProjectedAst<S>,
        translatedEncoded: String,
        gradientAdapter: GradientAdapter<S>? = null,
    ): AstNode<S> {
        if (!projected.hasTranslatableSlots) return projected.originalRoot
        if (translatedEncoded.isBlank()) return projected.originalRoot

        val matches = MARKER_REGEX.findAll(translatedEncoded).toList()

        if (matches.isEmpty()) {
            if (projected.styleTable.size == 1) {
                return buildFromSlotTexts(
                    projected = projected,
                    orderedTranslatedSlots = listOf(0 to translatedEncoded),
                    gradientAdapter = gradientAdapter,
                )
            }
            return projected.originalRoot
        }

        val parsedSlots = mutableListOf<Pair<Int, String>>()
        val leadingPrefix = translatedEncoded.substring(0, matches.first().range.first)

        for (idx in matches.indices) {
            val current = matches[idx]
            val slotIndex = current.groupValues[1].toIntOrNull() ?: return projected.originalRoot
            if (slotIndex !in projected.styleTable.indices) {
                return projected.originalRoot
            }
            val chunkStart = current.range.last + 1
            val chunkEnd = if (idx + 1 < matches.size) matches[idx + 1].range.first else translatedEncoded.length
            val rawChunk = translatedEncoded.substring(chunkStart, chunkEnd)
            val finalChunk = if (idx == 0 && leadingPrefix.isNotEmpty()) leadingPrefix + rawChunk else rawChunk
            parsedSlots.add(slotIndex to finalChunk)
        }

        return buildFromSlotTexts(projected, parsedSlots, gradientAdapter)
    }

    private fun <S> buildFromSlotTexts(
        projected: ProjectedAst<S>,
        orderedTranslatedSlots: List<Pair<Int, String>>,
        gradientAdapter: GradientAdapter<S>?,
    ): AstNode<S> {
        val isNaturalOrder = orderedTranslatedSlots.map { it.first } == projected.styleTable.indices.toList()
        val slotMap = orderedTranslatedSlots.toMap()
        val hasStructuralFixedBetweenSlots = hasStructuralFixedPieceBetweenSlots(projected.pieces)
        if (hasStructuralFixedBetweenSlots && slotMap.size != projected.styleTable.size) {
            return projected.originalRoot
        }
        val assembledChildren = mutableListOf<AstNode<S>>()

        fun emitSlotNodes(slotIdx: Int, text: String, baseStyle: S, originalSlotText: String? = null) {
            val stops = projected.gradientTable[slotIdx]
            if (gradientAdapter != null && stops != null && stops.size >= 2 && text.isNotEmpty()) {
                appendInterpolatedGradientNodes(assembledChildren, text, baseStyle, stops, gradientAdapter)
            } else {
                assembledChildren.add(AstNode(NodeContent.Text(text, originalText = originalSlotText), baseStyle))
            }
        }

        if (isNaturalOrder || hasStructuralFixedBetweenSlots) {
            for (piece in projected.pieces) {
                when (piece) {
                    is FlatPiece.FixedPiece -> {
                        assembledChildren.add(AstNode(piece.content, piece.effectiveStyle))
                    }
                    is FlatPiece.TranslatableSlot -> {
                        val text = slotMap[piece.slotIndex] ?: piece.originalText
                        val adjustedText = preserveBoundarySpacing(piece.originalText, text)
                        emitSlotNodes(piece.slotIndex, adjustedText, piece.effectiveStyle, piece.originalText)
                    }
                }
            }
        } else {
            val emittedSlots = mutableSetOf<Int>()
            for (piece in projected.pieces) {
                if (piece is FlatPiece.FixedPiece) {
                    assembledChildren.add(AstNode(piece.content, piece.effectiveStyle))
                } else if (piece is FlatPiece.TranslatableSlot && !emittedSlots.contains(piece.slotIndex)) {
                    if (emittedSlots.isEmpty()) {
                        for ((slotIdx, text) in orderedTranslatedSlots) {
                            emittedSlots.add(slotIdx)
                            emitSlotNodes(slotIdx, text, projected.styleTable[slotIdx])
                        }
                    }
                }
            }
            for (piece in projected.pieces) {
                if (piece is FlatPiece.TranslatableSlot && piece.slotIndex !in emittedSlots) {
                    emitSlotNodes(piece.slotIndex, piece.originalText, piece.effectiveStyle)
                }
            }
        }

        return AstNode(
            content = NodeContent.Text(""),
            style = projected.rootStyle,
            children = assembledChildren,
        )
    }

    private fun <S> appendInterpolatedGradientNodes(
        out: MutableList<AstNode<S>>,
        text: String,
        baseStyle: S,
        stops: List<Int>,
        adapter: GradientAdapter<S>,
    ) {
        val codePoints = text.codePoints().toArray()
        if (codePoints.isEmpty()) return
        val total = codePoints.size
        for (idx in codePoints.indices) {
            val chStr = String(Character.toChars(codePoints[idx]))
            val t = if (total <= 1) 0.0 else idx.toDouble() / (total - 1).toDouble()
            val rgb = interpolateStops(stops, t)
            out.add(AstNode(NodeContent.Text(chStr), adapter.withRgb(baseStyle, rgb)))
        }
    }

    internal fun interpolateStops(stops: List<Int>, t: Double): Int {
        val clamped = t.coerceIn(0.0, 1.0)
        val scaled = clamped * (stops.size - 1)
        val lo = scaled.toInt().coerceIn(0, stops.lastIndex)
        val hi = (lo + 1).coerceAtMost(stops.lastIndex)
        val frac = scaled - lo
        if (lo == hi || frac <= 1e-6) return stops[lo]

        val c1 = stops[lo]
        val c2 = stops[hi]
        val r = (((c1 shr 16) and 0xFF) * (1.0 - frac) + ((c2 shr 16) and 0xFF) * frac).roundToInt().coerceIn(0, 255)
        val g = (((c1 shr 8) and 0xFF) * (1.0 - frac) + ((c2 shr 8) and 0xFF) * frac).roundToInt().coerceIn(0, 255)
        val b = ((c1 and 0xFF) * (1.0 - frac) + (c2 and 0xFF) * frac).roundToInt().coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }

    private fun preserveBoundarySpacing(original: String, translated: String): String {
        if (translated.isEmpty()) return translated
        var out = normalizeCjkSpacing(translated)
        if (original.startsWith(' ') && !out.startsWith(' ') && !isCjkOrKana(out.first())) {
            out = " $out"
        }
        if (original.endsWith(' ') && !out.endsWith(' ') && !isCjkOrKana(out.last())) {
            out = "$out "
        }
        return out
    }

    /**
     * Removes awkward machine-translation spaces between adjacent CJK characters or CJK punctuation
     * (e.g. `"国王的 招募"` -> `"国王的招募"`, `"粒子 数量 ， 还能"` -> `"粒子数量，还能"`), while keeping
     * natural spacing between CJK and Latin/digits (`"按住 Shift 以按 5 修改"`).
     */
    internal fun normalizeCjkSpacing(text: String): String {
        if (text.length < 3 || !text.contains(' ')) return text
        var cur = text
        var next = CJK_BETWEEN_SPACES_REGEX.replace(cur, "$1$2")
        while (next != cur) {
            cur = next
            next = CJK_BETWEEN_SPACES_REGEX.replace(cur, "$1$2")
        }
        return cur
    }

    private fun isCjkOrKana(ch: Char): Boolean {
        val code = ch.code
        return code in 0x3040..0x30FF || code in 0x3400..0x4DBF || code in 0x4E00..0x9FFF
    }

    private fun isTranslatableChunk(text: String): Boolean {
        return FancyFontNormalizer.containsTranslatableLetter(text)
    }

    /**
     * Splits a single text leaf around custom resource-pack PUA texture-font / negative-space runs
     * (`U+E000..U+F8FF`, `U+C0000..U+10FFFF`) so custom bitmap icons and their kerning spacers stay
     * 100% untouched as [NodeContent.ImmutableAtom] `FixedPiece`s with their original custom font,
     * while surrounding human text enters clean `TranslatableSlot`s without confusing translators.
     */
    private fun <S> appendTextSplittingPuaRuns(
        text: String,
        effectiveStyle: S,
        out: MutableList<RawLeaf<S>>,
    ) {
        var hasPua = false
        var idx = 0
        while (idx < text.length) {
            val cp = text.codePointAt(idx)
            if (isCustomTexturePua(cp)) {
                hasPua = true
                break
            }
            idx += Character.charCount(cp)
        }
        if (!hasPua || !isTranslatableChunk(text)) {
            out.add(RawLeaf(NodeContent.Text(text), effectiveStyle))
            return
        }

        val buf = StringBuilder()
        var currentIsPua = isCustomTexturePua(text.codePointAt(0))
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val isPua = isCustomTexturePua(cp)
            if (isPua != currentIsPua && buf.isNotEmpty()) {
                out.add(RawLeaf(NodeContent.Text(buf.toString()), effectiveStyle))
                buf.setLength(0)
                currentIsPua = isPua
            }
            buf.appendCodePoint(cp)
            i += charCount
        }
        if (buf.isNotEmpty()) {
            out.add(RawLeaf(NodeContent.Text(buf.toString()), effectiveStyle))
        }
    }

    private fun <S> hasStructuralFixedPieceBetweenSlots(pieces: List<FlatPiece<S>>): Boolean {
        val firstSlot = pieces.indexOfFirst { it is FlatPiece.TranslatableSlot }
        val lastSlot = pieces.indexOfLast { it is FlatPiece.TranslatableSlot }
        if (firstSlot < 0 || lastSlot <= firstSlot) return false
        for (idx in (firstSlot + 1) until lastSlot) {
            val piece = pieces[idx] as? FlatPiece.FixedPiece ?: continue
            when (val c = piece.content) {
                is NodeContent.ImmutableAtom -> return true
                is NodeContent.Text -> {
                    var i = 0
                    while (i < c.value.length) {
                        val cp = c.value.codePointAt(i)
                        if (cp == '\n'.code || cp == '\r'.code || isCustomTexturePua(cp)) {
                            return true
                        }
                        i += Character.charCount(cp)
                    }
                }
            }
        }
        return false
    }

    private fun isCustomTexturePua(cp: Int): Boolean {
        return FancyFontNormalizer.isCustomTexturePua(cp)
    }
}
