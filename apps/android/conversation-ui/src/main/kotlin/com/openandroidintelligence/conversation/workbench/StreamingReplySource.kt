package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry

/** 完整接收事实的最终回答起点；只在事实文本变化时复用原解析器及来源图计算。 */
internal class StreamingReplySource {
    private val cache = StreamingMarkdownCache()
    private var receivedText: String? = null
    private var start = 0

    fun start(text: String): Int {
        if (text == receivedText) return start
        receivedText = text
        start = if (!mayContainExecutionMarkup(text)) 0 else {
            val document = cache.parse(text)
            val lastExecution = document.blocks.indexOfLast { block ->
                when (block) {
                    is TimelineBlock.ThoughtBlock -> block.visibleThought() != null
                    is TimelineBlock.ToolCallBlock -> true
                    else -> false
                }
            }
            if (lastExecution < 0) 0 else {
                var offset = document.trace.blocks[document.blocks[lastExecution]]?.source?.end ?: text.length
                while (offset < text.length && text[offset].isWhitespace()) offset++
                offset
            }
        }
        return start
    }

    fun start(entry: TimelineEntry): Int {
        if (entry.explicitWholeBodyAnswer()) return 0
        val reasoningEnd = entry.reasoning.filter { TimelineBlock.ThoughtBlock(it.text, it.complete).visibleThought() != null }
            .maxOfOrNull { it.bodyOffset }?.coerceIn(0, entry.text.length) ?: 0
        val stepEnd = entry.timelineSteps.asSequence().filter { step ->
            step !is ExecutionTimelineStep.ThinkingStep || TimelineBlock.ThoughtBlock(step.text, step.complete).visibleThought() != null
        }.maxOfOrNull { it.bodyOffset }?.coerceIn(0, entry.text.length) ?: 0
        return maxOf(start(entry.text), reasoningEnd, stepEnd)
    }
}

internal fun TimelineEntry.hasConfirmedReplyTerminal(
    entries: List<TimelineEntry>, generation: GenerationState?, owner: TimelineReplyIdentity?,
): Boolean {
    if (executionGenerationState?.isTerminal() == true) return true
    if (generationId != null && entries.any {
            it.generationId == generationId && it.executionGenerationState?.isTerminal() == true
        }
    ) return true
    // 全局终态只结束此前确实观察到的同一份正在生成的正文。
    return generation?.isTerminal() == true && owner?.let { it.matchesMessage(this) || it.isUpgrade(this) } == true
}

/** 当前窗口见证实时轮次结束时显示全文，历史归档和恢复继续沿用原有续读位置。 */
internal fun StreamingPresentationState.finishLiveReply(
    advance: StreamingRevealAdvance, confirmedTerminal: Boolean, metadata: StreamPresentationMetadata, returning: Boolean,
): StreamingRevealAdvance = if (confirmedTerminal && !returning &&
    metadata.resumeOffset == null && metadata.origin == StreamPresentationOrigin.LIVE
) finish() else advance
