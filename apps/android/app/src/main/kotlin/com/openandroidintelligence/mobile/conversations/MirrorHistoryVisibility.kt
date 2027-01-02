package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.LocalSendAtom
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

internal data class ContentRevision(
    val revision: Long,
    val tombstoned: Boolean,
    val deletedAttachmentIds: List<String> = emptyList(),
    val snapshotDeleted: Boolean = false,
) {
    fun suppresses(incoming: Long): Boolean = incoming < revision || incoming == revision && tombstoned
}

internal fun retainedSnapshotRow(
    row: TimelineMessage, previous: TimelineMessage?, content: ContentRevision, atom: LocalSendAtom?, verifiesOldBody: Boolean,
): TimelineMessage? {
    val revision = row.contentRevision
    if (revision == null) return previous?.takeIf(::isVersionedSnapshotBody)?.addingOlderTimelineEvidence(row)
    if (verifiesOldBody || !content.suppresses(revision)) return null
    if (previous != null) return previous.addingConfirmedQuestionAnswers(row)
    return atom?.let { row.copy(parts = it.parts, rawParts = null, bodyOrigin = it.bodyOrigin,
        contentRevision = it.contentRevision) } ?: row
}

private fun isVersionedSnapshotBody(row: TimelineMessage): Boolean =
    row.bodyOrigin != MessageBodyOrigin.UNVERIFIED && (row.contentRevision ?: -1L) >= 0L && row.state != "STREAMING"
