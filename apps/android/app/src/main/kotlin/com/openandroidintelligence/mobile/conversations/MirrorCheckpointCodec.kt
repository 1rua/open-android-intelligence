package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

/** 检查点编码独立于历史窗口，旧版草稿、发送意图和身份继续按原格式恢复。 */
internal fun decodeWorkbenchCheckpoint(
    doc: JsonValue.JObject, threads: List<ConversationSummary>, organization: ConversationOrganization,
    threadsRevision: Long?, facts: JsonValue.JObject?,
): WorkbenchCheckpoint {
    val checkpoint = WorkbenchCheckpoint(
        threads = threads, threadId = JsonFields.string(doc, "threadId"), title = required(doc, "title"),
        messages = JsonFields.objects(doc, "messages").map(::decodeMessage), revisions = decodeRevisions(doc),
        draft = required(doc, "draft"), draftRevision = JsonFields.long(doc, "draftRevision") ?: 0L,
        attachments = JsonFields.objects(doc, "attachments").map(::decodeCheckpointAttachment),
        submission = JsonFields.obj(JsonFields.field(doc, "submission"))?.let(::decodeSubmission),
        renamedThreads = JsonFields.strings(doc, "renamed").toSet(), eventIds = JsonFields.strings(doc, "events").toSet(),
        batches = JsonFields.objects(doc, "batches").map(::decodeBatch), organization = organization,
        threadsSnapshotRevision = threadsRevision, deletedThreadIds = JsonFields.strings(doc, "deletedThreadIds").toSet(),
        cancellations = (cancellations(doc) + facts?.let(::cancellations).orEmpty()).distinct(),
        messageGenerations = (facts?.let(::messageGenerations).orEmpty() + messageGenerations(doc))
            .groupBy { it.conversationId to it.messageId }.values.map { links -> links.maxBy { it.revision } },
        pendingFolderAssignments = JsonFields.objects(doc, "pendingFolderAssignments").map {
            SavedFolderAssignment(required(it, "conversationId"), required(it, "folderId"))
        },
        pendingConversationCreation = JsonFields.obj(JsonFields.field(doc, "pendingConversationCreation"))?.let(::decodeCreation),
    )
    return checkpoint.copy(
        draftExplicit = JsonFields.bool(doc, "draftExplicit") == true,
        draftVersion = JsonFields.long(doc, "draftVersion") ?: checkpoint.draftRevision,
        composerDrafts = JsonFields.objects(doc, "composerDrafts").map(::decodeDraft),
        pendingSubmissions = JsonFields.objects(doc, "pendingSubmissions").map(::decodeSubmission),
        localRecoveryDrafts = JsonFields.objects(doc, "localRecoveryDrafts").map(::decodeLocalRecoveryDraft),
        failedDraftCreations = JsonFields.objects(doc, "failedDraftCreations").map(::decodeFailedDraftCreation),
    )
}

internal fun cancellations(doc: JsonValue.JObject) = JsonFields.objects(doc, "cancellations").map {
    SavedCancellation(required(it, "conversationId"), required(it, "generationId"))
}

internal fun messageGenerations(doc: JsonValue.JObject) = JsonFields.objects(doc, "messageGenerations").map {
    SavedMessageGeneration(required(it, "conversationId"), required(it, "messageId"), required(it, "generationId"),
        JsonFields.long(it, "revision") ?: -1L)
}

private fun decodeRevisions(doc: JsonValue.JObject) = JsonFields.obj(JsonFields.field(doc, "revisions"))?.fields.orEmpty()
    .associate { (id, value) -> id to ((value as? JsonValue.JNumber)?.raw?.toLongOrNull() ?: error("MIRROR_CORRUPTED")) }

internal fun encodeSavedSubmission(item: SavedSubmission) = mapOf("text" to item.text,
    "ids" to item.attachmentIds, "revision" to item.revision, "conversationId" to item.conversationId,
    "clientMessageId" to item.clientMessageId, "delivery" to item.delivery.wireValue, "generationId" to item.generationId,
    "creationClientId" to item.creationClientId, "selectedCommand" to item.selectedCommand?.let(::encodeSelectedCommand))

private fun encodeSelectedCommand(selected: SelectedDraftCommand) = mapOf(
    "token" to selected.token, "startIndex" to selected.startIndex, "catalogVersion" to selected.catalogVersion?.value,
)

internal fun encodeLocalRecoveryDraft(draft: SavedLocalRecoveryDraft) = mapOf("conversationId" to draft.conversationId,
    "clientMessageId" to draft.clientMessageId, "text" to draft.text, "revision" to draft.revision,
    "attachments" to draft.attachments.map(::encodeCheckpointAttachment),
    "selectedCommand" to draft.selectedCommand?.let(::encodeSelectedCommand))

