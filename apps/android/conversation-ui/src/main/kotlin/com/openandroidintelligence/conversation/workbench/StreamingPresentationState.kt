package com.openandroidintelligence.conversation.workbench

import android.icu.text.BreakIterator
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import java.util.Locale
import kotlin.math.exp

/** 一次实际可见的正文推进；触觉资格只来自实时新增字素。 */
data class StreamingRevealAdvance(
    val startOffset: Int,
    val endOffset: Int,
    val hapticEligible: Boolean = false,
    val corrected: Boolean = false,
    val advancedGraphemes: Int = 0,
    val liveSourceRanges: List<IntRange> = emptyList(),
) {
    val changed: Boolean get() = corrected || endOffset > startOffset
}

/**
 * 单条活跃正文的临时呈现状态。全文只保留接收方交入的一个引用，缓冲和可见内容按偏移派生。
 * 调用方拥有帧时钟与页面生命周期；这里不启动协程、计时器或触觉任务。
 */
class StreamingPresentationState(initialText: String = "", initialRevision: Long = -1L) {
    var receivedText: String = initialText
        private set
    var revealOffset: Int = initialText.length
        private set
    val displayedText: String get() = receivedText.substring(0, revealOffset)
    val pendingBuffer: String get() = receivedText.substring(revealOffset)
    val isPresenting: Boolean get() = enrolled && (streaming || revealOffset < receivedText.length)
    val needsFrame: Boolean get() = enrolled && revealOffset < safeEnd()

    private var revision = initialRevision
    private var enrolled = false
    private var streaming = false
    private var lastFrameNanos: Long? = null
    private var terminal = false
    private val catchUp = ReplyCatchUp()
    private var previousLiveEnd = 0
    private var receivedLiveText = false
    private val boundaries = mutableListOf(0)
    private val sources = ArrayDeque<SourceRange>()
    private data class SourceRange(val start: Int, var end: Int, val live: Boolean)

    init { rebuildBoundaries(0) }

    /** 宿主首个正式版本尚未接收。先解除占位修订的限制，由下一次更新实际采用新版本。 */
    internal fun beginHostRevision() { revision = -1L }

    /** 拆出的正式终答只继承同一前台回复的来源，已读位置按分拆后的正文单独计算。 */
    internal fun inheritLiveSource(previous: StreamingPresentationState) {
        receivedLiveText = previous.receivedLiveText
    }

    /** 其他窗口已经展示的前缀直接沿用，跳过的字素没有触觉资格。 */
    internal fun moveToReadOffset(offset: Int): StreamingRevealAdvance {
        val end = boundaries[boundaryFloor(offset.coerceIn(0, safeEnd()))]
        val previous = revealOffset
        if (end <= previous) return StreamingRevealAdvance(previous, previous)
        revealOffset = end
        discardConsumedSources()
        return StreamingRevealAdvance(previous, end, corrected = true)
    }

    /** 宿主已结束本轮，剩余正文立即显示，不为积压的旧字补震。 */
    internal fun finishLiveReply(
        advance: StreamingRevealAdvance, confirmedTerminal: Boolean, returning: Boolean,
    ): StreamingRevealAdvance {
        // 正式快照也可能带本窗口刚绘制的阅读位置。只认本条正文在本窗口实际接收过的实时后缀。
        if (!confirmedTerminal || returning || streaming || !receivedLiveText) return advance
        terminal = true
        return moveToReadOffset(receivedText.length).copy(corrected = true)
    }

