package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter.SanitizedPartsResult
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter.SenderRole

/** 按正文来源组装可展示消息，并把思考和执行步骤映射到展示正文的位置。 */
internal object ContextMessageProjection {
    fun trustedBody(message: TimelineMessage, sender: String): TimelineMessage =
        if (sender == message.sender && message.rawParts == null) message
        else message.copy(sender = sender, rawParts = null)

    fun unverifiedBody(message: TimelineMessage, sender: String): TimelineMessage? {
        val attachments = message.parts.filterIsInstance<MessagePart.Attachment>()
        if (attachments.isEmpty() && !message.hasExecutionSteps && !message.hasReasoningSteps) return null
        return message.copy(
            sender = sender,
            parts = attachments,
            rawParts = null,
            reasoning = message.reasoning.map { it.copy(bodyOffset = 0) },
            timelineSteps = message.timelineSteps.map { it.withBodyOffset(0) },
        )
    }

    fun shouldHideLegacyBody(
        message: TimelineMessage,
        role: SenderRole,
        sanitized: SanitizedPartsResult,
        isLocalSyntheticHint: Boolean,
    ): Boolean {
        if (isLocalSyntheticHint || message.localPlaceholder) return false
        if (message.hasExecutionSteps || message.hasReasoningSteps) return false

        // 保留用户主动清空的编辑，防止旧本地副本把正文恢复回来。
        val explicitEmptyUserEdit = role == SenderRole.USER &&
            !sanitized.hadOriginalText &&
            (sanitized.hadExplicitEmptyTextPart || message.contentRevision != null)
        if (explicitEmptyUserEdit) return false

        return sanitized.parts.all { it is MessagePart.Text && it.value.isBlank() }
    }

    fun legacyBody(
        message: TimelineMessage,
        sender: String,
        sanitized: SanitizedPartsResult,
        reasoning: List<MessageReasoning>,
        timelineSteps: List<ExecutionTimelineStep>,
    ): TimelineMessage {
        val parts = sanitized.parts
        val rawParts = message.rawParts ?: sanitized.rawParts
        if (sender == message.sender && parts == message.parts && rawParts == message.rawParts &&
            reasoning == message.reasoning && timelineSteps == message.timelineSteps
        ) {
            return message
        }
        return message.copy(
            sender = sender,
            parts = parts,
            rawParts = rawParts,
            reasoning = reasoning,
            timelineSteps = timelineSteps,
        )
    }

    fun rebaseExecution(
        message: TimelineMessage,
        targetParts: List<MessagePart>,
        sanitizeDisplayedParts: () -> SanitizedPartsResult,
    ): Pair<List<MessageReasoning>, List<ExecutionTimelineStep>> {
        if (message.reasoning.isEmpty() && message.timelineSteps.isEmpty()) {
            return emptyList<MessageReasoning>() to emptyList()
        }
        val currentCleanLen = message.parts.filterIsInstance<MessagePart.Text>().sumOf { it.value.length }
        val targetCleanLen = targetParts.filterIsInstance<MessagePart.Text>().sumOf { it.value.length }
        // 已净化的正文位置只需要限制在末尾，不能再次套用原文坐标。
        if (message.rawParts != null && targetParts == message.parts) {
            val clampedReasoning = message.reasoning.map { r ->
                if (r.bodyOffset <= targetCleanLen) r else r.copy(bodyOffset = targetCleanLen)
            }
            val clampedSteps = message.timelineSteps.map { step ->
                if (step.bodyOffset <= targetCleanLen) step else step.withBodyOffset(targetCleanLen)
            }
            return clampedReasoning to clampedSteps
        }
        val repass = sanitizeDisplayedParts()
        if (repass.parts == targetParts) {
            return repass.reasoning to repass.timelineSteps
        }
        fun proportional(offset: Int): Int = if (currentCleanLen > 0) {
            ((offset.toLong() * targetCleanLen) / currentCleanLen).toInt().coerceIn(0, targetCleanLen)
        } else {
            0
        }
        return message.reasoning.map { r -> r.copy(bodyOffset = proportional(r.bodyOffset)) } to
            message.timelineSteps.map { step -> step.withBodyOffset(proportional(step.bodyOffset)) }
    }
}
