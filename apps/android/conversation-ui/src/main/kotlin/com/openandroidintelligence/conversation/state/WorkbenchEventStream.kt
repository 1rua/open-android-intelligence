package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 每个账号只保持一个事件订阅，交接期间依靠事件身份去重。 */
internal fun WorkbenchSession.observeThreadEvents(windingDown: Job? = null) {
    if (closed) return
    if (windingDown == null && eventJob?.isActive == true) return
    eventJob = workScope.launch {
        windingDown?.let { replaced ->
            withTimeoutOrNull(HANDOVER_TIMEOUT_MILLIS) { replaced.cancelAndJoin() }
        }
        if (!isActive) return@launch
        repository.observeEvents(scopeFactory())
            .retryWhen { cause, _ -> retryStream(cause) }
            .catch { cause ->
                // 会话失效后等待用户重连。
                if (!remoteObservationExpired(cause)) throw cause
            }
            .collect { event -> applyWithCommitRetry(event, this) }
    }
}

private suspend fun WorkbenchSession.retryStream(cause: Throwable): Boolean {
    if (cause is CancellationException) return false
    update { it.copy(notice = "EVENTS_FAILED:${errorCodeOf(cause)}") }
    if (remoteObservationExpired(cause)) return false
    delay(1000L)
    return true
}

private suspend fun WorkbenchSession.applyWithCommitRetry(event: VerifiedConversationEvent, request: CoroutineScope) {
    val inherited = eventCommitFailureNotice?.takeIf { it.eventId == event.eventId }
    var storageFailures = inherited?.failures ?: 0
    var activeFailureToken: Long? = inherited?.token
    while (request.isActive) {
        val alreadyHandledBefore = eventAlreadyHandled(event)
        val result = timelineLoadResult {
            applyEventAttempt(event, storageFailures)
        }
        val failure = result.exceptionOrNull()
        if (failure == null) {
            val committed = !alreadyHandledBefore && event.eventId in handledEventIds
            // 瞬时落盘重试或订阅重建后确认落盘成功，立即恢复权威流健康态并仅撤销仍归属本故障的提示。
            commitRecoveryToken(event.eventId, storageFailures, activeFailureToken, committed)?.let(::recoverAfterCommitRetry)
            break
        }
        storageFailures++
        activeFailureToken = reportEventFailure(event.eventId, failure, storageFailures)
        delay((250L shl (storageFailures - 1)).coerceAtMost(1000L))
    }
}

private suspend fun WorkbenchSession.applyEventAttempt(event: VerifiedConversationEvent, storageFailures: Int) {
    activeEventApplyCount.update { it + 1 }
    try {
        applyConversationEvent(event)
    } finally {
        activeEventApplyCount.update { (it - 1).coerceAtLeast(0) }
    }
    // 重试时投影可能已推进，仍须补齐落盘和标记。
    if (storageFailures > 0 && event.eventId !in handledEventIds) commitHandledEvent(event.eventId)
}

private fun WorkbenchSession.commitRecoveryToken(
    eventId: String,
    storageFailures: Int,
    activeToken: Long?,
    committed: Boolean,
): Long? {
    val pending = eventCommitFailureNotice
    if (storageFailures > 0) return activeToken ?: pending?.token
    return pending?.takeIf { committed || it.eventId == eventId }?.token
}

// 仅恢复到真实收集到的流健康态；仅当提示令牌仍归属本次事件重试时才清除 notice，绝不误清其他来源的同码故障。
private fun WorkbenchSession.recoverAfterCommitRetry(failureToken: Long?) {
    val authoritativeHealth = observedStreamHealth
        ?: com.openandroidintelligence.conversation.model.StreamHealth.LIVE.takeIf { streamHealthSource == null }
    val ownedNotice = failureToken?.let { token ->
        eventCommitFailureNotice?.takeIf { it.token == token }
    }
    var cleared = false
    mutableState.update { state ->
        // 每次 CAS 重试都重置判定，防止上一轮命中后残留脏布尔值误清其他来源提示。
        cleared = ownedNotice != null && state.notice == ownedNotice.notice
        state.copy(
            streamHealth = authoritativeHealth ?: state.streamHealth,
            notice = if (cleared) null else state.notice,
        )
    }
    if (cleared && eventCommitFailureNotice?.token == failureToken) eventCommitFailureNotice = null
}

