package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.OriginalImageState
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.model.mergeLocalSendAtoms
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.flow.first

/**
 * 展示行缓存：不含附件的消息行只依赖消息本身与取消标记，可按消息实例复用；
 * 带附件的行依赖多张外部展示状态，任何一张变化都要重建，因此不缓存。
 */
internal data class RenderedTimelineEntry(
    val message: com.openandroidintelligence.conversation.ports.TimelineMessage,
    val cancelled: Boolean,
    val entry: TimelineEntry,
)

/**
 * 单条消息到展示行的映射。
 *
 * 流式期间只有末尾消息被替换，历史行按消息实例复用即可，不必每帧重建；
 * 带附件的行依赖多张外部展示状态 map，宁可重建也不能读到过期的附件视图。
 */
private fun WorkbenchSession.renderedTimelineEntry(message: TimelineMessage): TimelineEntry {
    val cancelled = isCancelledMessage(activeThreadId, message.generationId, message.id, message.clientMessageId?.value)
    val attachmentParts = message.parts.filterIsInstance<MessagePart.Attachment>()
    val presentation = presentationOf(message)
    if (attachmentParts.isEmpty()) {
        renderedEntryCache[message.id]
            ?.takeIf { it.message === message && it.cancelled == cancelled && it.entry.presentation == presentation }
            ?.let { return it.entry }
    }
    val entry = message.toWorkbenchEntry(cancelled, renderedGenerationId(message), presentation, attachmentParts.map(::renderedAttachment))
    if (attachmentParts.isEmpty()) {
        renderedEntryCache[message.id] = RenderedTimelineEntry(message, cancelled, entry)
        while (renderedEntryCache.size > renderedEntryCacheLimit) {
            renderedEntryCache.remove(renderedEntryCache.keys.first())
        }
    }
    return entry
}

private fun WorkbenchSession.renderedGenerationId(message: TimelineMessage): String? {
    if (message.generationId != null) return message.generationId
    val threadId = activeThreadId ?: return null
    return messageGenerations[threadId to message.id]?.id
        ?: message.clientMessageId?.value?.let { messageGenerations[threadId to it]?.id }
}

private fun WorkbenchSession.renderedAttachment(part: MessagePart.Attachment): TimelineAttachment {
    val attachmentId = part.draftId.value
    val key = activeThreadId?.let { historicalAttachmentKey(it, attachmentId) }
    val cached = key?.let { historicalAttachments[it]?.attachment }
    val visible = cached?.copy(
        filename = part.filename.ifBlank { cached.filename },
        mediaType = part.mediaType.ifBlank { cached.mediaType },
    ) ?: localRenderedAttachment(part)
    val presentation = key?.let(mediaPresentation::get)
    val originalBytes = key?.let { originalImages[it] }
    // 原图缓存淘汰后，只有尚在加载或已经失败的状态需要保留。
    val originalState = when {
        originalBytes != null -> OriginalImageState.READY
        presentation?.originalState == OriginalImageState.LOADING ||
            presentation?.originalState == OriginalImageState.FAILED -> presentation.originalState
        else -> OriginalImageState.IDLE
    }
    val withOriginal = visible.copy(
        originalBytes = originalBytes, originalState = originalState, originalError = presentation?.originalError,
    )
    return if (presentation == null) withOriginal else withOriginal.copy(
        savedOffline = presentation.localState == AttachmentLocalState.SAVED,
        localState = presentation.localState, localError = presentation.localError,
        downloadState = presentation.downloadState, downloadError = presentation.downloadError,
    )
}

private fun WorkbenchSession.localRenderedAttachment(part: MessagePart.Attachment): TimelineAttachment {
    val id = part.draftId.value
    val draft = mutableState.value.attachments.firstOrNull { it.id.value == id }
    return TimelineAttachment(
        draftId = id,
        filename = draft?.filename?.takeUnless(String::isBlank) ?: part.filename,
        mediaType = draft?.mediaType?.takeUnless(String::isBlank) ?: part.mediaType,
        previewBytes = attachmentPreviews[id],
    )
}

