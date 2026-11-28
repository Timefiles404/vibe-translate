package dev.vibetranslate.common.bridge

import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.diag.DiagnosticsEventCategory
import dev.vibetranslate.core.pipeline.FancyFontNormalizer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.FormattedText
import net.minecraft.network.chat.Style

/**
 * Pixel-geometry & custom-font layout protector for heavily customized resource-pack servers
 * (e.g. Wynncraft, Origin Realms, MCC Island, ItemsAdder / Oraxen).
 *
 * Uses Minecraft's live [net.minecraft.client.gui.Font] to detect:
 * 1. **Negative-width cursor rewinds after translatable text** (`advance < 0`), where changing
 *    text width causes cascading horizontal drift across subsequent sprites and centered canvases.
 * 2. **Multi-anchor PUA/negative-space HUD canvases**, where a single Title/Subtitle/ActionBar/
 *    BossBar/ScreenTitle places multiple independent UI controls via pixel-calibrated offsets.
 * 3. **Custom HUD Y-offset fonts** (`ascent`-shifted or shader-positioned bitmap fonts) on HUD
 *    overlays whose vertical placement would be destroyed if reset to `minecraft:default` for CJK.
 *
 * Also emits deduplicated, non-blocking layout diagnostics to
 * `<gameDir>/config/vibetranslate/layout-diagnostics.log` (capped per session, zero render-thread I/O)
 * so resource-pack font IDs, codepoints, and pixel widths can be audited with zero guesswork.
 */
object McComponentLayoutGuard {

    enum class Surface(
        val isHudOverlay: Boolean,
        val isPositionSensitive: Boolean,
    ) {
        TITLE(isHudOverlay = true, isPositionSensitive = true),
        SUBTITLE(isHudOverlay = true, isPositionSensitive = true),
        ACTION_BAR(isHudOverlay = true, isPositionSensitive = true),
        BOSS_BAR(isHudOverlay = true, isPositionSensitive = true),
        SCREEN_TITLE(isHudOverlay = false, isPositionSensitive = true),
        HELD_ITEM(isHudOverlay = false, isPositionSensitive = false),
        SCOREBOARD(isHudOverlay = false, isPositionSensitive = false),
        TOOLTIP(isHudOverlay = false, isPositionSensitive = false),
        CHAT(isHudOverlay = false, isPositionSensitive = false),
        WORLD_TEXT(isHudOverlay = false, isPositionSensitive = false),
    }

    enum class LayoutVerdict {
        SAFE,
        SKIP_NEGATIVE_SHIFT_AFTER_TEXT,
        SKIP_MULTI_ANCHOR_HUD,
        SKIP_CUSTOM_HUD_FONT,
    }

    private data class LeafRun(
        val fontId: String?,
        val colorRgb: Int?,
        val widthPx: Int,
        val negativePx: Int,
        val isPua: Boolean,
        val isSpacingFont: Boolean,
        val isTranslatable: Boolean,
        val text: String,
    )

    private const val MAX_DIAG_ENTRIES_PER_SESSION = 180
    private val diagTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val loggedSignatures = ConcurrentHashMap.newKeySet<String>()
    private val sessionHeaderWritten = AtomicBoolean(false)
    private val diagFileLock = Any()