private fun WorkbenchSession.reportEventFailure(eventId: String, failure: Throwable, storageFailures: Int): Long? {
    val retryable = failure is java.io.IOException && storageFailures < 4
    val notice = if (failure is java.io.IOException) "LOCAL_SAVE_FAILED:${errorCodeOf(failure)}" else "EVENT_APPLY_FAILED:${errorCodeOf(failure)}"
    val token = if (retryable) {
        if (reportOtherPersistenceFailure(PersistenceFailurePhase.EVENT_COMMIT, failure)) {
            val nextToken = ++persistenceFailureNoticeToken
            eventCommitFailureNotice = EventCommitFailureNotice(nextToken, notice, eventId, storageFailures)
            nextToken
        } else null
    } else {
        eventCommitFailureNotice = null
        null
    }
    mutableState.update { it.copy(
        notice = notice,
        streamHealth = if (retryable) com.openandroidintelligence.conversation.model.StreamHealth.RECONNECTING
            else com.openandroidintelligence.conversation.model.StreamHealth.FAILED) }
    // 仅瞬时存储错误保留同一帧；最多四次，退出界面会取消等待。
    if (!retryable) throw failure
    return token
}

internal suspend fun WorkbenchSession.commitHandledEvent(eventId: String) {
    if (eventId.isNotBlank()) committingEventIds.add(eventId)
    try {
        flushPendingPersistence()
        markEventHandled(eventId)
    } finally {
        committingEventIds.remove(eventId)
    }
}

private suspend fun WorkbenchSession.applyConversationEvent(event: VerifiedConversationEvent) {
    val eventContext = currentCoroutineContext()
    eventContext.ensureActive()
    val eventEpoch = threadEpoch
    if (eventAlreadyHandled(event)) return
    if (event is VerifiedConversationEvent.ConversationsChanged) {
        applyConversationsChanged(event)
        return
    }
    if (!prepareConversationEvent(event, eventEpoch, eventContext)) return
    val turnRevision = generationFactRevision
    // 在持久化发送事实之前校验轮次，不能用本帧写入的关联来确认自己的身份。
    val settlesCurrentTurn = settlesCurrentTurn(event)
    applySendEvent(event)
    eventContext.ensureActive()
    if (!canRouteConversationEvent(eventEpoch)) return
    val currentActiveId = activeThreadId ?: run {
        refreshThreads()
        return
    }
    // 尚未打开会话的事件不能标记为已处理，否则打开后无法重放。
    if (eventAlreadyHandled(event)) return
    val route = ActiveConversationEvent(currentActiveId, eventEpoch, turnRevision, settlesCurrentTurn, eventContext)
    if (!applyActiveConversationEvent(event, route)) return
    GatewayLog.protocolEvidence("T8.event_applied", mapOf("eventId" to event.eventId, "eventType" to event.javaClass.simpleName))
    commitHandledEvent(event.eventId)
}

private fun WorkbenchSession.canRouteConversationEvent(epoch: Long): Boolean = threadEpoch == epoch && !closed && !retiring

private fun WorkbenchSession.eventAlreadyHandled(event: VerifiedConversationEvent): Boolean =
    event.eventId.isNotBlank() && event.eventId in handledEventIds

private suspend fun WorkbenchSession.applyConversationsChanged(event: VerifiedConversationEvent.ConversationsChanged) {
    if (eventAlreadyHandled(event)) return
    if (event.deleted) event.conversationId?.value?.let(::forgetDeletedConversation)
    refreshThreads()
    commitHandledEvent(event.eventId)
}

private fun WorkbenchSession.forgetDeletedConversation(id: String) {
    creationsAwaitingCatalog.remove(scopeFactory() to id)
    deletedThreads.add(id)
    timelineSnapshots.remove(scopeFactory() to id)
    composerDrafts.remove(id)
    removeRecoveredSubmissionsFor(id)
    waitingAttachmentSubmissions.entries.removeAll { it.value.submission.conversationId == id }
    sendAtomsByThread.remove(id)
    turnFailureRows.keys.removeAll { it.first == id }
    executionFacts.keys.removeAll { it.first == id }
    turnFileChanges.removeThread(id)
    provisionalGenerationAliases.keys.removeAll { it.first == id }
    executionStepArrivalOrder.keys.removeAll { it.first == id }
    mirroredArrivalOrder.keys.removeAll { it.first == id }
    if (activeThreadId == id) leaveManagedThread(id)
}

