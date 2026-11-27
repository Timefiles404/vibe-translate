package dev.vibetranslate.core.ux

import dev.vibetranslate.core.glossary.AnnotationKind
import dev.vibetranslate.core.glossary.BoundaryCrowdsourcedStore
import dev.vibetranslate.core.glossary.ConsensusStatus
import dev.vibetranslate.core.glossary.ResolvedTerm
import dev.vibetranslate.core.pipeline.FancyFontNormalizer
import dev.vibetranslate.core.pipeline.GamerSlangGlossary

/**
 * Pure-Kotlin Smart Word-Boundary Snapper for Alt + Mouse-Drag selection.
 * Automatically snaps arbitrary drag endpoints to whole word/phrase boundaries so players
 * can effortlessly select `"Fixate"`, `"Meteor Shower"`, or `"Right-Click"` without clipping letters.
 */
object WordBoundarySnapper {

    data class SnappedRange(
        val startIndex: Int,
        val endIndexExclusive: Int,
        val selectedText: String,
    )

    fun snapDragSelection(lineText: String, anchorCharIndex: Int, currentCharIndex: Int): SnappedRange? {
        if (lineText.isEmpty()) return null
        val clampedA = anchorCharIndex.coerceIn(0, lineText.lastIndex)
        val clampedB = currentCharIndex.coerceIn(0, lineText.lastIndex)
        var start = minOf(clampedA, clampedB)
        var end = maxOf(clampedA, clampedB)

        // If dragging started on whitespace/punctuation, nudge inward toward a word char if possible
        while (start <= end && !isWordBodyChar(lineText[start])) {
            start++
        }
        while (end >= start && !isWordBodyChar(lineText[end])) {
            end--
        }
        if (start > end) {
            // Single click on adjacent punctuation/space -> try snapping to nearest word within 1 char
            val probe = clampedA
            val candidate = when {
                isWordBodyChar(lineText[probe]) -> probe
                probe > 0 && isWordBodyChar(lineText[probe - 1]) -> probe - 1
                probe + 1 < lineText.length && isWordBodyChar(lineText[probe + 1]) -> probe + 1
                else -> return null
            }
            start = candidate
            end = candidate
        }

        // Expand left to full word boundary
        while (start > 0 && isWordExpansionChar(lineText, start - 1)) {
            start--
        }
        // Expand right to full word boundary
        while (end + 1 < lineText.length && isWordExpansionChar(lineText, end + 1)) {
            end++
        }

        // Trim any stray edge hyphens/apostrophes
        while (start <= end && !isWordBodyChar(lineText[start])) start++
        while (end >= start && !isWordBodyChar(lineText[end])) end--
        if (start > end) return null

        val extracted = lineText.substring(start, end + 1).trim()
        if (extracted.isEmpty() || !FancyFontNormalizer.containsTranslatableLetter(extracted)) return null

        val trimmedStart = lineText.indexOf(extracted, start).takeIf { it >= 0 } ?: start
        return SnappedRange(
            startIndex = trimmedStart,
            endIndexExclusive = trimmedStart + extracted.length,
            selectedText = extracted,
        )
    }

    private fun isWordBodyChar(ch: Char): Boolean {
        val code = ch.code
        if (code in 0xE000..0xF8FF) return false
        return ch.isLetterOrDigit() || ch == '_' ||
            FancyFontNormalizer.containsTranslatableLetter(ch.toString())
    }

    private fun isWordExpansionChar(text: String, idx: Int): Boolean {
        val ch = text[idx]
        if (isWordBodyChar(ch)) return true
        // Allow interior hyphen or apostrophe connecting two word chars (e.g. "Right-Click", "don't")
        if ((ch == '-' || ch == '\'' || ch == '’') && idx > 0 && idx + 1 < text.length) {
            return isWordBodyChar(text[idx - 1]) && isWordBodyChar(text[idx + 1])
        }
        return false
    }
}

enum class HighlightSource {
    PERSONAL_LOCKED,
    COMMUNITY_CONSENSUS,
    COMMUNITY_CANDIDATE,
    BUILTIN_EXPANSION,
    BUILTIN_GLOSSARY,
}

data class HighlightedSpan(
    val startIndex: Int,
    val endIndexExclusive: Int,
    val matchedText: String,
    val canonicalTerm: String,
    val activeTranslation: String,
    val kind: AnnotationKind,
    val source: HighlightSource,
    val resolvedTerm: ResolvedTerm? = null,
)

/**
 * Scans a displayed line of text (e.g. a Chat line or Frozen Tooltip line) to locate all
 * non-overlapping highlighted spans from:
 * 1. Per-boundary user annotations & community consensus/candidates
 * 2. Built-in [GamerSlangGlossary] abbreviation expansions & MC terminology hints
 */
