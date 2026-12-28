package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.state.SavedMessageGeneration
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent

internal fun mergeMirrorSendAtom(existing: LocalSendAtom, incoming: LocalSendAtom): LocalSendAtom {
    val messageId = confirmedMessageId(existing, incoming)
    val content = preferMirrorSendContent(existing, incoming)
    val status = preferMirrorSendStatus(existing, incoming)
    val contentRevision = mirrorSendContentRevision(existing, incoming, content)
    val tombstone = listOfNotNull(existing.tombstoneRevision, incoming.tombstoneRevision).maxOrNull()
        ?.takeIf { it >= contentRevision }
    val snapshotDeleted = existing.snapshotDeleted || incoming.snapshotDeleted
    val submission = if (existing.submissionState == LocalSubmissionState.ACCEPTED) existing.submissionState
        else incoming.submissionState
    val deleted = snapshotDeleted || tombstone != null
    return incoming.copy(
        messageId = messageId,
        batchId = incoming.batchId ?: existing.batchId,
        timestamp = existing.timestamp.takeIf { it > 0L } ?: incoming.timestamp,
        parts = if (deleted) emptyList() else mirrorSendParts(existing, content),
        command = content.command.takeUnless { deleted },
        bodyOrigin = content.bodyOrigin,
        generationId = incoming.generationId ?: existing.generationId,
        sentAfterSequence = existing.sentAfterSequence ?: incoming.sentAfterSequence,
        contentRevision = contentRevision,
        tombstoneRevision = tombstone,
        snapshotDeleted = snapshotDeleted,
        status = status.status,
        statusRevision = status.statusRevision,
        errorCode = status.errorCode,
        submissionState = submission,
        failure = if (deleted) null else mirrorSendFailure(existing, incoming, status, submission),
        submissionErrorCode = mirrorSubmissionErrorCode(incoming, submission),
        confirmedNotDelivered = submission.retainUnsentEvidence(incoming.confirmedNotDelivered),
    )
}

/** 未派发证据只属于当前失败的尝试，受理或再次派发后不得恢复旧的重发许可。 */
internal fun LocalSubmissionState.retainUnsentEvidence(confirmed: Boolean): Boolean =
    this == LocalSubmissionState.FAILED && confirmed

private fun confirmedMessageId(existing: LocalSendAtom, incoming: LocalSendAtom): String? {
    val steering = existing.delivery == MessageDeliveryMode.STEER && incoming.delivery == MessageDeliveryMode.STEER
    val wasConfirmed = existing.hasConfirmedIdentity(steering)
    val isConfirmed = incoming.hasConfirmedIdentity(steering)
    check(!wasConfirmed || !isConfirmed || existing.messageId == incoming.messageId) { "MESSAGE_ID_CONFLICT" }
    // 明确客户端占位可以升级，迟到的占位回写保留已取得的原生身份。
    return if (wasConfirmed && !isConfirmed) existing.messageId else incoming.messageId ?: existing.messageId
}

private fun LocalSendAtom.hasConfirmedIdentity(steering: Boolean): Boolean {
    val id = messageId ?: return false
    if (id == clientMessageId.value) return false
    return !steering || !LocalSendAtom.isLegacySyntheticSteerId(id, clientMessageId)
}

private fun preferMirrorSendContent(existing: LocalSendAtom, incoming: LocalSendAtom): LocalSendAtom = when {
    incoming.bodyOrigin == MessageBodyOrigin.UNVERIFIED -> existing
    existing.bodyOrigin == MessageBodyOrigin.UNVERIFIED -> incoming
    existing.contentRevision >= 0L && existing.contentRevision >= incoming.contentRevision -> existing
    else -> incoming
}

private fun mirrorSendContentRevision(existing: LocalSendAtom, incoming: LocalSendAtom, content: LocalSendAtom): Long =
    if (existing.bodyOrigin == MessageBodyOrigin.UNVERIFIED && content == incoming) incoming.contentRevision
    else maxOf(existing.contentRevision, incoming.contentRevision)

private fun mirrorSendParts(existing: LocalSendAtom, content: LocalSendAtom) =
    if (content.contentRevision >= 0L || content.bodyOrigin != existing.bodyOrigin) content.parts
    else content.parts.ifEmpty { existing.parts }

private fun mirrorSendFailure(
    existing: LocalSendAtom, incoming: LocalSendAtom, status: LocalSendAtom, submission: LocalSubmissionState,
): ConversationFailure? {
    if (status.status != AgentMessageStatus.FAILED) return incoming.failure.takeIf { submission == LocalSubmissionState.FAILED }
    if (existing.statusRevision == incoming.statusRevision && incoming.status == AgentMessageStatus.FAILED) {
        return preserveFailure(incoming.failure, status.failure)
    }
    return status.failure
}

/** 空结果会消费旧的未发送许可，只有明确保留该证据的未知结果可继续使用。 */
private fun mirrorSubmissionErrorCode(incoming: LocalSendAtom, submission: LocalSubmissionState): String? =
    when (submission) {
        LocalSubmissionState.FAILED -> incoming.submissionErrorCode
        LocalSubmissionState.OUTCOME_UNKNOWN -> incoming.submissionErrorCode
            ?.takeIf { it.startsWith("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:") }
        else -> null
    }

/** 无状态修订的受理回执可以确认送达，已写入的终态继续优先。 */
private fun preferMirrorSendStatus(existing: LocalSendAtom, incoming: LocalSendAtom): LocalSendAtom {
    if (existing.status == null || existing.statusRevision < incoming.statusRevision) return incoming
    if (existing.statusRevision == incoming.statusRevision &&
        existing.status == AgentMessageStatus.QUEUED && incoming.status == AgentMessageStatus.DELIVERED
    ) return incoming
    return existing
}

internal fun LocalSendAtom.withMirrorAcceptance(event: VerifiedConversationEvent.MessageAccepted): LocalSendAtom {
    val identified = identified(event.messageId)
    if (identified.messageId != event.messageId) return this
    return if (event.agentReceived && identified.status == AgentMessageStatus.QUEUED) {
        identified.copy(status = AgentMessageStatus.DELIVERED)
    } else identified
}

/** 同一个错误的后续回执可补齐字段，缺省字段不覆盖已接收的详情。 */
internal fun preserveFailure(incoming: ConversationFailure?, previous: ConversationFailure?): ConversationFailure? {
    if (incoming == null) return previous
    if (previous == null) return incoming
    if (incoming == ConversationFailure(ConversationFailureOrigin.UNKNOWN)) return previous
    if (!sameMirrorFailure(incoming, previous)) return incoming
    return incoming.copy(
        code = incoming.code ?: previous.code, message = incoming.message ?: previous.message,
        reason = incoming.reason ?: previous.reason, details = incoming.details ?: previous.details,
        rawText = incoming.rawText ?: previous.rawText,
    )
}

private fun sameMirrorFailure(incoming: ConversationFailure, previous: ConversationFailure): Boolean =
    incoming.origin == previous.origin && (incoming.code == null || previous.code == null || incoming.code == previous.code)

/** 消息身份升级后，同时核对本机请求与宿主消息的最新轮次回执。 */
internal fun List<LocalSendAtom>.withGenerationFacts(id: String, read: () -> List<SavedMessageGeneration>): List<LocalSendAtom> {
    if (isEmpty()) return this
    val generations = read().filter { it.conversationId == id }.associateBy { it.messageId }
    return map { atom ->
        val link = listOfNotNull(generations[atom.messageId], generations[atom.clientMessageId.value])
            .maxByOrNull { it.revision }
        atom.copy(generationId = link?.generationId ?: atom.generationId)
    }
}