private suspend fun WorkbenchSession.prepareConversationEvent(
    event: VerifiedConversationEvent,
    epoch: Long,
    context: CoroutineContext,
): Boolean {
    val threadId = event.routedThreadId()
    if (threadId in deletedThreads) return false
    if (threadId != null && threadId != activeThreadId) timelineSnapshots.remove(scopeFactory() to threadId)
    return when (event) {
        // 正文或删除事件必须携带会话身份，不能借用当前打开的会话。
        is VerifiedConversationEvent.TimelineUpsert -> threadId != null && !isRemoteBodyDeleted(threadId, event.message)
        is VerifiedConversationEvent.TimelineTombstoned -> threadId != null
        is VerifiedConversationEvent.MessageStatus -> prepareMessageStatus(event, epoch, context)
        else -> true
    }
}

private suspend fun WorkbenchSession.prepareMessageStatus(
    event: VerifiedConversationEvent.MessageStatus,
    epoch: Long,
    context: CoroutineContext,
): Boolean {
    val target = event.conversationId.value
    hydrateSendAtoms(target)
    context.ensureActive()
    val atom = atomsFor(target)[event.clientMessageId.value]
    if (event.revision < (atom?.statusRevision ?: -1L)) return false
    return target != activeThreadId || (threadEpoch == epoch && event.revision > latestStatusRevision(event))
}

internal fun WorkbenchSession.latestStatusRevision(event: VerifiedConversationEvent.MessageStatus): Long = maxOf(
    messageStatusRevisions[event.messageId] ?: -1L,
    messageStatusesByClientId[event.clientMessageId.value]?.revision ?: -1L,
)

internal fun WorkbenchSession.statusGeneration(event: VerifiedConversationEvent.MessageStatus, threadId: String): String? =
    event.generationId ?: messageGenerations[threadId to event.messageId]?.id
        ?: messageGenerations[threadId to event.clientMessageId.value]?.id

internal fun WorkbenchSession.settlesCurrentTurn(event: VerifiedConversationEvent): Boolean = when (event) {
    is VerifiedConversationEvent.MessageStatus -> terminalBelongsToCurrentTurn(
        event.conversationId.value, statusGeneration(event, event.conversationId.value),
        event.clientMessageId.value, event.messageId,
    )
    is VerifiedConversationEvent.GenerationCancelled -> event.conversationId?.value?.let {
        terminalBelongsToCurrentTurn(it, event.generationId)
    } == true
    else -> true
}

private suspend fun WorkbenchSession.applyActiveConversationEvent(event: VerifiedConversationEvent, route: ActiveConversationEvent): Boolean =
    when (event) {
        is VerifiedConversationEvent.TimelineUpsert -> applyTimelineUpsert(event, route)
        is VerifiedConversationEvent.MessageStatus -> applyMessageStatusEvent(event, route)
        else -> {
            publishConversationEvent(event, route)
            true
        }
    }

private fun WorkbenchSession.publishConversationEvent(event: VerifiedConversationEvent, route: ActiveConversationEvent) {
    when (event) {
        is VerifiedConversationEvent.TimelineTombstoned -> applyTimelineTombstone(event, route.threadId)
        is VerifiedConversationEvent.MessageAccepted -> applyMessageAcceptedEvent(event, route.threadId)
        is VerifiedConversationEvent.PendingDeliveryUpdated -> applyPendingDeliveryEvent(event, route.threadId)
        is VerifiedConversationEvent.GenerationCancelled -> applyGenerationCancelledEvent(event, route)
        is VerifiedConversationEvent.ExecutionStepsUpdated, is VerifiedConversationEvent.TurnFileChangesUpdated ->
            applyExecutionProjectionEvent(event, route.threadId)
        is VerifiedConversationEvent.ApprovalRequested, is VerifiedConversationEvent.ApprovalResolved,
        is VerifiedConversationEvent.ApprovalTextFallback -> applyApprovalConversationEvent(event)
        else -> applyConversationCatalogEvent(event, route.threadId)
    }
}

