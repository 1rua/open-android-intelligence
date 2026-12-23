package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

/** 同一轮、同一消息仅正文或在途思考追加。工具、身份、顺序、阶段和可见性都必须保持不变。 */
fun TimelineMessage.isCumulativeTextPrefixOf(newer: TimelineMessage): Boolean {
    val previousRevision = contentRevision ?: return false
    val currentRevision = newer.contentRevision ?: return false
    if (currentRevision <= previousRevision || !isLiveReply() || !newer.isLiveReply()) return false
    if (!allowsBodyGrowth(newer) || !allowsThoughtGrowth(newer)) return false
    return copy(parts = newer.parts, reasoning = newer.reasoning, timelineSteps = newer.timelineSteps,
        contentRevision = currentRevision) == newer
}

private fun TimelineMessage.allowsBodyGrowth(newer: TimelineMessage): Boolean {
    if (parts.isEmpty()) return newer.parts.isEmpty() && hasReasoningSteps
    val before = parts.singleOrNull() as? MessagePart.Text ?: return false
    val after = newer.parts.singleOrNull() as? MessagePart.Text ?: return false
    return after.value.startsWith(before.value) && (before.value.isNotEmpty() || hasReasoningSteps)
}

private fun TimelineMessage.allowsThoughtGrowth(newer: TimelineMessage): Boolean {
    if (reasoning.size != newer.reasoning.size || timelineSteps.size != newer.timelineSteps.size) return false
    if (!reasoning.indices.all { reasoning[it].continuesAs(newer.reasoning[it]) }) return false
    return timelineSteps.indices.all { index ->
        val before = timelineSteps[index]
        val after = newer.timelineSteps[index]
        before == after || (before is ExecutionTimelineStep.ThinkingStep && after is ExecutionTimelineStep.ThinkingStep &&
            !before.complete && after.text.startsWith(before.text) && before.copy(text = after.text) == after)
    }
}

private fun MessageReasoning.continuesAs(next: MessageReasoning) =
    this == next || (!complete && next.text.startsWith(text) && copy(text = next.text) == next)

private fun TimelineMessage.isLiveReply(): Boolean =
    state == "STREAMING" && sender == "assistant" && conversationId != null && !generationId.isNullOrBlank() &&
        failure == null && !endsExecutionSegment && hasVerifiedTextBody()

private fun TimelineMessage.hasVerifiedTextBody(): Boolean =
    bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && !hasUnverifiedBody && !hasHiddenBodyBlocks && rawParts == null &&
        !ContextInjectionFilter.isNonConversationalMessage(sender, isMeta, visibility, messageType)

/** 撤回、工具边界、附件和历史快照均独立提交。 */
internal fun VerifiedConversationEvent.TimelineUpsert.canBatchReply(): Boolean =
    presentationOrigin == StreamPresentationOrigin.LIVE && projectionRetractions.isEmpty() &&
        revision == message.contentRevision && message.isLiveReply() &&
        (message.parts.singleOrNull() is MessagePart.Text || message.parts.isEmpty() && message.hasReasoningSteps)
