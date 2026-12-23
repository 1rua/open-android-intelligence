package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage

/** 正文与工具进入界面的来源；缓存恢复时不保留这份临时信息。 */
data class StreamPresentationMetadata(
    val origin: StreamPresentationOrigin,
    val revision: Long,
    /** 以归一化工具 ID 记录首次来源，后续续片只更新工具内容。 */
    val toolOrigins: Map<String, StreamPresentationOrigin> = emptyMap(),
    /** 仍与历史快照相同的正文前缀，以 UTF-16 单元计。合并实时帧时该部分直接显示。 */
    val snapshotTextLength: Int = 0,
    /** 只在本机重新展示时使用，首帧直接保留上次已读的部分。 */
    val resumeOffset: Int? = null,
)

internal class MessageStreamPresentation(
    val metadata: StreamPresentationMetadata,
    /** 同一消息收到过实时更新，即使首屏按快照样式展示。 */
    val receivedLiveUpdate: Boolean,
)

internal fun updatedMessageStreamPresentation(
    message: TimelineMessage,
    revision: Long,
    displayOrigin: StreamPresentationOrigin,
    source: StreamPresentationOrigin,
    previousMessage: TimelineMessage?,
    previous: MessageStreamPresentation?,
): MessageStreamPresentation {
    val metadata = previous?.metadata
    val textOrigin = streamTextOrigin(message, revision, displayOrigin, previousMessage, metadata)
    return MessageStreamPresentation(
        metadata = StreamPresentationMetadata(
            textOrigin, revision, streamToolOrigins(message, previousMessage, displayOrigin, metadata),
            snapshotTextLength(message, previousMessage, textOrigin, metadata),
        ),
        receivedLiveUpdate = source == StreamPresentationOrigin.LIVE || previous?.receivedLiveUpdate == true,
    )
}

private fun streamTextOrigin(
    message: TimelineMessage,
    revision: Long,
    origin: StreamPresentationOrigin,
    previousMessage: TimelineMessage?,
    previous: StreamPresentationMetadata?,
): StreamPresentationOrigin {
    // 同修订、同正文的历史确认保留实时展示来源。
    val preservesLive = origin == StreamPresentationOrigin.SNAPSHOT && previous?.origin == StreamPresentationOrigin.LIVE &&
        previous.revision == revision && previousMessage?.let { messageTextOf(it) == messageTextOf(message) } == true
    return if (preservesLive) StreamPresentationOrigin.LIVE else origin
}

private fun streamToolOrigins(
    message: TimelineMessage,
    previousMessage: TimelineMessage?,
    origin: StreamPresentationOrigin,
    previous: StreamPresentationMetadata?,
): Map<String, StreamPresentationOrigin> {
    val previousToolOrigins = previous?.toolOrigins.orEmpty()
    val cachedMessage = previousMessage?.takeIf { previous == null && it.hasExecutionSteps }
    if (cachedMessage == null && !message.hasExecutionSteps) return previousToolOrigins
    return buildMap {
        putAll(previousToolOrigins)
        cachedMessage?.let { rememberTools(it, StreamPresentationOrigin.SNAPSHOT) }
        rememberTools(message, origin)
    }
}

private fun MutableMap<String, StreamPresentationOrigin>.rememberTools(
    row: TimelineMessage,
    origin: StreamPresentationOrigin,
) {
    row.executionSteps.forEach { step ->
        if (step.toolName.isNotBlank()) putIfAbsent(workbenchCanonicalStepId(step.stepId), origin)
    }
    row.timelineSteps.forEach { step ->
        if (step is ExecutionTimelineStep.ToolCallStep && step.step.toolName.isNotBlank()) {
            putIfAbsent(workbenchCanonicalStepId(step.stepId), origin)
        }
    }
}

private fun snapshotTextLength(
    message: TimelineMessage,
    previousMessage: TimelineMessage?,
    origin: StreamPresentationOrigin,
    previous: StreamPresentationMetadata?,
): Int {
    if (origin == StreamPresentationOrigin.SNAPSHOT) return messageTextOf(message).length
    if (previous?.snapshotTextLength == 0 || previousMessage == null) return 0
    val previousText = messageTextOf(previousMessage)
    val newText = messageTextOf(message)
    val prefixLength = previous?.snapshotTextLength ?: previousText.length
    val limit = minOf(prefixLength, previousText.length, newText.length)
    var end = 0
    while (end < limit && previousText[end] == newText[end]) end++
    return end
}
