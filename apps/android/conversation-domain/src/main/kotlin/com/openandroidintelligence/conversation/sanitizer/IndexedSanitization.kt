package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter.SenderRole

internal class IndexedText(
    val text: String,
    val indices: IntArray,
) {
    fun slice(startInclusive: Int, endExclusive: Int): IndexedText =
        if (startInclusive >= endExclusive) {
            IndexedText("", IntArray(0))
        } else {
            IndexedText(
                text = text.substring(startInclusive, endExclusive),
                indices = indices.copyOfRange(startInclusive, endExclusive),
            )
        }

    fun trimmed(): IndexedText {
        var start = 0
        var end = text.length
        while (start < end && text[start].isWhitespace()) start++
        while (end > start && text[end - 1].isWhitespace()) end--
        return if (start == 0 && end == text.length) this else slice(start, end)
    }

    fun trimmedEnd(): IndexedText {
        var end = text.length
        while (end > 0 && text[end - 1].isWhitespace()) end--
        return if (end == text.length) this else slice(0, end)
    }

    fun removeRanges(removedRanges: List<IntRange>): IndexedText {
        if (removedRanges.isEmpty()) return this
        val sorted = removedRanges.sortedBy { it.first }
        val sb = StringBuilder(text.length)
        val kept = IntArray(text.length)
        var keptSize = 0
        var rangeIdx = 0
        var i = 0
        while (i < text.length) {
            while (rangeIdx < sorted.size && i > sorted[rangeIdx].last) {
                rangeIdx++
            }
            if (rangeIdx < sorted.size && i in sorted[rangeIdx]) {
                i = sorted[rangeIdx].last + 1
                continue
            }
            sb.append(text[i])
            kept[keptSize++] = indices[i]
            i++
        }
        return IndexedText(sb.toString(), kept.copyOf(keptSize))
    }

    fun rebasedOffset(rawOffset: Int): Int {
        if (rawOffset <= 0 || indices.isEmpty()) return 0
        var lo = 0
        var hi = indices.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (indices[mid] < rawOffset) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        return lo
    }
}

internal fun sanitizeTextIndexed(text: String, role: SenderRole, streaming: Boolean): IndexedText {
    if (text.isEmpty()) return IndexedText("", IntArray(0))
    val input = IndexedText(text, IntArray(text.length) { it }).trimmed()
    if (input.text.isEmpty()) return input
    var current = peelIndexed(input, role, streaming, inner = false)
    if (current.text.isNotEmpty()) {
        val protected = findProtectedCodeRanges(current.text, streaming)
        val tags = findMidStrictTagRanges(current.text, protected, role)
        if (tags.isNotEmpty()) current = current.removeRanges(tags).trimmed()
    }
    // 仅剥离过外层上下文后才解开输入外壳，保留用户直接输入的标签示例。
    if (current !== input && current.text.isNotEmpty()) {
        unwrapSingleBodyContainerRange(current.text, streaming)?.let { range ->
            val body = current.slice(range.first, range.last + 1).trimmed()
            current = peelIndexed(body, role, streaming, inner = true)
        }
    }
    return if (streaming) trimStreamingSuffix(current) else current.trimmed()
}

private fun trimStreamingSuffix(value: IndexedText): IndexedText {
    var current = value
    if (current.text.isNotEmpty()) {
        val ranges = findProtectedCodeRanges(current.text, streaming = true)
        val visible = trimTrailingPartialTagForStreaming(current.text, ranges)
        if (visible.length != current.text.length) current = current.slice(0, visible.length)
        current = current.trimmedEnd()
    }
    return current.trimmed()
}

private fun peelIndexed(input: IndexedText, role: SenderRole, streaming: Boolean, inner: Boolean): IndexedText {
    var current = input
    repeat(MAX_PEEL_ITERATIONS) {
        if (current.text.isEmpty()) return current
        val ranges = findProtectedCodeRanges(current.text, streaming)
        val stripped = inner || current !== input
        val result = peelBoundary(current, ranges, role, streaming, stripped)
        current = when {
            result != null -> result
            inner -> return current
            else -> {
                val telemetry = findUnambiguousTelemetryLineRanges(current.text, ranges)
                if (telemetry.isEmpty()) return current
                current.removeRanges(telemetry).trimmed()
            }
        }
    }
    return current
}

private fun peelBoundary(
    current: IndexedText, ranges: List<IntRange>, role: SenderRole, streaming: Boolean, stripped: Boolean,
): IndexedText? {
    val text = current.text
    val leading = peelLeadingEnvelope(text, ranges, role, streaming, stripped)
    if (leading != null && leading.length != text.length) return current.slice(text.length - leading.length, text.length).trimmed()
    val trailing = peelTrailingEnvelope(text, ranges, role, streaming, stripped)
    if (trailing != null && trailing.length != text.length) return current.slice(0, trailing.length).trimmed()
    return null
}
