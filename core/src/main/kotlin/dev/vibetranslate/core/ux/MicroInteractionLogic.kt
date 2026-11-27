package dev.vibetranslate.core.ux

import dev.vibetranslate.core.VibeTranslateCore
import dev.vibetranslate.core.model.Languages
import dev.vibetranslate.core.model.OutboundPolicy
import dev.vibetranslate.core.vibe.FastLanguageDetector

/**
 * Pure-Kotlin state machine for the 450ms sliding-window Triple-Space shortcut in ChatScreen.
 *
 * Safeguards:
 * 1. Ignores Space presses while an IME composition (e.g. Pinyin/Kana preedit) is active.
 * 2. Resets streak if any non-Space key is pressed in between (preventing fast English typing false-positives).
 * 3. Computes exact number of trailing spaces to strip from the chat input box upon trigger.
 */
class TripleSpaceDetector(
    private val windowMillis: Long = 450L,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    private val pressTimestamps = LongArray(3)
    private var count: Int = 0

    fun onSpacePressed(isImeComposing: Boolean = false): Boolean {
        if (isImeComposing) {
            reset()
            return false
        }
        val now = clockMillis()
        if (count < 3) {
            pressTimestamps[count] = now
            count++
        } else {
            pressTimestamps[0] = pressTimestamps[1]
            pressTimestamps[1] = pressTimestamps[2]
            pressTimestamps[2] = now
        }

        if (count == 3 && (pressTimestamps[2] - pressTimestamps[0]) <= windowMillis) {
            reset()
            return true
        }
        return false
    }

    fun onNonSpaceKeyPressed() {
        reset()
    }

    fun reset() {
        count = 0
    }

    fun stripMisTypedSpaces(
        currentText: String,
        cursorPosition: Int = currentText.length,
        maxSpaces: Int = 3,
    ): Pair<String, Int> {
        val safeCursor = cursorPosition.coerceIn(0, currentText.length)
        var removeCount = 0
        while (removeCount < maxSpaces && safeCursor - 1 - removeCount >= 0) {
            if (currentText[safeCursor - 1 - removeCount] == ' ') {
                removeCount++
            } else {
                break
            }
        }
        if (removeCount == 0) return currentText to safeCursor
        val updated = currentText.removeRange(safeCursor - removeCount, safeCursor)
        return updated to (safeCursor - removeCount)
    }
}

/**
 * Single-message escape hatch parser (leading backtick `` ` `` skips outbound translation once).
 */
object DraftEscapeHatch {
    sealed interface Result {
        data class BypassOnce(val strippedMessage: String) : Result
        data class NormalDraft(val message: String) : Result
    }

    fun inspect(rawDraft: String): Result {
        if (rawDraft.startsWith(VibeTranslateCore.ESCAPE_PREFIX) && rawDraft.length > 1) {
            return Result.BypassOnce(rawDraft.substring(1))
        }
        return Result.NormalDraft(rawDraft)
    }
}

/**
 * Zero-allocation-friendly parser & live outbound language previewer for both normal chat
 * and private whisper commands (`/msg`, `/tell`, `/w`, `/whisper`, `/r`, `/reply`).
 */
object OutboundDraftAnalyzer {

    enum class BadgeTone {
        TRANSLATE, // Emerald: will translate into target language
        CONTEXTUAL, // Sky/Cyan: System 1 contextual routing
        ORIGINAL, // Slate/Teal: sending as-is in detected/original language
        ASK, // Amber: UNSET policy will prompt on send
        BYPASS, // Gold: explicit single-backtick escape
        COMMAND, // Muted: non-chat Minecraft command
    }

    data class ParsedDraft(
        val isCommandOnly: Boolean,
        val isWhisper: Boolean,
        val commandPrefix: String, // e.g. "/msg Bob " or "/r " or ""
        val messageBody: String,
        val isEscapeBypass: Boolean,
    )

    data class OutboundBadgePreview(
        val label: String,
        val tooltip: String,
        val tone: BadgeTone,
        val parsed: ParsedDraft,
    )

