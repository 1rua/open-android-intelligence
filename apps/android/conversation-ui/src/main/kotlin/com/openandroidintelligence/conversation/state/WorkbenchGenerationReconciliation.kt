package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.GenerationSnapshot
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.ui.resources.R as UiR
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** 记下轮次首次关联到的本机请求，防止旧身份被下一次发送继承。 */
internal data class ObservedGeneration(val id: String, val epoch: Long, val clients: Set<String>)

/** 停止请求与宿主终态可以乱序到达，保留等待停止结果时收到的可信回执。 */
internal class PendingCancellation(val factRevision: Long) {
    var terminalReceipt: VerifiedConversationEvent.MessageStatus? = null
    var trackerTerminal: GenerationState? = null
    var trackerFailure: ConversationFailure? = null

    fun observe(snapshot: GenerationSnapshot) {
        if (!snapshot.state.isTurnTerminal()) return
        trackerTerminal = snapshot.state
        trackerFailure = snapshot.failure
    }

    fun resolve(outcome: CancelGenerationOutcome, confirmed: Boolean): GenerationState = when {
        confirmed -> GenerationState.CANCELLED
        terminalReceipt?.status == AgentMessageStatus.FAILED -> GenerationState.FAILED
        terminalReceipt?.status == AgentMessageStatus.COMPLETED -> GenerationState.COMPLETED
        trackerTerminal != null -> requireNotNull(trackerTerminal)
        outcome == CancelGenerationOutcome.ALREADY_COMPLETED -> GenerationState.COMPLETED
        outcome == CancelGenerationOutcome.REQUESTED -> GenerationState.CANCEL_REQUESTED
        outcome == CancelGenerationOutcome.UNSUPPORTED -> GenerationState.UNSUPPORTED
        else -> GenerationState.OUTCOME_UNKNOWN
    }
}

internal fun GenerationState.isTurnTerminal(): Boolean =
    this == GenerationState.COMPLETED || this == GenerationState.CANCELLED || this == GenerationState.FAILED

internal fun GenerationSnapshot.terminalStillApplies(latest: GenerationSnapshot, generationId: String?): Boolean {
    if (latest.conversationId != conversationId) return false
    // 仓储清除活动身份后，已经收到的同轮终态仍然有效。
    return if (latest.generationId != null) latest.generationId == generationId
    else latest.state == GenerationState.IDLE || latest.state == state
}

/** 只有用户消息上的明确终态才能补齐历史丢失的轮次回执。 */
internal fun TimelineMessage.recoveredGenerationTerminal(): GenerationState? {
    if (sender != "user" || isDeleted) return null
    return when (state.lowercase()) {
        AgentMessageStatus.COMPLETED.wireValue -> GenerationState.COMPLETED
        AgentMessageStatus.FAILED.wireValue -> GenerationState.FAILED
        "cancelled" -> GenerationState.CANCELLED
        else -> null
    }
}

internal fun WorkbenchTimelineEvents.finishStreamingMessages(
    messages: MutableMap<String, TimelineMessage>,
    generationId: String?,
    terminal: GenerationState,
    includesLegacyStream: Boolean,
) {
    val removeProgress = terminal == GenerationState.COMPLETED && messages.values.hasConfirmedReply(generationId)
    val settledState = when (terminal) {
        GenerationState.CANCELLED -> "CANCELLED"
        GenerationState.FAILED -> "FAILED"
        else -> "CONFIRMED"
    }
    messages.values.filter { it.isStreamInGeneration(generationId, includesLegacyStream) }.forEach { row ->
        if (removeProgress) removeMessage(row.id)
        else messages[row.id] = row.copy(state = settledState)
    }
}

private fun TimelineMessage.isStreamInGeneration(id: String?, includesLegacyStream: Boolean): Boolean =
    sender == "assistant" && state == "STREAMING" && (generationId?.let { it == id } ?: includesLegacyStream)

private fun Collection<TimelineMessage>.hasConfirmedReply(generationId: String?): Boolean = generationId != null && any {
    it.sender == "assistant" && it.state == "CONFIRMED" && it.generationId == generationId && !it.isFailureDiagnostic()
}

internal fun TimelineMessage.isFailureDiagnostic(): Boolean =
    failure != null && bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && parts.isEmpty() &&
        sender == "assistant" && !hasExecutionSteps && !hasReasoningSteps

/** 保证取消结果只能结算发出请求时捕获的会话与轮次。 */
internal data class CancellationTarget(val threadId: String, val generationId: String, val epoch: Long) {
    fun stillTrackedBy(tracker: GenerationTracker?): Boolean {
        val source = tracker?.generationSnapshot
        val snapshot = source?.value
        if (snapshot?.isUnboundIdle() == true) return true
        if (snapshot != null && snapshot.conversationId != threadId) return false
        val id = if (source == null) tracker?.generationId?.value else snapshot?.generationId
        return id == null || id == generationId
    }

