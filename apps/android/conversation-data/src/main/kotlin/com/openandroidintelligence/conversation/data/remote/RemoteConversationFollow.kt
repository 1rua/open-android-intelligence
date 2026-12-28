package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureException
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 宿主为这两个后端的存档读取提供独立授权。 */
internal val RemoteSessionCarrier.canReadHistoryAfterOwnershipDenied: Boolean
    get() = backend == "pi" || backend == "antigravity"

/** 同一会话共享一次开流，释放时只移除对应的绑定。 */
internal class RemoteFollowBindings(private val scope: CoroutineScope) {
    class Binding(val retryDelay: Long) {
        val ready = CompletableDeferred<Unit>()
        val retryNow = CompletableDeferred<Unit>()
        lateinit var job: Job
        private var readyAt = 0L
        var receivedData = false

        fun opened() { readyAt = System.nanoTime() }
        fun wasStable() = receivedData || System.nanoTime() - readyAt >= 2_000_000_000L

        suspend fun awaitRetry() {
            if (retryDelay > 0) withTimeoutOrNull(retryDelay) { retryNow.await() }
        }
    }

    private val monitor = Any()
    private val sessions = mutableMapOf<String, Binding>()
    private val failures = mutableMapOf<String, Int>()
    private val immediateRecovery = mutableSetOf<String>()

    suspend fun awaitOpen(id: String, allowHistoryWithoutFollow: Boolean, follow: suspend (Binding) -> Unit) {
        val binding = synchronized(monitor) {
            sessions[id] ?: Binding(retryDelay(id)).also { next ->
                sessions[id] = next
                next.job = scope.launch(start = CoroutineStart.LAZY) { follow(next) }
                next.job.invokeOnCompletion { cause ->
                    if (cause != null) {
                        release(id, next)
                        next.ready.completeExceptionally(cause)
                    }
                }
            }
        }
        binding.job.start()
        try {
            binding.ready.await()
        } catch (failure: ConversationFailureException) {
            if (!allowHistoryWithoutFollow || failure.cause !is FollowOwnershipDenied) throw failure
            GatewayLog.w("RemoteSessionHistory", "stage=stream.open origin=REMOTE code=CURSOR_SESSION_OWNED")
        }
    }

    private fun retryDelay(id: String): Long = failures[id]?.takeIf { it > 0 }?.let { 250L shl (it - 1) } ?: 0L

    fun selected(id: String) {
        // 切回会话时中断等待，唤醒订阅的动作放在锁外。
        val binding = synchronized(monitor) {
            failures.remove(id)
            sessions[id]
        }
        binding?.retryNow?.complete(Unit)
    }

    fun release(id: String, binding: Binding, failed: Boolean = false) = synchronized(monitor) {
        if (sessions[id] !== binding) return@synchronized
        sessions.remove(id)
        // 仅收到就绪帧不能证明订阅稳定。首次断流可以立即恢复，连续早退才逐档退避。
        when {
            !failed -> failures.remove(id)
            binding.ready.isCompleted -> {
                immediateRecovery.add(id)
                val previous = if (binding.wasStable()) null else failures[id]
                failures[id] = ((previous ?: -1) + 1).coerceAtMost(4)
            }
            immediateRecovery.remove(id) -> failures.remove(id)
            else -> failures[id] = ((failures[id] ?: 0) + 1).coerceAtMost(4)
        }
    }
}

internal class FollowOwnershipDenied(
    val rejection: RemoteRpcException,
) : IllegalStateException(rejection.code, rejection)

internal class LocalCommitExhausted(cause: java.io.IOException) : java.io.IOException("REMOTE_LOCAL_COMMIT_FAILED", cause)

private val closedTransports = setOf("TRANSPORT_CLOSED", "RTC_CLOSED", "WS_CLOSED", "NOISE_HANDSHAKE_FAILED", "REMOTE_CHANNEL_CLOSED")

/** 本地传输层也会报告单次 RPC 超时。只有确证连接中断才显示断连。 */
internal fun Throwable.isFollowTransportFailure(): Boolean = when (this) {
    is RemoteRpcException -> origin == RemoteRpcFailureOrigin.LOCAL_TRANSPORT && code in closedTransports
    is RemoteSessionException -> failure?.origin == ConversationFailureOrigin.LOCAL_TRANSPORT && failure.code in closedTransports ||
        failure == null && code == "REMOTE_CHANNEL_CLOSED"
    else -> false
}

/** 仅接收认证 RPC 在开流阶段返回的拒绝，投影或实时帧中的同名错误不参与历史降级。 */
internal fun Flow<RemoteFollowFrame>.withOpeningOwnershipFailure(
    ready: Deferred<Unit>,
): Flow<RemoteFollowFrame> = catch { cause ->
    if (!ready.isCompleted && cause is RemoteRpcException && cause.origin == RemoteRpcFailureOrigin.REMOTE &&
        cause.deliveryOutcome == RemoteDeliveryOutcome.REJECTED && cause.code == "CURSOR_SESSION_OWNED"
    ) throw FollowOwnershipDenied(cause)
    throw cause
}

internal data class RemoteFollowTurnEnd(
    val generationId: String,
    val submittedGenerationId: String?,
    val newTerminal: Boolean,
)