    private val TWO_ARG_WHISPER_REGEX = Regex("""^(/(?:msg|tell|w|whisper|m|pm)\s+\S+\s+)(.+)$""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val REPLY_WHISPER_REGEX = Regex("""^(/(?:r|reply)\s+)(.+)$""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val PARTIAL_WHISPER_HEADER_REGEX = Regex("""^/(?:msg|tell|w|whisper|m|pm|r|reply)(?:\s+\S*)?\s*$""", RegexOption.IGNORE_CASE)

    fun parse(rawDraft: String): ParsedDraft {
        val trimmedStart = rawDraft.trimStart()
        if (trimmedStart.isEmpty()) {
            return ParsedDraft(
                isCommandOnly = false,
                isWhisper = false,
                commandPrefix = "",
                messageBody = "",
                isEscapeBypass = false,
            )
        }

        if (trimmedStart.startsWith("/")) {
            val twoArg = TWO_ARG_WHISPER_REGEX.matchEntire(trimmedStart)
            if (twoArg != null) {
                val prefix = twoArg.groupValues[1]
                val rawBody = twoArg.groupValues[2]
                return when (val esc = DraftEscapeHatch.inspect(rawBody)) {
                    is DraftEscapeHatch.Result.BypassOnce -> ParsedDraft(
                        isCommandOnly = false,
                        isWhisper = true,
                        commandPrefix = prefix,
                        messageBody = esc.strippedMessage,
                        isEscapeBypass = true,
                    )
                    is DraftEscapeHatch.Result.NormalDraft -> ParsedDraft(
                        isCommandOnly = false,
                        isWhisper = true,
                        commandPrefix = prefix,
                        messageBody = esc.message,
                        isEscapeBypass = false,
                    )
                }
            }

            val reply = REPLY_WHISPER_REGEX.matchEntire(trimmedStart)
            if (reply != null) {
                val prefix = reply.groupValues[1]
                val rawBody = reply.groupValues[2]
                return when (val esc = DraftEscapeHatch.inspect(rawBody)) {
                    is DraftEscapeHatch.Result.BypassOnce -> ParsedDraft(
                        isCommandOnly = false,
                        isWhisper = true,
                        commandPrefix = prefix,
                        messageBody = esc.strippedMessage,
                        isEscapeBypass = true,
                    )
                    is DraftEscapeHatch.Result.NormalDraft -> ParsedDraft(
                        isCommandOnly = false,
                        isWhisper = true,
                        commandPrefix = prefix,
                        messageBody = esc.message,
                        isEscapeBypass = false,
                    )
                }
            }

            val partialWhisper = PARTIAL_WHISPER_HEADER_REGEX.matches(trimmedStart)
            return ParsedDraft(
                isCommandOnly = !partialWhisper,
                isWhisper = partialWhisper,
                commandPrefix = trimmedStart,
                messageBody = "",
                isEscapeBypass = false,
            )
        }

        return when (val esc = DraftEscapeHatch.inspect(trimmedStart)) {
            is DraftEscapeHatch.Result.BypassOnce -> ParsedDraft(
                isCommandOnly = false,
                isWhisper = false,
                commandPrefix = "",
                messageBody = esc.strippedMessage,
                isEscapeBypass = true,
            )
            is DraftEscapeHatch.Result.NormalDraft -> ParsedDraft(
                isCommandOnly = false,
                isWhisper = false,
                commandPrefix = "",
                messageBody = esc.message,
                isEscapeBypass = false,
            )
        }
    }

    /**
     * Computes a compact, real-time indicator badge for the left edge of the chat input box
     * so the player always knows which language their message/whisper will be sent in.
     */
    fun previewBadge(
        rawDraft: String,
        isBoundaryDormant: Boolean,
        boundaryDominantLang: String,
        outboundPolicy: OutboundPolicy,
        userPreferredLang: String,
    ): OutboundBadgePreview {
        val parsed = parse(rawDraft)
        val dominant = boundaryDominantLang.takeIf { it != Languages.UNKNOWN } ?: Languages.EN
        val targetTag = shortLangTag(dominant)
        val userTag = shortLangTag(userPreferredLang)
        val channelPrefix = if (parsed.isWhisper) "私·" else ""

        if (parsed.isCommandOnly) {
            return OutboundBadgePreview(
                label = "CMD",
                tooltip = "系统指令：原样执行，不参与翻译",
                tone = BadgeTone.COMMAND,
                parsed = parsed,
            )
        }

        if (parsed.isEscapeBypass) {
            val det = FastLanguageDetector.detect(parsed.messageBody).language
            val langTag = if (det != Languages.UNKNOWN) shortLangTag(det) else userTag
            return OutboundBadgePreview(
                label = "${channelPrefix}原·$langTag",
                tooltip = "反引号单次免翻：将按原文 ($langTag) 直接发出",
                tone = BadgeTone.BYPASS,
                parsed = parsed,
            )
        }

        val body = parsed.messageBody.trim()
        if (body.isEmpty()) {
            return when {
                isBoundaryDormant || outboundPolicy == OutboundPolicy.NEVER -> OutboundBadgePreview(
                    label = "${channelPrefix}原·$userTag",
                    tooltip = "当前策略不翻译出口发言 · 点击打开命令面板",
                    tone = BadgeTone.ORIGINAL,
                    parsed = parsed,
                )
                outboundPolicy == OutboundPolicy.ALWAYS -> OutboundBadgePreview(
                    label = "${channelPrefix}→$targetTag",
                    tooltip = "当前策略：外语发言将自动翻译为 $targetTag 发出 · 点击切换",
                    tone = BadgeTone.TRANSLATE,
                    parsed = parsed,
                )
                outboundPolicy == OutboundPolicy.CONTEXTUAL -> OutboundBadgePreview(
                    label = "${channelPrefix}智·$targetTag",
                    tooltip = "当前策略：System 1 感知语境智能决定是否译为 $targetTag · 点击切换",
                    tone = BadgeTone.CONTEXTUAL,
                    parsed = parsed,
                )
                else -> OutboundBadgePreview(
                    label = "${channelPrefix}?$targetTag",
                    tooltip = "发送非 $targetTag 内容时将弹出策略选择 · 点击预设",
                    tone = BadgeTone.ASK,
                    parsed = parsed,
                )
            }
        }

        val det = FastLanguageDetector.detect(body)
        val detectedTag = if (det.language != Languages.UNKNOWN) shortLangTag(det.language) else userTag

        if (isBoundaryDormant || outboundPolicy == OutboundPolicy.NEVER) {
            return OutboundBadgePreview(
                label = "${channelPrefix}$detectedTag",
                tooltip = "将以原文 ($detectedTag) 直接发出 · 点击可切换翻译策略",
                tone = BadgeTone.ORIGINAL,
                parsed = parsed,
            )
        }

        // Draft is already in the server's dominant language (or universal/ambiguous ASCII like "gg")
        if (det.language == Languages.UNKNOWN || Languages.isSameLanguageFamily(det.language, dominant)) {
            return OutboundBadgePreview(
                label = "${channelPrefix}$detectedTag",
                tooltip = "已是目标语言，将以 $detectedTag 原样发出",
                tone = BadgeTone.ORIGINAL,
                parsed = parsed,
            )
        }

        // Draft differs from server's dominant language
        return when (outboundPolicy) {
            OutboundPolicy.ALWAYS -> OutboundBadgePreview(
                label = "${channelPrefix}→$targetTag",
                tooltip = "将自动翻译为 $targetTag 发出（行首加 ` 可原样直发）",
                tone = BadgeTone.TRANSLATE,
                parsed = parsed,
            )
            OutboundPolicy.CONTEXTUAL -> OutboundBadgePreview(
                label = "${channelPrefix}智→$targetTag",
                tooltip = "将由 System 1 结合上下文决定是否译为 $targetTag（行首加 ` 原样直发）",
                tone = BadgeTone.CONTEXTUAL,
                parsed = parsed,
            )
            OutboundPolicy.UNSET -> OutboundBadgePreview(
                label = "${channelPrefix}?→$targetTag",
                tooltip = "按 Enter 发送时将询问是否翻译为 $targetTag（点击直接选择策略）",
                tone = BadgeTone.ASK,
                parsed = parsed,
            )
            OutboundPolicy.NEVER -> OutboundBadgePreview(
                label = "${channelPrefix}$detectedTag",
                tooltip = "将以原文 ($detectedTag) 直接发出",
                tone = BadgeTone.ORIGINAL,
                parsed = parsed,
            )
        }
    }

    fun shortLangTag(langCode: String): String {
        val norm = Languages.normalize(langCode)
        return when {
            norm.startsWith("zh") -> "中"
            norm == "en" -> "EN"
            norm == "ja" -> "日"
            norm == "ko" -> "韩"
            norm == "ru" -> "RU"
            norm == "fr" -> "FR"
            norm == "de" -> "DE"
            norm == "es" -> "ES"
            norm == "pt" -> "PT"
            else -> norm.uppercase().take(2)
        }
    }
}