internal fun WorkbenchSession.renderTimeline(
    pendingBatch: List<TimelineEntry> = mutableState.value.pendingBatch,
    pendingDeliveries: List<com.openandroidintelligence.conversation.ports.PendingDelivery> = mutableState.value.pendingDeliveries,
    submissionClients: Set<String>? = null,
): List<TimelineEntry> {
    val atoms = activeThreadId?.let(::atomsFor).orEmpty()
    val visibleAtoms = submissionClients?.mapNotNull(atoms::get) ?: atoms.values.filterNot { historyWindow.defersSubmission(it, mirrored) }
    val activeAtoms = visibleAtoms.map { atom ->
        val key = atom.conversationId.value to atom.clientMessageId.value
        messageGenerations[key]?.let { atom.copy(generationId = it.id) } ?: atom
    }
    val messageFacts = renderingFacts(submissionClients, activeAtoms)
    val complete = historyWindow.showsCompleteHistory
    val mergedMessages = ContextInjectionFilter.projectTimeline(mergeLocalSendAtoms(messageFacts, activeAtoms, complete))
        .map { it.withoutReturnedAttachments(atoms[it.clientMessageId?.value]) }
    val mirroredEntries = visibleEntries(mergedMessages, pendingDeliveries)
    val settled = settledClientIds(activeThreadId, messages = messageFacts, atoms = atoms.values)
    val failedClients = activeAtoms.filter { it.lacksAcceptanceAfterFailure }.map { it.clientMessageId.value }
    val unconfirmedPending = remainingSubmissions(pendingBatch, mergedMessages, submissionClients, settled + failedClients)
    val rawList = mirroredEntries + unconfirmedPending + activeAtoms.mapNotNull { it.submissionDiagnostic() }
    // 诊断不参加正文去重或助手执行段合并。
    val bodyRows = deduplicateTimelineEntries(rawList.filterNot { it.failureDiagnostic }, authoritativeMessageIds)
    val rendered = activeThreadId?.let { threadId ->
        withTurnFailures(threadId, bodyRows + rawList.filter { it.failureDiagnostic }, submissionClients)
    } ?: bodyRows
    if (submissionClients != null) return ensureUniqueKeys(rendered)
    // 审批独立于正文去重，优先按协议给出的决策位置插入。
    val withCards = insertApprovalRows(insertNativeExecutionRows(rendered), approvalRowsForActiveThread())
    // 新建会话回执保持独立导航。
    val receiptRow = activeThreadId?.let(::creationReceiptRow) ?: return ensureUniqueKeys(withCards)
    return ensureUniqueKeys(withCards + receiptRow)
}

/** 失败原因随原请求恢复，不把发送记录里的正文当作 Agent 历史。 */
private fun LocalSendAtom.submissionDiagnostic(): TimelineEntry? {
    if (isDeleted || !lacksAcceptanceAfterFailure || failure == null && submissionErrorCode == null) return null
    return TimelineEntry(
        key = "send-failure:${clientMessageId.value}", sender = "assistant", text = "", isUser = false,
        timestamp = timestamp, pendingAcceptance = false, batchGroupId = batchId,
        clientMessageId = clientMessageId, generationId = generationId, failureDiagnostic = true,
        submissionFailureCode = submissionErrorCode,
        failure = failure ?: ConversationFailure(ConversationFailureOrigin.UNKNOWN, code = submissionErrorCode),
    )
}

private fun WorkbenchSession.renderingFacts(submissionClients: Set<String>?, activeAtoms: List<LocalSendAtom>): List<TimelineMessage> {
    return if (submissionClients == null) {
        streamPresentations.keys.retainAll(mirrored.keys)
        mirrored.values.toList()
    } else {
        activeAtoms.mapNotNull { atom -> atom.messageId?.let(mirrored::get) }
            .filter { it.sender == "user" && it.clientMessageId?.value in submissionClients } +
            openingLiveFailureMessageIds.mapNotNull(mirrored::get).filter { it.isFailureDiagnostic() }
    }
}