    fun update(
        text: String,
        revision: Long,
        origin: StreamPresentationOrigin,
        streaming: Boolean,
        nowNanos: Long,
        revealFromOffset: Int = 0,
        snapshotTextLength: Int = 0,
        resume: Boolean = false,
    ): StreamingRevealAdvance {
        val unchanged = StreamingRevealAdvance(revealOffset, revealOffset)
        // 旧事件可能没有内容修订号（统一为 0）；同修订的合法前缀追加仍须接收，
        // 但同修订的非前缀改写不能覆盖已展示内容。
        if (!acceptsRevision(text, revision)) return unchanged
        val oldText = receivedText
        val oldOffset = revealOffset
        val newerRevision = revision > this.revision
        this.revision = revision
        // 已确认终态之后迟到的 STREAMING 只能补正文，不能复活光标和无限排空时钟。
        this.streaming = streaming && !terminal
        if (!streaming && enrolled) terminal = true
        if (text == oldText) return unchanged
        val append = text.startsWith(oldText)
        receivedText = text
        if (!append) return correctText(oldOffset, nowNanos)
        val restart = boundaries.getOrElse((boundaries.size - 2).coerceAtLeast(0)) { 0 }
        rebuildBoundaries(restart)
        // 合并帧中的实时后缀仍按原始来源判断触觉，已读部分只作为起点。
        val startRecovery = resume && !enrolled
        val restoredEnd = restoredBoundary(origin, newerRevision, snapshotTextLength, oldText.length, revealFromOffset, startRecovery)
        recordArrival(nowNanos, oldText.length, restoredEnd, origin, startRecovery)
        if (restoredEnd > 0) {
            return receiveRestoredText(origin, restoredEnd, revealFromOffset, nowNanos, startRecovery,
                isRetiredUpdate(streaming, oldText.length))
        }
        return advanceAppend(origin, oldText.length, oldOffset, revealFromOffset, nowNanos)
    }

    private fun recordArrival(now: Long, previousLength: Int, restoredEnd: Int, origin: StreamPresentationOrigin, resuming: Boolean) {
        // 首次续读可能合并历史前缀与实时结尾，不能当作本窗口正在接收的正文。
        if (!resuming && origin == StreamPresentationOrigin.LIVE && restoredEnd < receivedText.length) receivedLiveText = true
        // 已追上时，新一批从到达时间开始，避免把等待网络的时间算进播放。
        if (revealOffset == previousLength) lastFrameNanos = now
        catchUp.received(now, streaming && restoredEnd == 0)
        // 下一批已到时，上一批实时正文最迟在下一帧显示完。历史补文仍沿用续读节奏。
        val liveAppend = streaming && origin == StreamPresentationOrigin.LIVE && restoredEnd == 0
        previousLiveEnd = if (liveAppend && sources.firstOrNull()?.live == true) boundaries[boundaryFloor(previousLength)] else 0
    }

    private fun isRetiredUpdate(live: Boolean, previousLength: Int) = terminal && live && previousLength == revealOffset

    private fun correctText(oldOffset: Int, now: Long): StreamingRevealAdvance {
        revealOffset = receivedText.length
        enrolled = false
        sources.clear()
        rebuildBoundaries(0)
        lastFrameNanos = now
        return StreamingRevealAdvance(oldOffset, revealOffset, corrected = true)
    }

    private fun receiveRestoredText(
        origin: StreamPresentationOrigin, end: Int, start: Int, now: Long, resume: Boolean, retired: Boolean,
    ): StreamingRevealAdvance {
        if (resume) {
            enrolled = true
            if (!streaming) terminal = true
        }
        if (!enrolled || retired && !resume) return restorePrefix(origin, end, revealOffset, now)
        return bufferRecovery(end, revealOffset, start)
    }

    private fun acceptsRevision(text: String, revision: Long): Boolean =
        revision > this.revision || (revision == this.revision && text.startsWith(receivedText))