    /**
     * Inspects [component] on [surface] and returns [LayoutVerdict.SAFE] if it can be translated
     * in-place without breaking custom resource-pack pixel layout, or a `SKIP_*` verdict otherwise.
     *
     * Fast path: plain default-font Components without PUA characters return [LayoutVerdict.SAFE]
     * immediately without calling `Font.width` or allocating leaf snapshots.
     */
    fun inspect(component: Component?, surface: Surface): LayoutVerdict {
        if (component == null) return LayoutVerdict.SAFE

        // Fast zero-overhead pre-check: 99% of vanilla/normal text exits immediately here.
        var hasCustomFont = false
        var hasPua = false
        component.visit(
            FormattedText.StyledContentConsumer<Unit> { style, text ->
                if (!hasCustomFont && isNonDefaultFont(McComponentAstBridge.extractFontId(style))) {
                    hasCustomFont = true
                }
                if (!hasPua && containsCustomPua(text)) {
                    hasPua = true
                }
                Optional.empty()
            },
            Style.EMPTY,
        )
        if (!hasCustomFont && !hasPua) {
            return LayoutVerdict.SAFE
        }

        val font = Minecraft.getInstance()?.font
        val runs = ArrayList<LeafRun>(12)
        val allCustomFonts = LinkedHashSet<String>()
        val yOffsetCustomFontsOnText = LinkedHashSet<String>()

        var seenAnyTranslatable = false
        var anchorCount = 0
        var inTranslatableAnchor = false
        var sawLayoutControlSinceLastAnchor = false
        var hasLayoutControlBetweenAnchors = false
        var negShiftAfterTextPx = 0
        var negControlAfterText = false
        var lastAnchorFontId: String? = null

        component.visit(
            FormattedText.StyledContentConsumer<Unit> { effectiveStyle, segmentText ->
                if (segmentText.isEmpty()) return@StyledContentConsumer Optional.empty()
                val fontId = McComponentAstBridge.extractFontId(effectiveStyle)
                val nonDefaultFont = isNonDefaultFont(fontId)
                if (nonDefaultFont && fontId != null) {
                    allCustomFonts.add(fontId)
                }
                val profile = McResourcePackFontRegistry.getProfile(fontId)
                val isSpacingFont = FancyFontNormalizer.isSpacingOrOffsetFontId(fontId) ||
                    (nonDefaultFont && profile.spaceAdvances.isNotEmpty() && profile.textBitmapCodePoints.isEmpty() && profile.iconCodePoints.isEmpty())
                val isPureIconFont = nonDefaultFont && (profile.isPureIconOrSpaceFont || profile.isInvisibleFont)

                forEachPuaSplitRun(segmentText) { runText, isPuaRun ->
                    val runWidth = measureWidth(font, runText, effectiveStyle)
                    val negInfo = measureNegativeAdvance(font, runText, effectiveStyle, runWidth, isPuaRun, isSpacingFont)
                    val isSelfContainedIconBadge = isPureIconFont && runWidth >= 0
                    val isTranslatable = !isSpacingFont &&
                        !isPureIconFont &&
                        !isPuaRun &&
                        FancyFontNormalizer.containsTranslatableLetter(runText)

                    runs.add(
                        LeafRun(
                            fontId = fontId,
                            colorRgb = effectiveStyle.color?.value,
                            widthPx = runWidth,
                            negativePx = negInfo.negativePx,
                            isPua = isPuaRun || isPureIconFont,
                            isSpacingFont = isSpacingFont,
                            isTranslatable = isTranslatable,
                            text = runText,
                        ),
                    )

                    if (isTranslatable) {
                        if (nonDefaultFont && fontId != null) {
                            // Use exact parsed font JSON ascent metadata:
                            // - Normal stylized Latin fonts (e.g. `minecraft:language/wynncraft`, ascent=7) are SAFE on Title/Subtitle!
                            // - Y-shifted HUD fonts (e.g. `body_0`, `hud/selector`, `offset/five/-8`) have abnormal ascent -> PROTECT!
                            val isRiskyYOffsetFont = profile.hasAbnormalAscentOnText ||
                                (!profile.supportsCjk && profile.minTextAscent == null)
                            if (isRiskyYOffsetFont) {
                                yOffsetCustomFontsOnText.add(fontId)
                            }
                        }
                        if (!inTranslatableAnchor) {
                            if (seenAnyTranslatable && (sawLayoutControlSinceLastAnchor || fontId != lastAnchorFontId)) {
                                hasLayoutControlBetweenAnchors = true
                            }
                            anchorCount++
                            inTranslatableAnchor = true
                            sawLayoutControlSinceLastAnchor = false
                            lastAnchorFontId = fontId
                        } else if (fontId != lastAnchorFontId && (nonDefaultFont || isNonDefaultFont(lastAnchorFontId))) {
                            // Font switch between custom fonts inside HUD often marks a separate positioned label
                            anchorCount++
                            hasLayoutControlBetweenAnchors = true
                            lastAnchorFontId = fontId
                        }
                        seenAnyTranslatable = true
                    } else {
                        val isLayoutBoundary = isPuaRun || isSpacingFont || isPureIconFont || negInfo.negativePx < 0 || negInfo.hasNegControl
                        if (isLayoutBoundary) {
                            inTranslatableAnchor = false
                            if (seenAnyTranslatable) {
                                sawLayoutControlSinceLastAnchor = true
                                if (!isSelfContainedIconBadge) {
                                    if (negInfo.negativePx < 0) {
                                        negShiftAfterTextPx += negInfo.negativePx
                                    }
                                    if (negInfo.hasNegControl) {
                                        negControlAfterText = true
                                    }
                                }
                            }
                        }
                    }
                }
                Optional.empty()
            },
            Style.EMPTY,
        )

        val verdict = when {
            // 1. Negative cursor rewind after translatable text breaks downstream sprite/text alignment
            surface.isPositionSensitive && (negShiftAfterTextPx <= -4 || (negControlAfterText && negShiftAfterTextPx < 0)) ->
                LayoutVerdict.SKIP_NEGATIVE_SHIFT_AFTER_TEXT

            !surface.isPositionSensitive && negShiftAfterTextPx <= -12 ->
                LayoutVerdict.SKIP_NEGATIVE_SHIFT_AFTER_TEXT

            // 2. Single HUD/ScreenTitle component containing >= 2 text anchors separated by PUA/spacers/custom fonts
            surface.isPositionSensitive && anchorCount >= 2 && hasLayoutControlBetweenAnchors ->
                LayoutVerdict.SKIP_MULTI_ANCHOR_HUD

            // 3. Y-shifted / unknown custom bitmap font on HUD overlays (verified from live font/*.json ascent!)
            surface.isHudOverlay && yOffsetCustomFontsOnText.isNotEmpty() ->
                LayoutVerdict.SKIP_CUSTOM_HUD_FONT

            // 4. Y-shifted custom-font text inside a PUA-textured container ScreenTitle
            surface == Surface.SCREEN_TITLE && yOffsetCustomFontsOnText.isNotEmpty() && (hasPua || negShiftAfterTextPx < 0) ->
                LayoutVerdict.SKIP_CUSTOM_HUD_FONT

            else -> LayoutVerdict.SAFE
        }

        // Record deduplicated async layout diagnostics whenever custom fonts/PUA are observed on translatable content
        if (seenAnyTranslatable || verdict != LayoutVerdict.SAFE) {
            val totalWidth = font?.width(component) ?: 0
            recordLayoutDiagnosticAsync(
                surface = surface,
                verdict = verdict,
                totalWidthPx = totalWidth,
                anchorCount = anchorCount,
                negShiftAfterTextPx = negShiftAfterTextPx,
                allCustomFonts = allCustomFonts,
                runs = runs,
            )
        }

        return verdict
    }

