package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.IdentityHashMap

private val ClosedBlockSeparatorRegex = Regex("[ \\t]*(?:\\r?\\n)[ \\t]*(?:\\r?\\n)")

/** 只属于本次排版的来源信息，不进入消息模型、协议或持久化。 */
internal class MarkdownSourceText(
    val text: String,
    val offsets: IntArray,
    val emptyOffset: Int = offsets.firstOrNull() ?: 0,
) {
    val start: Int get() = offsets.firstOrNull() ?: emptyOffset
    val end: Int get() = offsets.lastOrNull()?.plus(1) ?: emptyOffset

    fun slice(start: Int, end: Int = text.length): MarkdownSourceText = MarkdownSourceText(
        text.substring(start, end), offsets.copyOfRange(start, end),
        offsets.getOrNull(start) ?: this.end,
    )

    fun trim(): MarkdownSourceText {
        val first = text.indexOfFirst { !it.isWhitespace() }.takeIf { it >= 0 } ?: text.length
        val end = text.indexOfLast { !it.isWhitespace() }.plus(1).coerceAtLeast(first)
        return slice(first, end)
    }

    fun trimEnd(): MarkdownSourceText = slice(0, text.indexOfLast { !it.isWhitespace() }.plus(1))

    fun lines(): List<MarkdownSourceText> {
        val lines = ArrayList<MarkdownSourceText>()
        var start = 0
        var index = 0
        while (index < text.length) {
            if (text[index] == '\r' || text[index] == '\n') {
                lines.add(slice(start, index))
                if (text[index] == '\r' && text.getOrNull(index + 1) == '\n') index++
                start = index + 1
            }
            index++
        }
        lines.add(slice(start))
        return lines
    }

    companion object {
        fun original(text: String, offset: Int = 0) =
            MarkdownSourceText(text, IntArray(text.length) { offset + it }, offset)

        fun join(parts: List<MarkdownSourceText>, separator: String = "\n"): MarkdownSourceText {
            if (parts.isEmpty()) return original("")
            val text = parts.joinToString(separator) { it.text }
            val offsets = ArrayList<Int>(text.length)
            parts.forEachIndexed { index, part ->
                if (index > 0) repeat(separator.length) { offsets.add(parts[index - 1].end) }
                part.offsets.forEach(offsets::add)
            }
            return MarkdownSourceText(text, offsets.toIntArray(), parts.first().start)
        }
    }
}

internal data class MarkdownBlockSource(
    val source: MarkdownSourceText,
    val leaves: List<MarkdownSourceText>,
    val closed: Boolean = true,
    val trimsFollowingText: Boolean = false,
)

internal class MarkdownParseTrace {
    val blocks = IdentityHashMap<TimelineBlock, MarkdownBlockSource>()

    fun record(
        block: TimelineBlock,
        source: MarkdownSourceText?,
        leaves: List<MarkdownSourceText> = source?.let(::listOf).orEmpty(),
        closed: Boolean = true,
        trimsFollowingText: Boolean = false,
    ): TimelineBlock {
        if (source != null) blocks[block] = MarkdownBlockSource(source, leaves, closed, trimsFollowingText)
        return block
    }
}

/** 与既有 AST 一起使用的临时来源图；历史调用方仍可直接使用 MarkdownParser.parse。 */
class StreamingMarkdownDocument internal constructor(
    val sourceText: String,
    val blocks: List<TimelineBlock>,
    internal val trace: MarkdownParseTrace,
    internal val closedThroughOffset: Int,
) {
    // 每次排版只定位一次尾部空白，避免前面每一段都复制后面整篇文字。
    internal val trailingSpaceStart = sourceText.indexOfLast { !it.isWhitespace() } + 1
}

/** 解析器可忽略尾部空行，但活跃光标仍需由真正包含显式换行的 Text 布局定位。 */
internal fun streamingInlineSource(
    text: String,
    source: MarkdownSourceText,
    document: StreamingMarkdownDocument?,
    active: Boolean,
): MarkdownSourceText {
    if (!active || document == null || source.text != text || source.end < document.trailingSpaceStart) return source
    val suffix = document.sourceText.substring(source.end.coerceIn(0, document.sourceText.length))
    if (suffix.none { it == '\n' || it == '\r' }) return source
    return MarkdownSourceText(source.text + suffix,
        source.offsets + IntArray(suffix.length) { source.end + it }, source.start)
}

/**
 * 只缓存有顶层分隔空行且语法已经关闭的前置块；尾部列表、表格、段落和未闭合围栏始终重算。
 * 非追加快照自动使缓存失效，不用第二套语法扫描器猜测块类型。
 */
class StreamingMarkdownCache {
    private var previous: StreamingMarkdownDocument? = null
    private var previousNarrative = false

    @Synchronized
    fun parse(text: String, narrative: Boolean = false): StreamingMarkdownDocument {
        val old = previous
        if (old != null && old.sourceText == text && previousNarrative == narrative) return old
        val prefixEnd = reusablePrefixEnd(old, text, narrative)
        val trace = MarkdownParseTrace()
        val prefix = collectReusablePrefix(old, prefixEnd, trace)
        val tail = parseStreamingTail(text, prefixEnd, prefix, narrative, trace)
        val blocks = prefix + tail
        // 已复用的块已经确认过分隔符，只需检查这次实际解析的尾部。
        val closedThrough = computeClosedThroughOffset(text, tail, trace, prefixEnd)
        return StreamingMarkdownDocument(text, blocks, trace, closedThrough).also {
            previous = it
            previousNarrative = narrative
        }
    }

