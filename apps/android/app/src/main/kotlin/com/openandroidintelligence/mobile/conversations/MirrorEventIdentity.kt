package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.ports.AgentMessageErrorCode
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

internal fun eventConversationId(event: VerifiedConversationEvent): String? = when (event) {
    is VerifiedConversationEvent.TimelineUpsert -> event.message.conversationId?.value
    is VerifiedConversationEvent.TimelineTombstoned -> event.conversationId?.value
    is VerifiedConversationEvent.MessageStatus -> event.conversationId.value
    is VerifiedConversationEvent.MessageAccepted -> event.conversationId?.value
    is VerifiedConversationEvent.PendingDeliveryUpdated -> event.delivery.conversationId.value
    else -> conversationIdForLifecycleEvent(event)
}

private fun conversationIdForLifecycleEvent(event: VerifiedConversationEvent): String? = when (event) {
    is VerifiedConversationEvent.TitleUpdated -> event.conversationId.value
    is VerifiedConversationEvent.GenerationCancelled -> event.conversationId?.value
    is VerifiedConversationEvent.TurnFileChangesUpdated -> event.conversationId.value
    is VerifiedConversationEvent.ConversationsChanged -> event.conversationId?.value
    is VerifiedConversationEvent.ApprovalTextFallback -> event.conversationId.value
    else -> null
}

/** 丢弃身份冲突或版本落后的回执，保留正确回执继续推进状态的机会。 */
internal fun acceptsStatusForAtom(event: VerifiedConversationEvent.MessageStatus, atom: LocalSendAtom?): Boolean {
    if (atom != null && atom.clientMessageId != event.clientMessageId) return false
    return event.revision >= (atom?.statusRevision ?: -1L)
}

internal fun acceptsStatusForRow(event: VerifiedConversationEvent.MessageStatus, row: TimelineMessage?): Boolean {
    val rowClient = row?.clientMessageId
    if (rowClient != null && rowClient != event.clientMessageId) return false
    val rowGeneration = row?.generationId ?: return true
    if (event.failure == null || event.generationId == null || rowGeneration == event.generationId) return true
    return rowGeneration == "request:${event.clientMessageId.value}" && rowClient == event.clientMessageId
}

internal data class MirrorStatusRevision(
    val status: AgentMessageStatus,
    val revision: Long,
    val errorCode: AgentMessageErrorCode?,
    val failure: ConversationFailure?,
    val generationId: String?,
    val clientMessageId: ClientMessageId?,
) {
    fun matches(clientId: ClientMessageId?, generation: String?) =
        (clientId == null || clientMessageId == null || clientId == clientMessageId) &&
            (generation == null || generationId == null || generation == generationId)

    fun accepts(event: VerifiedConversationEvent.MessageStatus): Boolean {
        if (event.revision < revision || !matches(event.clientMessageId, null)) return false
        val sameIdentity = matches(event.clientMessageId, event.generationId)
        if (event.failure != null && !sameIdentity && !upgradesRequestId(event)) return false
        if (event.revision == revision && (!sameIdentity || event.status != status)) return false
        return !isLateProgress(event, sameIdentity)
    }

    private fun upgradesRequestId(event: VerifiedConversationEvent.MessageStatus): Boolean =
        clientMessageId == event.clientMessageId && generationId == "request:${event.clientMessageId.value}" &&
            !event.generationId.isNullOrBlank()

    private fun isLateProgress(event: VerifiedConversationEvent.MessageStatus, sameIdentity: Boolean): Boolean =
        sameIdentity && status == AgentMessageStatus.FAILED &&
            (event.status == AgentMessageStatus.QUEUED || event.status == AgentMessageStatus.DELIVERED)
}

internal fun encodeFailure(failure: ConversationFailure) = mapOf(
    "origin" to failure.origin.name, "code" to failure.code, "message" to failure.message,
    "reason" to failure.reason, "details" to failure.details, "rawText" to failure.rawText,
)
internal fun decodeFailure(o: JsonValue.JObject): ConversationFailure? =
    JsonFields.obj(JsonFields.field(o,"failure"))?.let { failure ->
        val origin = JsonFields.string(failure,"origin")
        ConversationFailure(
            origin = ConversationFailureOrigin.entries.firstOrNull { it.name == origin } ?: ConversationFailureOrigin.UNKNOWN,
            code = JsonFields.string(failure,"code"), message = JsonFields.string(failure,"message"),
            reason = JsonFields.string(failure,"reason"), details = JsonFields.string(failure,"details"),
            rawText = JsonFields.string(failure,"rawText"),
        )
    }