object TermHighlightScanner {

    fun scanLine(
        lineText: String,
        crowdsourcedStore: BoundaryCrowdsourcedStore?,
        targetLang: String,
    ): List<HighlightedSpan> {
        if (lineText.isBlank()) return emptyList()
        val normalizedLine = FancyFontNormalizer.normalize(lineText)
        // Only use normalized matching when character lengths match 1:1 (true for ASCII, Small Caps, Fullwidth)
        val searchLine = if (normalizedLine.length == lineText.length) normalizedLine else lineText

        val candidates = ArrayList<HighlightedSpan>()

        // 1. Boundary crowdsourced / personal annotations (highest priority)
        if (crowdsourcedStore != null && crowdsourcedStore.size() > 0) {
            val activeTerms = crowdsourcedStore.allResolvedTerms(targetLang)
            for (resolved in activeTerms) {
                val pattern = buildWholeTermRegex(resolved.displayTerm)
                val source = when (resolved.winning.status) {
                    ConsensusStatus.PERSONAL_LOCKED -> HighlightSource.PERSONAL_LOCKED
                    ConsensusStatus.CONSENSUS -> HighlightSource.COMMUNITY_CONSENSUS
                    ConsensusStatus.CANDIDATE -> HighlightSource.COMMUNITY_CANDIDATE
                    ConsensusStatus.SUPPRESSED -> continue
                }
                val cand = resolved.winning.candidate
                val displayTrans = when (cand.kind) {
                    AnnotationKind.KEEP_ORIGINAL -> "[保留原文]"
                    AnnotationKind.SOURCE_EXPANSION -> "→ ${cand.text}"
                    AnnotationKind.TERM_TRANSLATION -> cand.text
                }
                for (m in pattern.findAll(searchLine)) {
                    candidates.add(
                        HighlightedSpan(
                            startIndex = m.range.first,
                            endIndexExclusive = m.range.last + 1,
                            matchedText = lineText.substring(m.range.first, m.range.last + 1),
                            canonicalTerm = resolved.displayTerm,
                            activeTranslation = displayTrans,
                            kind = cand.kind,
                            source = source,
                            resolvedTerm = resolved,
                        ),
                    )
                }
            }
        }

        // 2. Built-in GamerSlangGlossary expansions & MC glossary terms
        val builtinMatches = GamerSlangGlossary.findBuiltinMatchesInLine(searchLine, targetLang)
        for (bm in builtinMatches) {
            candidates.add(
                HighlightedSpan(
                    startIndex = bm.startIndex,
                    endIndexExclusive = bm.endIndexExclusive,
                    matchedText = lineText.substring(bm.startIndex, bm.endIndexExclusive),
                    canonicalTerm = bm.term,
                    activeTranslation = if (bm.isExpansion) "展开: ${bm.value}" else bm.value,
                    kind = if (bm.isExpansion) AnnotationKind.SOURCE_EXPANSION else AnnotationKind.TERM_TRANSLATION,
                    source = if (bm.isExpansion) HighlightSource.BUILTIN_EXPANSION else HighlightSource.BUILTIN_GLOSSARY,
                    resolvedTerm = null,
                ),
            )
        }

        if (candidates.isEmpty()) return emptyList()

        // Sort by priority (User/Community > Builtin), then longest match first, then leftmost
        val sorted = candidates.sortedWith(
            compareBy<HighlightedSpan> { priorityRank(it.source) }
                .thenByDescending { it.endIndexExclusive - it.startIndex }
                .thenBy { it.startIndex },
        )

        val accepted = ArrayList<HighlightedSpan>()
        for (span in sorted) {
            val overlaps = accepted.any { existing ->
                span.startIndex < existing.endIndexExclusive && existing.startIndex < span.endIndexExclusive
            }
            if (!overlaps) {
                accepted.add(span)
            }
        }
        return accepted.sortedBy { it.startIndex }
    }

    private fun priorityRank(source: HighlightSource): Int = when (source) {
        HighlightSource.PERSONAL_LOCKED -> 0
        HighlightSource.COMMUNITY_CONSENSUS -> 1
        HighlightSource.COMMUNITY_CANDIDATE -> 2
        HighlightSource.BUILTIN_GLOSSARY -> 3
        HighlightSource.BUILTIN_EXPANSION -> 4
    }

    private fun buildWholeTermRegex(term: String): Regex {
        val escaped = Regex.escape(term)
        val isAsciiWord = term.first().code < 128 && term.last().code < 128 &&
            (term.first().isLetterOrDigit() && term.last().isLetterOrDigit())
        return if (isAsciiWord) {
            Regex("""(?<![A-Za-z0-9_])$escaped(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE)
        } else {
            Regex(escaped, RegexOption.IGNORE_CASE)
        }
    }
}