    fun resetSessionDiagnostics() {
        loggedSignatures.clear()
        sessionHeaderWritten.set(false)
    }

    private data class NegAdvanceInfo(val negativePx: Int, val hasNegControl: Boolean)

    private fun measureWidth(font: net.minecraft.client.gui.Font?, text: String, style: Style): Int {
        if (font == null || text.isEmpty()) return 0
        return runCatching { font.width(Component.literal(text).withStyle(style)) }.getOrDefault(0)
    }

    private fun measureNegativeAdvance(
        font: net.minecraft.client.gui.Font?,
        runText: String,
        style: Style,
        runWidth: Int,
        isPuaRun: Boolean,
        isSpacingFont: Boolean,
    ): NegAdvanceInfo {
        var hasNegControl = false
        var idx = 0
        while (idx < runText.length) {
            val cp = runText.codePointAt(idx)
            if (FancyFontNormalizer.isNegativeSpaceControl(cp)) {
                hasNegControl = true
                break
            }
            idx += Character.charCount(cp)
        }

        if (runWidth < 0) {
            return NegAdvanceInfo(negativePx = runWidth, hasNegControl = hasNegControl)
        }

        // If a PUA/spacing run mixes positive sprites + negative rewinds so net width >= 0,
        // inspect individual codepoints (bounded to 32 codepoints) to catch hidden cursor rewinds.
        if (font != null && (isPuaRun || isSpacingFont)) {
            var negSum = 0
            var count = 0
            var i = 0
            while (i < runText.length && count < 32) {
                val cp = runText.codePointAt(i)
                val chLen = Character.charCount(cp)
                val glyphStr = runText.substring(i, i + chLen)
                val gw = measureWidth(font, glyphStr, style)
                if (gw < 0) negSum += gw
                i += chLen
                count++
            }
            if (negSum < 0) {
                return NegAdvanceInfo(negativePx = negSum, hasNegControl = hasNegControl)
            }
        }

        return NegAdvanceInfo(negativePx = 0, hasNegControl = hasNegControl)
    }

