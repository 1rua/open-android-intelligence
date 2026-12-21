package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 将命令成功回执留在发起请求的会话中。 */
internal fun WorkbenchSession.rememberCreationReceipt(sourceThreadId: String?, createdThreadId: String) {
    if (sourceThreadId == null || sourceThreadId == createdThreadId) return
    creationReceipts.remove(sourceThreadId)
    creationReceipts[sourceThreadId] = CreationReceipt(createdThreadId, System.currentTimeMillis())
    while (creationReceipts.size > MAX_CREATION_RECEIPTS) {
        val eldest = creationReceipts.keys.firstOrNull() ?: break
        creationReceipts.remove(eldest)
    }
}

internal fun WorkbenchSession.creationReceiptRow(threadId: String): TimelineEntry? {
    val receipt = creationReceipts[threadId] ?: return null
    return TimelineEntry(
        key = "system_new_created_${receipt.threadId}",
        sender = "system",
        text = WorkbenchNotices.Created,
        isUser = false,
        timestamp = receipt.createdAt,
        pendingAcceptance = false,
        batchGroupId = null,
        systemThreadId = receipt.threadId,
    )
}

private fun WorkbenchSession.disarmCreationWatchdog() {
    creationGraceJob?.cancel()
    creationGraceJob = null
}

/** 助手已回复后为迟到的创建结果保留短暂等待期。 */
private fun WorkbenchSession.armCreationGrace() {
    if (!newConversationTimeouts.enabled) return
    if (creationGraceJob?.isActive == true) return
    val waiting = pendingCreation ?: return
    creationGraceJob = workScope.launch {
        delay(newConversationTimeouts.commandResultGraceMillis)
        if (pendingCreation !== waiting) return@launch
        abandonAgentThreadCreation("CONVERSATION_CREATE_NO_RESULT:AGENT_REPLIED_WITHOUT_RESULT")
    }
}

/** 仅当前发起会话中、晚于命令提交的助手回复可触发等待期。 */
internal fun WorkbenchSession.maybeArmCreationGrace(conversationId: String?, message: TimelineMessage) {
    val waiting = pendingCreation ?: return
    if (conversationId != waiting.sourceThreadId) return
    if (message.sender != "assistant" || message.state != "CONFIRMED") return
    if (message.timestamp <= waiting.replyBaselineTimestamp) return
    armCreationGrace()
}

/** 重连与手动刷新取得同样的新回复时，也启动等待期。 */
internal fun WorkbenchSession.maybeArmCreationGraceFromTimeline(threadId: String) {
    val waiting = pendingCreation ?: return
    if (threadId != waiting.sourceThreadId) return
    // 空会话没有可供比对的历史时间戳。
    if (waiting.replyBaselineTimestamp <= 0L) return
    val newestReply = mirrored.values
        .filter { it.sender == "assistant" && it.state == "CONFIRMED" }
        .maxOfOrNull { it.timestamp }
        ?: return
    if (newestReply > waiting.replyBaselineTimestamp) armCreationGrace()
}

internal fun WorkbenchSession.abandonAgentThreadCreation(notice: String) {
    val waiting = pendingCreation ?: return
    pendingCreation = null
    // 记录已结束的意图，迟到结果只能补录回执，不能切换用户所在会话。
    rememberSettledCreation(waiting)
    disarmCreationWatchdog()
    update { it.copy(creatingThread = false, creationSourceThreadId = null, notice = notice) }
}

private fun WorkbenchSession.rememberSettledCreation(waiting: PendingCreation) {
    // 不再使用已结束请求中暂存的回执。
    settledCreations.addLast(SettledCreation(waiting.sourceThreadId, waiting.sourceMessageId))
    while (settledCreations.size > MAX_SETTLED_CREATIONS) settledCreations.removeFirst()
}