private fun WorkbenchSession.visibleEntries(
    mergedMessages: List<TimelineMessage>,
    pendingDeliveries: List<com.openandroidintelligence.conversation.ports.PendingDelivery>,
): List<TimelineEntry> {
    val queuedClientIds = pendingDeliveries.map { it.clientMessageId.value }.toSet()
    return mergedMessages.filterNot {
        it.isDeleted || (it.clientMessageId?.value in queuedClientIds && !it.isFailureDiagnostic())
    }.map(::renderedTimelineEntry).filterNot { entry ->
        if (entry.failureDiagnostic) return@filterNot false
        ContextInjectionFilter.shouldDropMessage(
            text = entry.text,
            hasAttachments = entry.attachments.isNotEmpty(),
            hasSteps = entry.executionSteps.isNotEmpty() ||
                entry.timelineSteps.any { it is ExecutionTimelineStep.ToolCallStep },
            hasReasoning = entry.reasoning.isNotEmpty() ||
                entry.timelineSteps.any { it is ExecutionTimelineStep.ThinkingStep },
            isMeta = entry.isMeta,
            sender = entry.sender,
            isLocalSyntheticHint = entry.approval != null || entry.systemThreadId != null || entry.executionFact,
        )
    }
}

private fun WorkbenchSession.recoveredRows(
    submissionClients: Set<String>?, mirroredClientIds: Set<String>, settledAndDeletedClientIds: Set<String>,
): List<TimelineEntry> = recoveredSubmissionsFor(activeThreadId)
    .filter { submission ->
        (submissionClients == null || submission.clientMessageId in submissionClients) &&
            submission.clientMessageId !in mirroredClientIds &&
            submission.clientMessageId !in settledAndDeletedClientIds
    }
    .map { submission ->
        TimelineEntry("local_${submission.clientMessageId}", "user",
            submission.text, true, 0L, true, null,
            clientMessageId = ClientMessageId(submission.clientMessageId), localPlaceholder = true,
            attachments = submission.attachmentIds.map { id ->
                val draft = attachmentCoordinator?.restoredDrafts()?.firstOrNull { it.id.value == id }
                com.openandroidintelligence.conversation.model.TimelineAttachment(id, draft?.filename.orEmpty(),
                    draft?.mediaType.orEmpty(), previewBytes = attachmentPreviews[id])
            })
    }

private fun WorkbenchSession.remainingSubmissions(
    pendingBatch: List<TimelineEntry>, mergedMessages: List<TimelineMessage>,
    submissionClients: Set<String>?, settledAndDeletedClientIds: Set<String>,
): List<TimelineEntry> {
    val mirroredKeys = mergedMessages.map { it.id }.toSet()
    val mirroredClientIds = mergedMessages.mapNotNull { it.clientMessageId?.value }.toSet()
    val recoveredRows = recoveredRows(submissionClients, mirroredClientIds, settledAndDeletedClientIds)
    val pending = submissionClients?.let { clients -> pendingBatch.filter { it.clientMessageId?.value in clients } } ?: pendingBatch
    return (pending + recoveredRows).distinctBy { it.key }.filterNot { entry ->
        val rawClientId = entry.key.removePrefix("local_")
        mirroredKeys.contains(entry.key) ||
            mirroredKeys.contains(rawClientId) ||
            mirroredClientIds.contains(rawClientId) ||
            rawClientId in settledAndDeletedClientIds
    }
}

/**
 * 展示列表的 key 必须唯一，否则 LazyColumn 会在测量阶段直接抛
 * `IllegalArgumentException: Key ... was already used` 把进程带走。
 * 这里只做最后一道保险：正常路径上重复行应已在合并/去重阶段消除。
 */
private fun WorkbenchSession.ensureUniqueKeys(entries: List<TimelineEntry>): List<TimelineEntry> {
    if (entries.size <= 1) return entries
    val seen = HashSet<String>(entries.size)
    val dropped = LinkedHashSet<String>()
    val result = entries.filter { entry ->
        if (seen.add(entry.key)) true else { dropped += entry.key; false }
    }
    if (dropped.isNotEmpty()) {
        GatewayLog.w("OaiWorkbench", "dropped duplicate timeline keys=${dropped.toList()}")
    }
    return result
}

/** 按时间插入审批卡，原消息之间的顺序不变。 */
private fun WorkbenchSession.insertApprovalRows(
    rendered: List<TimelineEntry>,
    cards: List<TimelineEntry>,
): List<TimelineEntry> {
    if (cards.isEmpty()) return rendered
    val result = rendered.toMutableList()
    for (card in cards) {
        result.add(result.approvalPosition(card), card)
    }
    return result
}

internal fun WorkbenchSession.threadTitleOf(threadId: String): String = mutableState.value.threadTitle(threadId)
