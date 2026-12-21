package com.openandroidintelligence.conversation.title

import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import java.text.BreakIterator
import java.util.Locale

object ConversationTitlePolicy {
    private const val MAX_GRAPHEMES = 48
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun generateTitle(
        firstMessage: OutgoingMessage,
        attachmentNames: List<String> = emptyList(),
        locale: Locale = Locale.getDefault(),
    ): String {
        val rawText = ContextInjectionFilter.sanitizeText(
            text = firstMessage.text,
            role = ContextInjectionFilter.SenderRole.USER,
            streaming = false,
        )
        if (rawText == "/new" || rawText.startsWith("/new ")) {
            return ""
        }
        if (rawText.isBlank()) return attachmentTitle(firstMessage, attachmentNames, locale)

        val firstLine = rawText.lines().firstOrNull { it.isNotBlank() }?.trim() ?: ""
        return truncateGraphemes(firstLine, locale)
    }

    private fun attachmentTitle(firstMessage: OutgoingMessage, attachmentNames: List<String>, locale: Locale): String {
        val name = attachmentNames.firstOrNull { it.isNotBlank() }?.trim()
            ?: return if (firstMessage.attachmentIds.isNotEmpty()) "附件内容" else ""
        val lower = name.lowercase(Locale.ROOT)
        // 继续沿用语音和截屏的默认标题。
        return when {
            lower.endsWith(".m4a") || lower.endsWith(".aac") || lower.contains("voice") -> "语音消息"
            lower.contains("screen") || lower.contains("crop") -> "屏幕选区"
            else -> truncateGraphemes(name, locale)
        }
    }

    fun generateTitle(firstMessage: OutgoingMessage, locale: Locale): String =
        generateTitle(firstMessage, emptyList(), locale)

    private fun truncateGraphemes(text: String, locale: Locale): String {
        val normalized = text.replace(WHITESPACE_REGEX, " ").trim()
        val iterator = BreakIterator.getCharacterInstance(locale)
        iterator.setText(normalized)

        var count = 0
        var boundary = 0
        while (iterator.next() != BreakIterator.DONE) {
            count++
            if (count <= MAX_GRAPHEMES) {
                boundary = iterator.current()
            } else {
                break
            }
        }

        return if (count > MAX_GRAPHEMES) {
            normalized.substring(0, boundary) + "…"
        } else {
            normalized
        }
    }
}