internal fun RemoteTimelineProjection.projectFollowFrame(
    id: String, frame: JsonValue, approvals: List<VerifiedConversationEvent>, questions: RemoteQuestionInbox?,
): Pair<List<VerifiedConversationEvent>, RemoteFollowTurnEnd?> {
    val (decoded, ended) = applyFollowFrame(frame, approvals)
    // 迟到的旧轮终态只结束显式绑定该轮的邀请，不能改变当前运行轮次或关闭尚未绑定的卡片。
    if (ended == null && backend != "harness") terminalGeneration?.let { (turn, state) ->
        questions?.endTurn(id, turn, cancelled = state == GenerationState.CANCELLED, includeUnbound = false)
    }
    if (questions != null && ended == null && generationState == GenerationState.RUNNING) {
        questionTurn()?.let { questions.bindTurn(id, it) }
    }
    return (decoded + placeApprovalEvents(frame, approvals)) to ended
}

internal data class FollowQuestionProjection(val started: Boolean, val events: List<VerifiedConversationEvent>)

internal fun RemoteTimelineProjection.projectFollowQuestion(
    id: String, update: RemoteQuestionUpdate, questions: RemoteQuestionInbox, clock: () -> Long, isCursor: Boolean,
): FollowQuestionProjection {
    val explicit = (update as? RemoteQuestionUpdate.Present)?.turnId
    val active = questionTurn()
    val turn = explicit ?: active
    if (explicit != null && terminal(explicit) != null) return FollowQuestionProjection(false, emptyList())
    var events = emptyList<VerifiedConversationEvent>()
    val offered = questions.accept(id, update, turn) {
        // 宿主恢复的迟答属于此前的轮次，不切开当前正在执行的步骤。
        if (update is RemoteQuestionUpdate.Present && update.nextTurn) return@accept null
        val boundary = freezeDecisionBoundary(clock())
        events = boundary.events
        boundary.anchorId
    }
    // 接管时问卷可能是当前轮次的第一帧，后续终态再确认轮次身份。
    val started = offered && active == null && bindFirstQuestion(id, explicit, questions, isCursor)
    return FollowQuestionProjection(started, events)
}

private fun RemoteTimelineProjection.bindFirstQuestion(
    id: String, turnId: String?, questions: RemoteQuestionInbox, isCursor: Boolean,
): Boolean {
    when {
        turnId != null -> confirmGeneration(turnId)
        isCursor -> questions.bindTurn(id, markAcpQuestionRequested())
        else -> return false
    }
    return true
}

private fun RemoteTimelineProjection.placeApprovalEvents(
    frame: JsonValue, events: List<VerifiedConversationEvent>,
): List<VerifiedConversationEvent> {
    val decision = events.firstOrNull(VerifiedConversationEvent::isApprovalDecision) ?: return events
    val boundary = freezeDecisionBoundary(decision.occurredAt, frame.at("params")?.let(::explicitTurn) ?: generationId)
    val anchor = boundary.anchorId ?: return events
    return boundary.events + events.map { event ->
        when (event) {
            is VerifiedConversationEvent.ApprovalRequested -> event.copy(request = event.request.copy(anchorMessageId = anchor))
            is VerifiedConversationEvent.ApprovalTextFallback -> event.copy(anchorMessageId = anchor)
            else -> event
        }
    }
}

private fun VerifiedConversationEvent.isApprovalDecision(): Boolean =
    this is VerifiedConversationEvent.ApprovalRequested || this is VerifiedConversationEvent.ApprovalTextFallback

internal fun RemoteTimelineProjection.applyFollowFrame(
    frame: JsonValue,
    approvals: List<VerifiedConversationEvent>,
): Pair<List<VerifiedConversationEvent>, RemoteFollowTurnEnd?> {
    val previous = generationId
    val wasTerminal = previous?.let(::terminal) != null
    val decoded = accept(frame)
    if (approvals.any(VerifiedConversationEvent::isApprovalDecision)) {
        markApprovalRequested()
    }
    val ended = terminalGeneration?.first?.takeIf { it == generationId }?.let { id ->
        val alias = previous?.takeIf { it != id && resolveGeneration(it) == id }
        RemoteFollowTurnEnd(id, alias ?: submittedGenerationId, !wasTerminal || id != previous)
    }
    return decoded to ended
}

internal fun JsonValue.isAcpTurnUpdate(): Boolean {
    if (text("method") != "session/update") return false
    val params = at("params") ?: return false
    val update = params.at("update") ?: params
    return (update.text("sessionUpdate") ?: update.text("type")) in setOf(
        "user_message_chunk", "agent_message_chunk", "agent_message", "agent_thought_chunk", "agent_thought",
        "tool_call", "tool_call_update", "prompt_completed", "prompt_failed",
    )
}

internal fun JsonValue.sessionErrorArgs(sessionId: String): List<JsonValue>? {
    if (text("type") != "emit" || text("event") != "api-session/error") return null
    return array("args")?.takeIf { it.firstOrNull()?.stringValue() == sessionId }
}

internal fun Throwable.followFailure(): ConversationFailure {
    if (this is FollowOwnershipDenied) return rejection.followFailure().copy(code = rejection.code)
    if (this is LocalCommitExhausted) return ConversationFailure(ConversationFailureOrigin.LOCAL, "LOCAL_SAVE_FAILED")
    return conversationFailure() ?: ConversationFailure(ConversationFailureOrigin.UNKNOWN)
}

/** 只合并显示内容，从会话提示文本绝不推导轮次归属或执行结果。 */
internal fun ConversationFailure.containsNotice(notice: ConversationFailure): Boolean {
    val text = notice.message ?: notice.rawText ?: return false
    return text == message || text == rawText || text == details
}