private fun WorkbenchSession.applyExecutionProjectionEvent(event: VerifiedConversationEvent, threadId: String) {
    if (openingHistoryEpoch == threadEpoch) return
    when (event) {
        is VerifiedConversationEvent.ExecutionStepsUpdated -> if (event.conversationId.value == threadId) {
            update { it.copy(timeline = Loadable.Ready(renderTimeline(it.pendingBatch))) }
        }
        is VerifiedConversationEvent.TurnFileChangesUpdated -> if (event.conversationId.value == threadId) {
            update { state ->
                state.copy(
                    timeline = if (state.timeline is Loadable.Ready) {
                        Loadable.Ready(renderTimeline(state.pendingBatch, state.pendingDeliveries))
                    } else state.timeline,
                )
            }
        }
        else -> Unit
    }
}

private fun WorkbenchSession.applyApprovalConversationEvent(event: VerifiedConversationEvent) {
    when (event) {
        is VerifiedConversationEvent.ApprovalRequested -> rememberApprovalRequest(event)
        is VerifiedConversationEvent.ApprovalResolved -> applyApprovalResolution(event)
        is VerifiedConversationEvent.ApprovalTextFallback -> rememberApprovalFallback(event)
        else -> Unit
    }
}

private fun WorkbenchSession.applyConversationCatalogEvent(event: VerifiedConversationEvent, threadId: String) {
    when (event) {
        is VerifiedConversationEvent.TitleUpdated -> applyTitleEvent(event)
        is VerifiedConversationEvent.SnapshotInvalidated -> if (event.conversationId?.value == threadId) reloadTimeline(threadId)
        is VerifiedConversationEvent.CommandResult -> applyCommandResultEvent(event)
        else -> Unit
    }
}

private fun WorkbenchSession.applyTitleEvent(event: VerifiedConversationEvent.TitleUpdated) {
    val threadId = event.conversationId.value
    val cleanTitle = ContextInjectionFilter.sanitizeTitleText(event.newTitle)
    if (cleanTitle.isNotEmpty() && threadId !in userRenamedThreads && threadId == activeThreadId) {
        update { it.copy(activeThreadTitle = cleanTitle) }
    }
    refreshThreads()
}

private fun WorkbenchSession.applyCommandResultEvent(event: VerifiedConversationEvent.CommandResult) {
    if (!isNewConversationCommand(event.command)) return
    if (pendingCreation != null) {
        applyAgentThreadCreation(event)
        return
    }
    if (event.outcome != com.openandroidintelligence.conversation.ports.CommandOutcome.CREATED_CONVERSATION) return
    val source = event.sourceConversationId?.value
    // 超时后迟到的回执仍记录到来源会话，但不能改变用户当前所在会话。
    val abandoned = settledCreations.firstOrNull { settled ->
        event.matchesCreationSource(settled.sourceThreadId, settled.sourceMessageId)
    }
    if (abandoned != null) settledCreations.remove(abandoned)
    if (abandoned == null && (source == null || source == activeThreadId)) {
        event.conversationId?.let { created ->
            rememberCreationReceipt(source, created.value)
            switchToAgentCreatedThread(created.value)
        }
    } else {
        event.conversationId?.let { rememberCreationReceipt(source, it.value) }
        update { it.copy(notice = WorkbenchNotices.Created) }
        refreshThreads()
    }
}

/** 提交成功后登记事件，重放同一帧时跳过。 */
private fun WorkbenchSession.markEventHandled(eventId: String): Boolean {
    if (eventId.isBlank()) return true
    if (!handledEventIds.add(eventId)) return false
    if (handledEventIds.size > MAX_HANDLED_EVENT_IDS) {
        val iterator = handledEventIds.iterator()
        repeat(MAX_HANDLED_EVENT_IDS / 2) {
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }
    return true
}

/** 账号拒绝与设备连接撤销都停止当前订阅；不会在界面层清空账号或凭据。 */
private fun remoteObservationExpired(failure: Throwable): Boolean = failure is RemoteRpcException &&
    failure.code in setOf("ACCOUNT_AUTH_REQUIRED", "TOKEN_EXPIRED", "AUTH_INVALID", "DEVICE_REVOKED", "CONNECTION_REPLACED")
