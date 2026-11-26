package dev.vibetranslate.core.pipeline

/**
 * System 0 Lossless Component AST Projection Protocol (generic over platform Style type S).
 *
 * Flattens a rich Component tree into indexed text markers (e.g. "⟦0⟧Slayer Sword ⟦1⟧+15 DMG")
 * while holding exact references to original Style objects in a sideband table, preserving
 * RGB/Legacy colors, custom fonts, bold/italic, HoverEvent, ClickEvent, and non-translatable icon atoms.
 */
object ComponentAstProjector {

    sealed interface NodeContent {
        data class Text(val value: String) : NodeContent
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
        val rootStyle: S,
    ) {
        val hasTranslatableSlots: Boolean get() = styleTable.isNotEmpty()
    }

    private val MARKER_REGEX = Regex("""⟦(\d+)⟧""")

    fun <S> project(
        root: AstNode<S>,
        emptyStyle: S,
        mergeStyle: (parent: S, child: S) -> S,
    ): ProjectedAst<S> {
        val pieces = mutableListOf<FlatPiece<S>>()
        val styleTable = mutableListOf<S>()

        fun traverse(node: AstNode<S>, inheritedStyle: S) {
            val effective = mergeStyle(inheritedStyle, node.style)
            when (val c = node.content) {
                is NodeContent.ImmutableAtom -> {
                    pieces.add(FlatPiece.FixedPiece(c, effective))
                }
                is NodeContent.Text -> {
                    if (c.value.isNotEmpty()) {
                        if (isTranslatableChunk(c.value)) {
                            val idx = styleTable.size
                            styleTable.add(effective)
                            pieces.add(FlatPiece.TranslatableSlot(idx, c.value, effective))
                        } else {
                            pieces.add(FlatPiece.FixedPiece(c, effective))
                        }
                    }
                }
            }
            for (child in node.children) {
                traverse(child, effective)
            }
        }

        traverse(root, emptyStyle)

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
            rootStyle = emptyStyle,
        )
    }

    /**
     * Reassembles a rich AST node tree from the translated indexed string while preserving
     * original Style object references, supporting reordered slots and graceful fallback.
     */
    fun <S> reassemble(
        projected: ProjectedAst<S>,
        translatedEncoded: String,
    ): AstNode<S> {
        if (!projected.hasTranslatableSlots) return projected.originalRoot
        if (translatedEncoded.isBlank()) return projected.originalRoot

        val matches = MARKER_REGEX.findAll(translatedEncoded).toList()

        // Single-slot graceful fallback if the translation model stripped ⟦0⟧
        if (matches.isEmpty()) {
            if (projected.styleTable.size == 1) {
                return buildFromSlotTexts(
                    projected = projected,
                    orderedTranslatedSlots = listOf(0 to translatedEncoded),
                )
            }
            return projected.originalRoot
        }

        val parsedSlots = mutableListOf<Pair<Int, String>>()
        val leadingPrefix = translatedEncoded.substring(0, matches.first().range.first)

        for (i in matches.indices) {
            val current = matches[i]
            val slotIndex = current.groupValues[1].toIntOrNull() ?: return projected.originalRoot
            if (slotIndex !in projected.styleTable.indices) {
                return projected.originalRoot
            }
            val chunkStart = current.range.last + 1
            val chunkEnd = if (i + 1 < matches.size) matches[i + 1].range.first else translatedEncoded.length
            val rawChunk = translatedEncoded.substring(chunkStart, chunkEnd)
            val finalChunk = if (i == 0 && leadingPrefix.isNotEmpty()) leadingPrefix + rawChunk else rawChunk
            parsedSlots.add(slotIndex to finalChunk)
        }

        return buildFromSlotTexts(projected, parsedSlots)
    }

    private fun <S> buildFromSlotTexts(
        projected: ProjectedAst<S>,
        orderedTranslatedSlots: List<Pair<Int, String>>,
    ): AstNode<S> {
        // Check whether slot order stayed monotonic (0, 1, 2...) or was reordered by grammar (e.g. 1, 0)
        val isNaturalOrder = orderedTranslatedSlots.map { it.first } == projected.styleTable.indices.toList()
        val slotMap = orderedTranslatedSlots.toMap()

        val assembledChildren = mutableListOf<AstNode<S>>()
        if (isNaturalOrder) {
            for (piece in projected.pieces) {
                when (piece) {
                    is FlatPiece.FixedPiece -> {
                        assembledChildren.add(AstNode(piece.content, piece.effectiveStyle))
                    }
                    is FlatPiece.TranslatableSlot -> {
                        val text = slotMap[piece.slotIndex] ?: piece.originalText
                        val adjustedText = preserveBoundarySpacing(piece.originalText, text)
                        assembledChildren.add(AstNode(NodeContent.Text(adjustedText), piece.effectiveStyle))
                    }
                }
            }
        } else {
            // Preserve leading/interstitial fixed pieces before their original anchor where possible,
            // then emit reordered translatable slots with their exact original Style references.
            val emittedSlots = mutableSetOf<Int>()
            for (piece in projected.pieces) {
                if (piece is FlatPiece.FixedPiece) {
                    assembledChildren.add(AstNode(piece.content, piece.effectiveStyle))
                } else if (piece is FlatPiece.TranslatableSlot && !emittedSlots.contains(piece.slotIndex)) {
                    // Emit the reordered sequence at the position of the first translatable slot
                    if (emittedSlots.isEmpty()) {
                        for ((slotIdx, text) in orderedTranslatedSlots) {
                            emittedSlots.add(slotIdx)
                            assembledChildren.add(
                                AstNode(
                                    content = NodeContent.Text(text),
                                    style = projected.styleTable[slotIdx],
                                ),
                            )
                        }
                    }
                }
            }
            // Fallback for any slot omitted by the translator
            for (piece in projected.pieces) {
                if (piece is FlatPiece.TranslatableSlot && piece.slotIndex !in emittedSlots) {
                    assembledChildren.add(AstNode(NodeContent.Text(piece.originalText), piece.effectiveStyle))
                }
            }
        }

        return AstNode(
            content = NodeContent.Text(""),
            style = projected.rootStyle,
            children = assembledChildren,
        )
    }

    private fun preserveBoundarySpacing(original: String, translated: String): String {
        var out = translated
        if (original.startsWith(' ') && !out.startsWith(' ')) {
            out = " $out"
        }
        if (original.endsWith(' ') && !out.endsWith(' ')) {
            out = "$out "
        }
        return out
    }

    private fun isTranslatableChunk(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            if (code in 0xE000..0xF8FF) continue
            if (Character.isLetter(code)) return true
        }
        return false
    }
}