    private fun forEachPuaSplitRun(text: String, visitor: (run: String, isPua: Boolean) -> Unit) {
        if (text.isEmpty()) return
        var start = 0
        var currentIsPua = FancyFontNormalizer.isCustomTexturePua(text.codePointAt(0))
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val isPua = FancyFontNormalizer.isCustomTexturePua(cp)
            if (isPua != currentIsPua) {
                visitor(text.substring(start, i), currentIsPua)
                start = i
                currentIsPua = isPua
            }
            i += charCount
        }
        if (start < text.length) {
            visitor(text.substring(start), currentIsPua)
        }
    }

    private fun isNonDefaultFont(fontId: String?): Boolean {
        if (fontId.isNullOrBlank()) return false
        return fontId != "minecraft:default" &&
            fontId != "minecraft:uniform" &&
            fontId != "minecraft:alt" &&
            fontId != "minecraft:illageralt"
    }

    private fun containsCustomPua(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (FancyFontNormalizer.isCustomTexturePua(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun recordLayoutDiagnosticAsync(
        surface: Surface,
        verdict: LayoutVerdict,
        totalWidthPx: Int,
        anchorCount: Int,
        negShiftAfterTextPx: Int,
        allCustomFonts: Set<String>,
        runs: List<LeafRun>,
    ) {
        if (loggedSignatures.size >= MAX_DIAG_ENTRIES_PER_SESSION) return
        val fontKey = allCustomFonts.sorted().joinToString(",")
        val sig = "${surface.name}|${verdict.name}|$fontKey|a=$anchorCount|r=${runs.size}|neg=${negShiftAfterTextPx < 0}"
        if (!loggedSignatures.add(sig)) return

        if (verdict != LayoutVerdict.SAFE) {
            ClientSessionRuntime.diagnostics.recordEvent(
                category = DiagnosticsEventCategory.PIPELINE,
                level = "INFO",
                summary = "LayoutGuard ${surface.name} -> ${verdict.name} (anchors=$anchorCount, negAfter=${negShiftAfterTextPx}px, fonts=[$fontKey])",
            )
        }

        val logPath = ClientSessionRuntime.layoutDiagnosticsPathOrNull() ?: return
        val boundaryId = runCatching { ClientSessionRuntime.activeDynamicBoundary().key.id }.getOrDefault("unknown")
        val timeStr = LocalTime.now().format(diagTimeFormatter)
        val entry = buildString {
            append('[')
            append(timeStr)
            append("] boundary=").append(boundaryId)
            append(" surface=").append(surface.name)
            append(" verdict=").append(verdict.name)
            append(" totalW=").append(totalWidthPx).append("px")
            append(" anchors=").append(anchorCount)
            append(" negAfterText=").append(negShiftAfterTextPx).append("px")
            append(" runs=").append(runs.size)
            append(" customFonts=[").append(fontKey).append("]\n")
            var nonTextLogged = 0
            var omittedNonText = 0
            for (idx in runs.indices) {
                val r = runs[idx]
                if (!r.isTranslatable && nonTextLogged >= 16) {
                    omittedNonText++
                    continue
                }
                if (!r.isTranslatable) nonTextLogged++
                append("  R").append(idx)
                append(" font=").append(r.fontId ?: "default")
                if (r.colorRgb != null) {
                    append(" color=#").append(String.format("%06X", r.colorRgb and 0xFFFFFF))
                }
                append(" w=").append(r.widthPx).append("px")
                if (r.negativePx < 0) {
                    append(" neg=").append(r.negativePx).append("px")
                }
                if (r.isPua) append(" [PUA]")
                if (r.isSpacingFont) append(" [SPACE]")
                if (r.isTranslatable) append(" [TEXT]")
                append(" text=\"").append(escapeForLog(r.text, maxChars = 72)).append("\"\n")
            }
            if (omittedNonText > 0) {
                append("  ... (+").append(omittedNonText).append(" more non-text runs)\n")
            }
        }

        ClientSessionRuntime.scope.launch(Dispatchers.IO) {
            runCatching {
                synchronized(diagFileLock) {
                    Files.createDirectories(logPath.parent)
                    if (sessionHeaderWritten.compareAndSet(false, true)) {
                        val header = "\n=== Vibe Translate Layout Diagnostics Session (${java.time.Instant.now()}) ===\n"
                        Files.writeString(
                            logPath,
                            header,
                            StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND,
                        )
                    }
                    Files.writeString(
                        logPath,
                        entry,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND,
                    )
                }
            }
        }
    }

    private fun escapeForLog(text: String, maxChars: Int): String {
        val sb = StringBuilder(text.length.coerceAtMost(maxChars + 16))
        var i = 0
        while (i < text.length && sb.length < maxChars) {
            val cp = text.codePointAt(i)
            val chLen = Character.charCount(cp)
            when {
                cp == '\n'.code -> sb.append("\\n")
                cp == '\r'.code -> sb.append("\\r")
                cp == '\t'.code -> sb.append("\\t")
                cp == '"'.code -> sb.append("\\\"")
                cp == '\\'.code -> sb.append("\\\\")
                cp < 0x20 || FancyFontNormalizer.isCustomTexturePua(cp) -> {
                    if (cp <= 0xFFFF) {
                        sb.append(String.format("\\u%04X", cp))
                    } else {
                        sb.append(String.format("\\u{%X}", cp))
                    }
                }
                else -> sb.appendCodePoint(cp)
            }
            i += chLen
        }
        if (i < text.length) {
            sb.append("...")
        }
        return sb.toString()
    }
}