/** 核实创建结果与请求的归属再切换会话。 */
internal fun WorkbenchSession.applyAgentThreadCreation(
    event: com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.CommandResult,
) {
    val waiting = pendingCreation ?: return
    val eventSource = event.sourceConversationId?.value
    if (eventSource != null && eventSource != waiting.sourceThreadId) return
    if (!canApplyCreationResult(waiting, event)) return
    when (event.outcome) {
        com.openandroidintelligence.conversation.ports.CommandOutcome.CREATED_CONVERSATION -> {
            handleCreatedThread(waiting, event.conversationId?.value)
        }
        com.openandroidintelligence.conversation.ports.CommandOutcome.REJECTED ->
            abandonAgentThreadCreation("CONVERSATION_CREATE_FAILED:REJECTED")
        com.openandroidintelligence.conversation.ports.CommandOutcome.UNSUPPORTED ->
            abandonAgentThreadCreation("CONVERSATION_CREATE_UNSUPPORTED:COMMAND_REJECTED")
        com.openandroidintelligence.conversation.ports.CommandOutcome.OUTCOME_UNKNOWN ->
            abandonAgentThreadCreation("CONVERSATION_CREATE_FAILED:OUTCOME_UNKNOWN")
    }
}

private fun WorkbenchSession.canApplyCreationResult(waiting: PendingCreation, event: VerifiedConversationEvent.CommandResult): Boolean {
    // 命令发送回执还没给出消息身份时，暂存带明确来源的创建结果。
    if (waiting.sourceMessageId == null && !event.sourceMessageId.isNullOrBlank()) {
        if (waiting.parkedResults.none { it.eventId == event.eventId } &&
            waiting.parkedResults.size < MAX_PARKED_CREATION_RESULTS
        ) waiting.parkedResults += event
        return false
    }
    return isThisCreationAnswer(event, waiting)
}

private fun WorkbenchSession.handleCreatedThread(waiting: PendingCreation, newThreadId: String?) {
    if (newThreadId.isNullOrBlank()) {
        abandonAgentThreadCreation("CONVERSATION_CREATE_FAILED:MISSING_CONVERSATION_ID")
        return
    }
    rememberCreationReceipt(waiting.sourceThreadId, newThreadId)
    pendingCreation = null
    disarmCreationWatchdog()
    if (activeThreadId != waiting.sourceThreadId) {
        update { it.copy(creatingThread = false, creationSourceThreadId = null, notice = WorkbenchNotices.Created) }
        refreshThreads()
        return
    }
    switchToAgentCreatedThread(newThreadId)
}

/** 账号级事件可能来自其他设备或其他会话，优先核对来源消息和会话。 */
private fun WorkbenchSession.isThisCreationAnswer(
    event: com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.CommandResult,
    waiting: PendingCreation,
): Boolean {
    val source = event.sourceConversationId?.value
    if (source != null && source != waiting.sourceThreadId) return false
    val sourceMessage = event.sourceMessageId
    if (!sourceMessage.isNullOrBlank() && waiting.sourceMessageId != null &&
        sourceMessage != waiting.sourceMessageId
    ) return false
    return true
}

/** 只有网关明确给出会话身份后才能打开。 */
internal fun WorkbenchSession.switchToAgentCreatedThread(newThreadId: String) {
    openThread(newThreadId)
    syncThreadMetadata(newThreadId)
    update {
        it.copy(
            creatingThread = false,
            creationSourceThreadId = null,
            notice = WorkbenchNotices.Created,
        )
    }
}

/** 展示网关返回的会话详情。 */
private fun WorkbenchSession.syncThreadMetadata(threadId: String) {
    workScope.launch {
        val detail = runCatching { repository.readConversation(threadId) }.getOrNull()
        refreshThreads()
        if (detail == null) return@launch
        if (activeThreadId == threadId && !isThreadUserRenamed(threadId)) {
            update { it.copy(activeThreadTitle = ContextInjectionFilter.sanitizeTitleText(detail.title)) }
        }
    }
}
