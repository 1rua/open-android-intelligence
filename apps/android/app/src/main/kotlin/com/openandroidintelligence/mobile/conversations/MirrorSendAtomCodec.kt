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
    "contentRevision" to a.contentRevision,"tombstoneRevision" to a.tombstoneRevision,"snapshotDeleted" to a.snapshotDeleted,
    "delivery" to a.delivery.wireValue,"bodyOrigin" to a.bodyOrigin.name,"failure" to a.failure?.let(::encodeFailure),
    "generationId" to a.generationId, "sentAfterSequence" to a.sentAfterSequence)

internal fun decodeSendAtom(o: JsonValue.JObject) = LocalSendAtom(ConversationId(str(o,"conversationId")),
    ClientMessageId(str(o,"clientMessageId")),decodeParts(o),JsonFields.long(o,"timestamp") ?: 0L,
    JsonFields.string(o,"messageId"),JsonFields.string(o,"batchId"),LocalSubmissionState.valueOf(str(o,"submissionState")),
    decodeStatus(JsonFields.string(o,"status")),JsonFields.long(o,"statusRevision") ?: -1L,
    decodeAgentError(JsonFields.string(o,"errorCode")),JsonFields.string(o,"submissionErrorCode"),
    JsonFields.long(o,"contentRevision") ?: -1L,JsonFields.long(o,"tombstoneRevision"),JsonFields.bool(o,"snapshotDeleted") == true,
    JsonFields.string(o,"delivery")?.let { wire ->
        MessageDeliveryMode.entries.firstOrNull { it.wireValue == wire } ?: error("MIRROR_CORRUPTED")
    } ?: MessageDeliveryMode.NORMAL,bodyOrigin=bodyOrigin(o),failure=decodeFailure(o),
    generationId=JsonFields.string(o,"generationId"), sentAfterSequence=JsonFields.long(o,"sentAfterSequence"))

internal fun decodeStatus(value: String?) = value?.let { text -> AgentMessageStatus.entries.firstOrNull { it.wireValue == text }
    ?: error("MIRROR_CORRUPTED") }
internal fun decodeAgentError(value: String?) = value?.let { text -> AgentMessageErrorCode.entries.firstOrNull { it.wireValue == text }
    ?: error("MIRROR_CORRUPTED") }
