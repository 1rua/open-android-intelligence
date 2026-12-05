package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

internal fun isAssistantSender(sender: String?): Boolean =
    ContextInjectionFilter.classifySender(sender) == ContextInjectionFilter.SenderRole.ASSISTANT

/** 标记为不完整的行中，较新的附件修订不能替代正文通过校验时的修订。 */
internal fun retractionVisibilityRevision(row: TimelineMessage?, recordedRevision: Long): Long = when {
    row == null -> recordedRevision
    row.hasUnverifiedBody || row.bodyOrigin == MessageBodyOrigin.UNVERIFIED -> row.bodyVisibilityRevision
    else -> maxOf(recordedRevision, row.bodyVisibilityRevision)
}

internal fun incompleteAssistantBody(row: TimelineMessage): Boolean = row.hasUnverifiedBody &&
    !row.isDeleted && row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && isAssistantSender(row.sender)

/** 仅沿用已核对会话身份且曾经通过可见性校验的正文。 */
internal fun TimelineMessage.codexArchiveBaseline(conversationId: String): TimelineMessage? {
    if (this.conversationId?.value != conversationId || bodyOrigin != MessageBodyOrigin.REMOTE_VISIBLE || isDeleted) return null
    return ContextInjectionFilter.projectMessage(this)
}
