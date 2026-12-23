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
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/** 宿主为这两个后端的存档读取提供独立授权。 */
internal val RemoteSessionCarrier.canReadHistoryAfterOwnershipDenied: Boolean
    get() = backend == "pi" || backend == "antigravity"

/** 同一会话共享一次开流，释放时只移除对应的绑定。 */
internal class RemoteFollowBindings(private val scope: CoroutineScope) {
    class Binding {
        val ready = CompletableDeferred<Unit>()
        lateinit var job: Job
    }

    private val sessions = ConcurrentHashMap<String, Binding>()

    suspend fun awaitOpen(id: String, allowHistoryWithoutFollow: Boolean, follow: suspend (Binding) -> Unit) {
        val binding = sessions.computeIfAbsent(id) {
            val next = Binding()
            next.job = scope.launch(start = CoroutineStart.LAZY) { follow(next) }
            next.job.invokeOnCompletion { cause -> if (cause != null) next.ready.completeExceptionally(cause) }
            next
        }
        binding.job.start()
        if (binding.job.isCancelled && !binding.ready.isCompleted) {
            binding.ready.cancel()
            release(id, binding)
        }
        try {
            binding.ready.await()
        } catch (failure: ConversationFailureException) {
            if (!allowHistoryWithoutFollow || failure.cause !is FollowOwnershipDenied) throw failure
            GatewayLog.w("RemoteSessionHistory", "stage=stream.open origin=REMOTE code=CURSOR_SESSION_OWNED")
        }
    }

    fun release(id: String, binding: Binding) {
        sessions.remove(id, binding)
    }
}

internal class FollowOwnershipDenied(
    val rejection: RemoteRpcException,
) : IllegalStateException(rejection.code, rejection)

internal class LocalCommitExhausted(cause: java.io.IOException) : java.io.IOException("REMOTE_LOCAL_COMMIT_FAILED", cause)

/** 本地存储重试耗尽、订阅超量或被宿主拒绝时，下次历史请求可重新开流。 */
internal fun Exception?.canReopenFollow(): Boolean =
    this is LocalCommitExhausted || this is FollowOwnershipDenied || this is RemoteRpcException && origin == RemoteRpcFailureOrigin.LOCAL &&
        code == "EVENT_DELIVERY_FAILED" && deliveryOutcome == RemoteDeliveryOutcome.UNKNOWN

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
    if (questions != null && ended == null && generationState == GenerationState.RUNNING) {
        questionTurn()?.let { questions.bindTurn(id, it) }
    }
    return (decoded + placeApprovalEvents(frame, approvals)) to ended
}

internal data class FollowQuestionProjection(val started: Boolean, val events: List<VerifiedConversationEvent>)

internal fun RemoteTimelineProjection.projectFollowQuestion(
    id: String, update: RemoteQuestionUpdate, questions: RemoteQuestionInbox, clock: () -> Long, isCursor: Boolean,
): FollowQuestionProjection {
    val turn = questionTurn()
    var events = emptyList<VerifiedConversationEvent>()
    val offered = questions.accept(id, update, turn) {
        // 宿主恢复的迟答属于此前的轮次，不切开当前正在执行的步骤。
        if (update is RemoteQuestionUpdate.Present && update.nextTurn) return@accept null
        val boundary = freezeDecisionBoundary(clock())
        events = boundary.events
        boundary.anchorId
    }
    // 接管时问卷可能是当前轮次的第一帧，后续终态再确认轮次身份。
    val started = offered && turn == null && isCursor
    if (started) questions.bindTurn(id, markAcpQuestionRequested())
    return FollowQuestionProjection(started, events)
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

internal fun Exception.followFailure(): ConversationFailure {
    if (this is FollowOwnershipDenied) return rejection.followFailure().copy(code = rejection.code)
    if (this is RemoteRpcException && origin == RemoteRpcFailureOrigin.LOCAL_TRANSPORT && code == "RPC_TIMEOUT") {
        return ConversationFailure(ConversationFailureOrigin.UNKNOWN, code)
    }
    return conversationFailure() ?: ConversationFailure(ConversationFailureOrigin.UNKNOWN)
}

/** 只合并显示内容，从会话提示文本绝不推导轮次归属或执行结果。 */
internal fun ConversationFailure.containsNotice(notice: ConversationFailure): Boolean {
    val text = notice.message ?: notice.rawText ?: return false
    return text == message || text == rawText || text == details
}
