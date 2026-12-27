package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.AgentMessageErrorCode
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

private fun str(o: JsonValue.JObject, key: String) = JsonFields.string(o, key) ?: error("MIRROR_CORRUPTED")

internal fun encodeSendAtom(a: LocalSendAtom): Map<String,Any?> = mapOf("conversationId" to a.conversationId.value,
    "clientMessageId" to a.clientMessageId.value,"parts" to parts(a.parts),"timestamp" to a.timestamp,"messageId" to a.messageId,
    "batchId" to a.batchId,"submissionState" to a.submissionState.name,"status" to a.status?.wireValue,
    "statusRevision" to a.statusRevision,"errorCode" to a.errorCode?.wireValue,"submissionErrorCode" to a.submissionErrorCode,
    "confirmedNotDelivered" to a.submissionState.retainUnsentEvidence(a.confirmedNotDelivered),
    "contentRevision" to a.contentRevision,"tombstoneRevision" to a.tombstoneRevision,"snapshotDeleted" to a.snapshotDeleted,
    "delivery" to a.delivery.wireValue,"bodyOrigin" to a.bodyOrigin.name,"failure" to a.failure?.let(::encodeFailure),
    "generationId" to a.generationId, "sentAfterSequence" to a.sentAfterSequence,
    "command" to a.command?.takeUnless { a.isDeleted }?.let { parts(listOf(it)).single() })

internal fun decodeSendAtom(o: JsonValue.JObject): LocalSendAtom {
    val submission = LocalSubmissionState.valueOf(str(o, "submissionState"))
    return LocalSendAtom(
        conversationId = ConversationId(str(o, "conversationId")),
        clientMessageId = ClientMessageId(str(o, "clientMessageId")),
        parts = decodeParts(o),
        timestamp = JsonFields.long(o, "timestamp") ?: 0L,
        messageId = JsonFields.string(o, "messageId"),
        batchId = JsonFields.string(o, "batchId"),
        submissionState = submission,
        status = decodeStatus(JsonFields.string(o, "status")),
        statusRevision = JsonFields.long(o, "statusRevision") ?: -1L,
        errorCode = decodeAgentError(JsonFields.string(o, "errorCode")),
        submissionErrorCode = JsonFields.string(o, "submissionErrorCode"),
        // 旧记录没有独立的未派发证据，附件上传的兼容标记仍由原错误码承载。
        confirmedNotDelivered = submission.retainUnsentEvidence(JsonFields.bool(o, "confirmedNotDelivered") == true),
        contentRevision = JsonFields.long(o, "contentRevision") ?: -1L,
        tombstoneRevision = JsonFields.long(o, "tombstoneRevision"),
        snapshotDeleted = JsonFields.bool(o, "snapshotDeleted") == true,
        delivery = JsonFields.string(o, "delivery")?.let { wire ->
            MessageDeliveryMode.entries.firstOrNull { it.wireValue == wire } ?: error("MIRROR_CORRUPTED")
        } ?: MessageDeliveryMode.NORMAL,
        bodyOrigin = bodyOrigin(o),
        failure = decodeFailure(o),
        generationId = JsonFields.string(o, "generationId"),
        sentAfterSequence = JsonFields.long(o, "sentAfterSequence"),
        command = decodeSavedCommand(o),
    )
}

internal fun decodeStatus(value: String?) = value?.let { text -> AgentMessageStatus.entries.firstOrNull { it.wireValue == text }
    ?: error("MIRROR_CORRUPTED") }
internal fun decodeAgentError(value: String?) = value?.let { text -> AgentMessageErrorCode.entries.firstOrNull { it.wireValue == text }
    ?: error("MIRROR_CORRUPTED") }