    fun ownsResult(
        closed: Boolean, activeThreadId: String?, threadEpoch: Long, revision: Long,
        tracker: GenerationTracker?, pending: PendingCancellation,
    ): Boolean = !closed && activeThreadId == threadId && threadEpoch == epoch &&
        revision == pending.factRevision && stillTrackedBy(tracker)

    suspend fun request(repository: ConversationRepository): CancelGenerationResult = runCatching {
        val requestId = "req_" + UUID.randomUUID().toString().replace("-", "")
        repository.cancelGeneration(threadId, generationId, requestId)
    }.getOrElse { failure ->
        failure.rethrowIfUnrecoverable()
        CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN, errorCodeOf(failure))
    }
}

private fun Throwable.rethrowIfUnrecoverable() {
    if (this is CancellationException || this !is Exception) throw this
}

internal val CancelGenerationResult.lostTargetIdentity: Boolean
    get() = outcome == CancelGenerationOutcome.OUTCOME_UNKNOWN &&
        (message == "STALE_GENERATION" || message?.substringAfterLast(':') == "NO_GENERATION")

/** 停止结果只用本地资源生成提示，仓储的诊断详情留在状态处理内部。 */
internal fun CancelGenerationResult.noticeAfter(
    generation: GenerationState, previous: String?, resolveText: (Int) -> String?,
): String? = when (generation) {
    GenerationState.CANCELLED -> UiR.string.conv_composer_generation_cancelled
        .takeIf { outcome == CancelGenerationOutcome.CANCELLED && !message.isNullOrBlank() }
        ?.let(resolveText)
    GenerationState.COMPLETED -> null
    GenerationState.UNSUPPORTED -> resolveText(UiR.string.conv_composer_generation_stop_unsupported)
    GenerationState.OUTCOME_UNKNOWN -> if (lostTargetIdentity || outcome == CancelGenerationOutcome.REQUESTED) previous
        else resolveText(UiR.string.conv_state_outcome_unknown)
    else -> previous
}

/** 宿主确认空闲或切换轮次后，旧轮次的正文不能恢复停止按钮，终态回执仍可结算。 */
internal class InactiveGenerationProgress {
    private val ids = LinkedHashSet<Pair<String, String>>()

    @Synchronized fun record(threadId: String, previous: String?, current: String?) {
        if (previous == null || previous == current) return
        ids += threadId to previous
        if (ids.size > 4096) ids.remove(ids.first())
    }

    @Synchronized fun contains(threadId: String, generationId: String?): Boolean = generationId != null && threadId to generationId in ids
}

internal fun GenerationSnapshot.observedState(
    pending: PendingCancellation?, cancelled: Boolean, authoritative: Boolean,
): GenerationState = when {
    cancelled -> GenerationState.CANCELLED
    pending == null -> state
    // 旧端口分别发布 ID 与状态，失败信号仍需等同轮回执核实。
    state == GenerationState.FAILED && !authoritative -> GenerationState.CANCEL_REQUESTED
    state.isTurnTerminal() -> state
    else -> GenerationState.CANCEL_REQUESTED
}

internal fun GenerationSnapshot.isIdleOrTerminal(): Boolean = state == GenerationState.IDLE || state.isTurnTerminal()

internal fun GenerationSnapshot.isIdleFor(threadId: String): Boolean =
    idleConfirmed && conversationId == threadId && generationId == null && state == GenerationState.IDLE

/** 宿主可能先公布新轮终态，同样可以隔离上一轮的流式分片。 */
internal fun GenerationSnapshot.confirmsGenerationChange(threadId: String): Boolean =
    conversationId == threadId && (isIdleFor(threadId) || generationId != null && state.confirmsTurnIdentity())

private fun GenerationState.confirmsTurnIdentity(): Boolean = isActiveTrackedTurn() || isTurnTerminal()

internal fun GenerationState.isActiveTrackedTurn(): Boolean = isTurnProgress() || this == GenerationState.CANCEL_REQUESTED

/** 没有快照流的旧仓储仍可用已经核对身份的历史终态收尾。 */
internal fun GenerationSnapshot.isStillPublishable(latest: GenerationSnapshot?): Boolean = when {
    latest == this -> true
    state.isTurnTerminal() -> latest == null || terminalStillApplies(latest, generationId)
    else -> false
}