    private fun restoredBoundary(
        origin: StreamPresentationOrigin, newerRevision: Boolean, snapshotTextLength: Int, previousLength: Int, revealFromOffset: Int,
        startRecovery: Boolean,
    ): Int {
        val text = receivedText
        return when {
            origin == StreamPresentationOrigin.SNAPSHOT && (!enrolled || newerRevision) -> text.length
            // 合并后的 LIVE 也能带来本帧首次收到的历史补文。同文回执及已收范围保留原有进度。
            origin == StreamPresentationOrigin.LIVE && snapshotTextLength > previousLength && snapshotTextLength <= text.length -> {
                val offset = maxOf(snapshotTextLength, revealFromOffset.coerceAtMost(text.length))
                val index = boundaryFloor(offset)
                // 续接历史尾字的组合符或连接符随完整字素静默上屏。
                if (boundaries[index] == offset) offset else boundaries[index + 1]
            }
            startRecovery -> text.length
            else -> 0
        }
    }

    /** 同条消息补回的是未读后缀，旧触觉资格不能随快照延后重播。 */
    private fun bufferRecovery(
        restoredEnd: Int, oldOffset: Int, revealFromOffset: Int,
    ): StreamingRevealAdvance {
        val floor = revealFromOffset.coerceIn(0, safeEnd())
        revealOffset = maxOf(oldOffset, floor)
        sources.clear()
        if (restoredEnd < receivedText.length) appendSource(restoredEnd, receivedText.length, live = true)
        return StreamingRevealAdvance(revealOffset, revealOffset, corrected = true)
    }

    private fun restorePrefix(
        origin: StreamPresentationOrigin, restoredEnd: Int, oldOffset: Int, nowNanos: Long,
    ): StreamingRevealAdvance {
        val text = receivedText
        revealOffset = if (origin == StreamPresentationOrigin.SNAPSHOT) restoredEnd
            else minOf(restoredEnd, safeEnd()).coerceAtLeast(oldOffset)
        sources.clear()
        lastFrameNanos = nowNanos
        if (restoredEnd < text.length) {
            enrolled = true
            appendSource(restoredEnd, text.length, live = true)
            if (!streaming) terminal = true
        }
        return StreamingRevealAdvance(oldOffset, revealOffset, corrected = true)
    }

    private fun advanceAppend(
        origin: StreamPresentationOrigin, previousLength: Int, oldOffset: Int, revealFromOffset: Int, nowNanos: Long,
    ): StreamingRevealAdvance {
        val firstLive = !enrolled
        enrolled = true
        appendSource(previousLength, receivedText.length, origin == StreamPresentationOrigin.LIVE)
        // 完整事实已经确认属于过程区的前缀不参与正文吐字、追赶速度或触觉。
        val revealFloor = revealFromOffset.coerceIn(0, safeEnd())
        val skippedPrefix = revealFloor > revealOffset
        if (skippedPrefix) {
            revealOffset = revealFloor
            discardConsumedSources()
        }
        val extensionEnd = extendGrapheme(oldOffset, skippedPrefix)
        if (firstLive || skippedPrefix) {
            lastFrameNanos = nowNanos
            if (!streaming) terminal = true
            val next = boundaries.firstOrNull { it > revealOffset && it <= safeEnd() }
            if (next != null) return revealTo(next, extensionEnd)
        }
        return if (skippedPrefix) StreamingRevealAdvance(revealOffset, revealOffset, corrected = true)
        else StreamingRevealAdvance(oldOffset, revealOffset)
    }

    private fun extendGrapheme(oldOffset: Int, skippedPrefix: Boolean): Int {
        // 新分块可能续接已经显示的末字素：原位补齐，不把组合符或 ZWJ 当成新打字。
        var extensionEnd = maxOf(oldOffset, revealOffset)
        if (!skippedPrefix && oldOffset > 0 && boundaries.binarySearch(oldOffset) < 0) {
            extensionEnd = boundaries.firstOrNull { it > oldOffset && it <= safeEnd() } ?: oldOffset
            revealOffset = extensionEnd
            discardConsumedSources()
        }
        return extensionEnd
    }