    private fun reusablePrefixEnd(old: StreamingMarkdownDocument?, text: String, narrative: Boolean): Int =
        old?.closedThroughOffset?.takeIf {
            previousNarrative == narrative && it > 0 && text.regionMatches(0, old.sourceText, 0, it)
        } ?: 0

    private fun collectReusablePrefix(
        old: StreamingMarkdownDocument?,
        prefixEnd: Int,
        trace: MarkdownParseTrace,
    ): List<TimelineBlock> {
        if (prefixEnd <= 0 || old == null) return emptyList()
        val prefix = old.blocks.takeWhile { (old.trace.blocks[it]?.source?.end ?: Int.MAX_VALUE) <= prefixEnd }
        prefix.forEach { copyTrace(it, old.trace, trace) }
        return prefix
    }

    private fun parseStreamingTail(
        text: String,
        prefixEnd: Int,
        prefix: List<TimelineBlock>,
        narrative: Boolean,
        trace: MarkdownParseTrace,
    ): List<TimelineBlock> {
        // 仅当紧邻尾段的前置块在来源路径中显式对后续原文执行过 trim（如 XML <think>/<tool_call>）时沿用，避免围栏工具块抹掉缩进。
        val suffix = MarkdownSourceText.original(text.substring(prefixEnd), prefixEnd)
        val trimsTail = prefix.lastOrNull()?.let { trace.blocks[it]?.trimsFollowingText } == true
        val tailSource = if (trimsTail) suffix.trim() else suffix
        if (tailSource.text.isEmpty() && prefix.isNotEmpty()) return emptyList()
        return MarkdownParser.parseTraced(tailSource.text, trace, tailSource.start, narrative, allowEmpty = prefix.isNotEmpty())
    }

    private fun computeClosedThroughOffset(
        text: String,
        blocks: List<TimelineBlock>,
        trace: MarkdownParseTrace,
        initialOffset: Int,
    ): Int {
        var closedThrough = initialOffset
        for (block in blocks) {
            // 分隔线是共享 data object，没有唯一的实例位置，因此不跨它缓存。
            if (block is TimelineBlock.ThematicBreak) break
            val source = trace.blocks[block] ?: break
            if (!source.closed) break
            // 在原文中匹配，避免长文的每个段落都复制后续全部正文。
            val separator = ClosedBlockSeparatorRegex.matchAt(text, source.source.end.coerceAtMost(text.length))
            if (separator != null) closedThrough = separator.range.last + 1
        }
        return closedThrough
    }

    private fun copyTrace(block: TimelineBlock, from: MarkdownParseTrace, to: MarkdownParseTrace) {
        from.blocks[block]?.let { to.blocks[block] = it }
        when (block) {
            is TimelineBlock.Blockquote -> block.blocks.forEach { copyTrace(it, from, to) }
            is TimelineBlock.DetailsBlock -> block.blocks.forEach { copyTrace(it, from, to) }
            else -> Unit
        }
    }
}

@Composable
fun rememberStreamingMarkdownDocument(sourceText: String, narrative: Boolean = false): StreamingMarkdownDocument =
    rememberParsedPresentation(sourceText, null, narrative).document

/** 让渐显与触觉使用这次实际排版的原文范围，即使帧时钟已经算到了下一批。 */
internal data class ParsedPresentation(val document: StreamingMarkdownDocument, val frame: StreamingPresentationFrame?)

@Composable
internal fun rememberParsedPresentation(
    sourceText: String, frame: StreamingPresentationFrame?, narrative: Boolean = false,
): ParsedPresentation {
    val cache = remember(narrative) { StreamingMarkdownCache() }
    if (sourceText.length <= 256) {
        return ParsedPresentation(remember(sourceText, cache) { cache.parse(sourceText, narrative) }, frame)
    }
    var parsed by remember(cache) { mutableStateOf(ParsedPresentation(cache.parse(sourceText, narrative), frame)) }
    val latest by rememberUpdatedState(sourceText to frame)
    LaunchedEffect(cache) {
        // 先用完正在解析的有效前缀，再读最新进度。持续追加不能反复取消已经完成的排版。
        snapshotFlow { latest }.collect { (text, batch) ->
            if (parsed.document.sourceText != text) {
                val document = withContext(Dispatchers.Default) { cache.parse(text, narrative) }
                if (latest.first.startsWith(text)) parsed = ParsedPresentation(document, batch)
            }
        }
    }
    return when {
        parsed.document.sourceText == sourceText -> ParsedPresentation(parsed.document, frame)
        sourceText.startsWith(parsed.document.sourceText) -> parsed
        // 撤回或权威修订不能在后台排版期间短暂露出旧内容。
        else -> ParsedPresentation(remember(sourceText, cache) { cache.parse(sourceText, narrative) }, frame)
    }
}