/** 宿主确认为空闲后，早到的正文可展示，生成控制等待同会话的运行快照。 */
internal fun TimelineMessage.canAdvanceGeneration(snapshot: GenerationSnapshot?, threadId: String): Boolean {
    val current = snapshot?.takeIf { it.conversationId == threadId } ?: return true
    if (isAssistantStream() && current.isIdleFor(threadId)) return false
    val activeId = current.generationId.takeIf { current.state.isActiveTrackedTurn() }
    return generationId == null || activeId == null || activeId == generationId
}

/** 解绑只撤掉观察来源。请求自身仍持有发出时的目标身份。 */
private fun GenerationSnapshot.isUnboundIdle(): Boolean =
    conversationId == null && generationId == null && state == GenerationState.IDLE

internal fun GenerationState.preservesOutcomeWhenTrackerIsIdle(awaitingCancel: Boolean, unconfirmedCancel: Boolean): Boolean =
    when (this) {
        GenerationState.CANCEL_REQUESTED -> awaitingCancel
        GenerationState.OUTCOME_UNKNOWN -> !unconfirmedCancel
        else -> isTurnTerminal()
    }

internal fun selectHistoryGeneration(
    current: GenerationState, tracked: GenerationState?, terminal: GenerationState?, hasStreaming: Boolean,
    awaitingSameCancellation: Boolean,
): GenerationState = when {
    terminal != null -> terminal
    current.isTurnTerminal() || current == GenerationState.CANCEL_REQUESTED -> current
    current.keepsUnconfirmedStop(awaitingSameCancellation, tracked) -> current
    tracked != null && !tracked.isIdleOrTerminal() -> tracked
    hasStreaming && current != GenerationState.OUTCOME_UNKNOWN -> GenerationState.RUNNING
    else -> current
}

/** 本地历史仍可读到停止前的同轮状态，等待宿主补回结果。 */
private fun GenerationState.keepsUnconfirmedStop(sameTurn: Boolean, tracked: GenerationState?): Boolean =
    this == GenerationState.OUTCOME_UNKNOWN && sameTurn && tracked?.isActiveTrackedTurn() == true

private fun GenerationState.isIdleOrTerminal(): Boolean = this == GenerationState.IDLE || isTurnTerminal()

/** 历史补偿只读取完整宿主快照上的用户终态，工具与助手消息均不能结束轮次。 */
internal fun List<TimelineMessage>.terminalRowFor(threadId: String, generationId: String): TimelineMessage? =
    lastOrNull {
        it.generationId == generationId && (it.conversationId?.value ?: threadId) == threadId &&
            it.recoveredGenerationTerminal() != null
    }

internal fun GenerationTracker.historyObservation(threadId: String): GenerationSnapshot? {
    val snapshot = generationSnapshot?.value
    if (snapshot != null) return snapshot.takeIf { it.conversationId == threadId }
    return GenerationSnapshot(generationId.value, generationState?.value ?: GenerationState.IDLE, threadId)
}

/** 开流失败时队首仍在等待，详细诊断留在日志。 */
internal fun Exception.queueDrainNotice(resolveText: (Int) -> String?): String? {
    val code = errorCodeOf(this).takeIf { it.matches(queueDiagnosticCode) } ?: javaClass.simpleName
    GatewayLog.w("OaiWorkbench", "stage=queue.drain code=$code")
    val resource = if (code == "REMOTE_SUBMISSION_NOT_SENT") UiR.string.conv_state_stream_disconnected
        else UiR.string.conv_composer_delivery_failed
    return resolveText(resource)
}

private val queueDiagnosticCode = Regex("[A-Za-z0-9_/-]{1,80}")

/** 读取失败时保留已有排队消息，由调度器继续对账。 */
internal suspend fun ConversationRepository.readPendingDeliveries(threadId: String): List<PendingDelivery>? = runCatching {
    pendingDeliveries(threadId)
}.getOrElse { failure ->
    failure.rethrowIfUnrecoverable()
    GatewayLog.w("OaiWorkbench", "stage=queue.read code=${failure.javaClass.simpleName}")
    null
}

/** 老仓储只有状态流，仍按原有方式读取，身份清空不能单独构成终态。 */
internal fun GenerationTracker.observations(): Flow<GenerationSnapshot>? = generationSnapshot ?: generationState?.map {
    GenerationSnapshot(generationId.value, it)
}

/** 断开期间取消结果只能由原回执或重连后的宿主事实确认。 */
internal fun GenerationState.withStopConnection(online: Boolean): GenerationState =
    if (!online && this == GenerationState.CANCEL_REQUESTED) GenerationState.OUTCOME_UNKNOWN else this

internal fun WorkbenchUiState.withStopConnection(online: Boolean): WorkbenchUiState =
    copy(generation = generation.withStopConnection(online))

internal fun GenerationTracker?.capturedStopId(snapshot: GenerationSnapshot?): String? =
    if (snapshot == null) this?.generationId?.value else snapshot.generationId