internal fun encodeFailedDraftCreation(item: SavedFailedDraftCreation) = mapOf(
    "submission" to encodeSavedSubmission(item.submission),
    "attachments" to item.attachments.map(::encodeCheckpointAttachment),
    "errorCode" to item.errorCode,
    "targetFolderId" to item.targetFolderId,
    "creationClientId" to item.creationClientId,
)

internal fun encodeCheckpointAttachment(a: AttachmentDraft) = mapOf("id" to a.id.value, "name" to a.filename, "mediaType" to a.mediaType,
    "size" to a.sizeBytes, "sha256" to a.sha256, "state" to a.state.name)

private fun decodeSubmission(doc: JsonValue.JObject) = SavedSubmission(
    required(doc, "text"), JsonFields.strings(doc, "ids"), JsonFields.long(doc, "revision") ?: 0L,
    JsonFields.string(doc, "conversationId"), required(doc, "clientMessageId"),
    MessageDeliveryMode.entries.firstOrNull { it.wireValue == JsonFields.string(doc, "delivery") } ?: MessageDeliveryMode.NORMAL,
    JsonFields.string(doc, "generationId"),
    JsonFields.string(doc, "creationClientId"), decodeSelectedCommand(doc),
)

private fun decodeSelectedCommand(doc: JsonValue.JObject): SelectedDraftCommand? {
    val selected = JsonFields.obj(JsonFields.field(doc, "selectedCommand")) ?: return null
    val token = JsonFields.string(selected, "token") ?: return null
    val start = JsonFields.int(selected, "startIndex") ?: return null
    val version = JsonFields.string(selected, "catalogVersion")?.let(::CatalogVersion)
    return SelectedDraftCommand(token, start, version).takeIf { it.isValidBoundary(required(doc, "text")) }
}

private fun decodeLocalRecoveryDraft(doc: JsonValue.JObject) = SavedLocalRecoveryDraft(
    required(doc, "conversationId"), required(doc, "clientMessageId"), required(doc, "text"),
    JsonFields.long(doc, "revision") ?: 0L, JsonFields.objects(doc, "attachments").map(::decodeCheckpointAttachment),
    decodeSelectedCommand(doc),
)

private fun decodeFailedDraftCreation(doc: JsonValue.JObject) = SavedFailedDraftCreation(
    submission = JsonFields.obj(JsonFields.field(doc, "submission"))?.let(::decodeSubmission)
        ?: error("MIRROR_CORRUPTED"),
    attachments = JsonFields.objects(doc, "attachments").map(::decodeCheckpointAttachment),
    errorCode = required(doc, "errorCode"),
    targetFolderId = JsonFields.string(doc, "targetFolderId"),
    creationClientId = JsonFields.string(doc, "creationClientId"),
)

private fun decodeBatch(doc: JsonValue.JObject) = SavedBatch(
    required(doc, "batchId"), required(doc, "conversationId"), JsonFields.objects(doc, "members").map(::decodeBatchMember),
    JsonFields.bool(doc, "sealed") != false,
)

internal fun decodeSavedCommand(doc: JsonValue.JObject) = JsonFields.obj(JsonFields.field(doc, "command"))?.let {
    MessagePart.Command(required(it, "text"), JsonFields.string(it, "catalogVersion")?.let(::CatalogVersion))
}

private fun decodeBatchMember(doc: JsonValue.JObject) = OutgoingMessage(
    ClientMessageId(required(doc, "id")), required(doc, "text"), JsonFields.strings(doc, "attachmentIds"), decodeSavedCommand(doc),
)

private fun decodeCreation(doc: JsonValue.JObject) = SavedConversationCreation(
    required(doc, "clientId"), JsonFields.string(doc, "folderId"), JsonFields.bool(doc, "mayHaveBeenSent") != false,
)

internal fun encodeComposerDraft(draft: SavedComposerDraft) = mapOf(
    "threadId" to draft.threadId, "text" to draft.text, "revision" to draft.revision,
    "explicit" to draft.explicit, "attachments" to draft.attachments.map(::encodeCheckpointAttachment),
    "failedText" to draft.failedText?.let(::encodeSavedSubmission),
)

private fun decodeDraft(doc: JsonValue.JObject) = SavedComposerDraft(
    JsonFields.string(doc, "threadId"), required(doc, "text"), JsonFields.long(doc, "revision") ?: 0,
    JsonFields.objects(doc, "attachments").map(::decodeCheckpointAttachment), JsonFields.bool(doc, "explicit") != false,
    JsonFields.obj(JsonFields.field(doc, "failedText"))?.let(::decodeSubmission),
)

private fun decodeCheckpointAttachment(doc: JsonValue.JObject) = AttachmentDraft(
    AttachmentDraftId(required(doc, "id")), required(doc, "name"), required(doc, "mediaType"),
    JsonFields.long(doc, "size") ?: 0L, required(doc, "sha256"), AttachmentState.valueOf(required(doc, "state")),
)

private fun required(doc: JsonValue.JObject, field: String) = JsonFields.string(doc, field) ?: error("MIRROR_CORRUPTED")