    fun advance(nowNanos: Long): StreamingRevealAdvance {
        val oldOffset = revealOffset
        val previous = lastFrameNanos
        if (!enrolled || previous == null) return StreamingRevealAdvance(oldOffset, oldOffset)
        if (nowNanos <= previous) return StreamingRevealAdvance(oldOffset, oldOffset)
        lastFrameNanos = nowNanos
        val safeEnd = safeEnd()
        val startIndex = boundaryFloor(oldOffset)
        val remaining = boundaryFloor(safeEnd) - startIndex
        if (remaining <= 0) return StreamingRevealAdvance(oldOffset, oldOffset)
        val count = catchUp.next(remaining, previous, nowNanos)
        return revealTo(maxOf(boundaries[startIndex + count], previousLiveEnd), oldOffset)
    }

    private fun revealTo(end: Int, start: Int): StreamingRevealAdvance {
        val liveRanges = sources.filter { it.live && it.end > start && it.start < end }
            .map { maxOf(start, it.start) until minOf(end, it.end) }
        val startSearch = boundaries.binarySearch(start)
        val completeStart = if (startSearch >= 0) startSearch else -startSearch - 1
        // 续接已可见的末字素只补齐绘制范围，不能计作一个新的打字事件。
        val count = (boundaryFloor(end) - completeStart).coerceAtLeast(0)
        revealOffset = end
        discardConsumedSources()
        return StreamingRevealAdvance(start, end, liveRanges.isNotEmpty() && count > 0,
            advancedGraphemes = count, liveSourceRanges = liveRanges)
    }

    private fun boundaryFloor(offset: Int): Int {
        val found = boundaries.binarySearch(offset)
        return if (found >= 0) found else (-found - 2).coerceAtLeast(0)
    }

    private fun appendSource(start: Int, end: Int, live: Boolean) {
        val last = sources.lastOrNull()
        if (last != null && last.live == live && last.end == start) last.end = end
        else sources.addLast(SourceRange(start, end, live))
    }

    private fun discardConsumedSources() {
        while (sources.firstOrNull()?.end?.let { it <= revealOffset } == true) sources.removeFirst()
    }

    private fun safeEnd(): Int {
        if (!streaming || receivedText.isEmpty()) return receivedText.length
        var end = receivedText.length
        if (receivedText.last().isHighSurrogate()) end--
        // 已知未闭合的连接符留到下一次接收；正常末字素无需预等待。
        if (end > 0 && receivedText[end - 1] == '\u200D') {
            end = boundaries.lastOrNull { it < end } ?: 0
        }
        return end
    }

    private fun rebuildBoundaries(start: Int) {
        while (boundaries.lastOrNull()?.let { it >= start } == true) boundaries.removeAt(boundaries.lastIndex)
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(receivedText.substring(start))
        var boundary = iterator.first()
        while (boundary != BreakIterator.DONE) {
            boundaries += start + boundary
            boundary = iterator.next()
        }
    }
}

/** 对已显示字素采样；不保存待补的振动事件，停顿后也不会集中补震。 */
class StreamingHapticThrottle {
    private var lastTriggerNanos: Long? = null
    private var lastAdvanceNanos: Long? = null
    private var recentRate = 0.0

    fun shouldTrigger(nowNanos: Long, advancedGraphemes: Int, eligible: Boolean = true): Boolean {
        if (!eligible || advancedGraphemes <= 0) return false
        lastAdvanceNanos?.let { previous ->
            val seconds = (nowNanos - previous).coerceAtLeast(1L) / 1_000_000_000.0
            recentRate += (advancedGraphemes / seconds - recentRate) * (1.0 - exp(-seconds / 0.12))
        }
        lastAdvanceNanos = nowNanos
        val interval = (100_000_000.0 + 50_000_000.0 * recentRate / (recentRate + 80.0)).toLong()
        if (lastTriggerNanos?.let { nowNanos - it < interval } == true) return false
        lastTriggerNanos = nowNanos
        return true
    }

    fun reset() {
        lastTriggerNanos = null
        lastAdvanceNanos = null
        recentRate = 0.0
    }
}
