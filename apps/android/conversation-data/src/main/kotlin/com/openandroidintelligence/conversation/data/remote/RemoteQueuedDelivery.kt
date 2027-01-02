package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationFailureException
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.AgentMessageErrorCode
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.RecoveryDispatch
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteProtocolException
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

private const val ATTACHMENT_MESSAGE_NOT_SENT = "REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:"
private const val SUBMISSION_NOT_SENT = "REMOTE_SUBMISSION_NOT_SENT"
internal const val QUEUE_DISPATCH_DEFERRED = "REMOTE_QUEUE_DISPATCH_DEFERRED"

private val validationErrors = setOf(
    "IMAGE_FORMAT_UNSUPPORTED", "IMAGE_TOO_LARGE", "IMAGE_DIMENSIONS_INVALID",
    "ATTACHMENT_COUNT_EXCEEDED", "MESSAGE_TEXT_TOO_LONG", "IMAGE_ATTACHMENT_UNSUPPORTED",
)

// 数据层只依赖暂存接口。加密存储的损坏异常也通过既有稳定错误码交付。
private val attachmentStateErrors = setOf("ENCRYPTED_ATTACHMENT_CORRUPTED", "REMOTE_ATTACHMENT_SCOPE_CHANGED")

/** 订阅在派发前失败。普通文本保留原始诊断，所有路径都能确认本次尚未发送。 */
internal suspend fun OutgoingMessage.ensureSubmissionFollow(ensureFollow: suspend () -> Unit) {
    val context = currentCoroutineContext()
    try {
        ensureFollow()
    } catch (failure: ConversationFailureException) {
        if (attachmentIds.isEmpty() && context[QueuedSubmission] == null && context[RecoveryDispatch] == null) {
            throw ConversationFailureException(failure.failure, confirmedNotDelivered = true).apply { initCause(failure) }
        }
        throw failure.asUnsentSubmission(SUBMISSION_NOT_SENT)
    } catch (failure: RemoteSessionException) {
        throw failure.asUnsentSubmission(SUBMISSION_NOT_SENT)
    } catch (failure: RemoteProtocolException) {
        throw failure.asUnsentSubmission(SUBMISSION_NOT_SENT)
    } catch (failure: RemoteRpcException) {
        throw failure.asUnsentSubmission(SUBMISSION_NOT_SENT)
    } catch (failure: IOException) {
        throw failure.asUnsentSubmission(SUBMISSION_NOT_SENT)
    }
}

/** 上传结果可能未知，但消息尚未派发，保留旧错误码供原上传重试。 */
internal fun Exception.asUnsentAttachmentMessage(): RemoteSessionException {
    val code = message
    if (code != null && code in validationErrors) return unsentPromptError(code).apply { initCause(this@asUnsentAttachmentMessage) }
    if (code != null && code in attachmentStateErrors) {
        return RemoteSessionException("$ATTACHMENT_MESSAGE_NOT_SENT$code", ConversationFailure(ConversationFailureOrigin.LOCAL, code),
            RemoteDeliveryOutcome.NOT_SENT).apply { initCause(this@asUnsentAttachmentMessage) }
    }
    return asUnsentSubmission("$ATTACHMENT_MESSAGE_NOT_SENT$code")
}

private fun Exception.asUnsentSubmission(code: String) = RemoteSessionException(
    code, (this as? ConversationFailureException)?.failure ?: conversationFailure(), RemoteDeliveryOutcome.NOT_SENT,
).apply { initCause(this@asUnsentSubmission) }

internal val GenerationState.holdsRemoteQueue: Boolean
    get() = this == GenerationState.RUNNING || this == GenerationState.QUEUED || this == GenerationState.OUTCOME_UNKNOWN

/** 历史恢复只处理已保留队首的开流失败，其他异常和取消由调用协程继续处理。 */
internal suspend fun retryRecoveredDeliveries(retry: suspend () -> Unit) {
    try {
        retry()
    } catch (failure: RemoteSessionException) {
        if (!failure.isUnsentSubscription()) throw failure
        val detail = failure.failure
        val code = detail?.code?.takeIf { it.matches(subscriptionDiagnosticCode) } ?: failure.cause?.javaClass?.simpleName
        GatewayLog.w("RemoteQueuedDelivery", "stage=queue.retry origin=${detail?.origin} code=$code")
    }
}

private val subscriptionDiagnosticCode = Regex("[A-Za-z0-9_/-]{1,80}")

private fun RemoteSessionException.isUnsentSubscription(): Boolean =
    deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT && code == SUBMISSION_NOT_SENT

/** 远端只收到一次合并提交，本机队列和回执始终对应各自的原稿。 */
internal data class RemoteSubmission(val message: OutgoingMessage, val drafts: List<OutgoingMessage> = listOf(message)) {
    val key get() = message.clientMessageId.value
}

/** 队首原地保留。一次只允许一个尝试，直到派发、明确失败或主动取消。 */
internal class RemoteDeliveryQueue {
    private var messages = linkedMapOf<String, RemoteSubmission>()
    private var head: QueuedSubmission? = null
    private var preparingDirect: Pair<String, Deferred<MessageAcceptance>>? = null
    private var delayToken: Any? = null
    private var busyRetries = 0

    @Synchronized
    fun pauseBusy(): Pair<Any, Long> {
        val token = Any()
        delayToken = token
        busyRetries = (busyRetries + 1).coerceAtMost(6)
        return token to (1_000L shl (busyRetries - 1))
    }

    @Synchronized
    fun resumeBusy(token: Any? = null): Boolean {
        if (token != null && token !== delayToken) return false
        if (token == null) busyRetries = 0
        delayToken = null
        return true
    }

    /** 首条消息读取附件期间还没有轮次，先占住本会话的发送位置。 */
    @Synchronized
    fun beginDirect(key: String, receipt: Deferred<MessageAcceptance>): Boolean {
        if (preparingDirect != null || messages.isNotEmpty()) return false
        preparingDirect = key to receipt
        return true
    }

    @Synchronized
    fun endDirect() { preparingDirect = null }

    @Synchronized
    fun existingReceipt(key: String): Deferred<MessageAcceptance>? {
        preparingDirect?.takeIf { it.first == key }?.let { return it.second }
        if (key !in messages) return null
        return CompletableDeferred(MessageAcceptance(key, key, delivery = MessageDeliveryMode.QUEUE, authoritative = false))
    }

    @Synchronized
    fun reserve(): QueuedSubmission? {
        if (!canReserve()) return null
        val entry = messages.values.first()
        return QueuedSubmission(entry, this).also { head = it }
    }

    @Synchronized
    fun canReserve(): Boolean = preparingDirect == null && head == null && delayToken == null && messages.isNotEmpty()

    @Synchronized
    fun enqueue(submission: RemoteSubmission, first: Boolean): MessageAcceptance {
        val key = submission.key
        val entry = submission.copy(message = submission.message.copy(delivery = MessageDeliveryMode.NORMAL))
        if (first) messages = linkedMapOf(key to entry).also { it.putAll(messages) }
        else messages.putIfAbsent(key, entry)
        return MessageAcceptance(key, key, delivery = MessageDeliveryMode.QUEUE, authoritative = false)
    }

    @Synchronized
    fun pending(conversationId: String): List<PendingDelivery> {
        // 对外沿用等待列表的语义，准备中的队首暂不展示。暂停派发会恢复原队首。
        val preparing = head?.takeIf { it.isPreparing }?.message?.clientMessageId
        return messages.values.filter { it.message.clientMessageId != preparing }.flatMap { it.drafts }.map {
            PendingDelivery(it.clientMessageId, ConversationId(conversationId), it.text, it.attachmentIds.size, PendingDeliveryState.QUEUED)
        }
    }

    @Synchronized
    fun finish(attempt: QueuedSubmission, remove: Boolean) {
        if (head !== attempt) return
        if (remove) messages.remove(attempt.message.clientMessageId.value)
        head = null
    }
}

/** 队首复用普通发送入口，通过本次预留确认是否已派发。 */
internal class QueuedSubmission(
    val submission: RemoteSubmission, private val queue: RemoteDeliveryQueue,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<QueuedSubmission>
    val message get() = submission.message

    @Volatile
    var isPreparing = false
        private set

    fun beginPreparation() { isPreparing = true }
    fun release() = queue.finish(this, remove = false)
    fun consume() = queue.finish(this, remove = true)

    fun requireIdle(busy: Boolean) {
        if (busy) throw RemoteSessionException(QUEUE_DISPATCH_DEFERRED, deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)
    }
}

private fun Exception.isQueueDispatchDeferred(): Boolean = this is RemoteSessionException && code == QUEUE_DISPATCH_DEFERRED

internal suspend fun drainRemoteDeliveryQueue(
    conversationId: String,
    queue: RemoteDeliveryQueue,
    isBusy: () -> Boolean,
    submit: suspend (String, OutgoingMessage) -> MessageAcceptance,
    reject: suspend (UnsentQueuedAttachment) -> Unit,
) {
    while (!isBusy()) {
        val head = queue.reserve() ?: return
        var handedOff = false
        try {
            withContext(head) {
                submit(conversationId, head.message)
                handedOff = true
            }
            return
        } catch (failure: RemoteSessionException) {
            if (failure.isQueueDispatchDeferred()) continue
            if (!failure.isUnsentAttachment()) throw failure
            head.consume()
            head.submission.drafts.forEach { reject(UnsentQueuedAttachment(conversationId, it, failure)) }
        } finally {
            if (!handedOff) head.release()
        }
    }
}

private fun RemoteSessionException.isUnsentAttachment(): Boolean =
    deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT && (code.startsWith(ATTACHMENT_MESSAGE_NOT_SENT) || code in validationErrors)

internal suspend fun OutgoingMessage.prepareRemoteContent(load: suspend (String) -> List<JsonValue>): List<JsonValue> = buildList {
    if (text.isNotEmpty()) add(obj("type" to "text", "text" to text))
    attachmentIds.forEach { draftId ->
        addAll(prepareAttachment { load(draftId) })
    }
    if (isEmpty()) throw RemoteSessionException("INVALID_MESSAGE")
}

/** 限额查询和附件读取都在提示词派发前，二者失败均不能挂住队首。 */
internal suspend fun <T> prepareAttachment(load: suspend () -> T): T = try {
    load()
} catch (failure: RemoteSessionException) {
    throw failure.asUnsentAttachmentMessage()
} catch (failure: RemoteRpcException) {
    throw failure.asUnsentAttachmentMessage()
} catch (failure: RemoteProtocolException) {
    throw failure.asUnsentAttachmentMessage()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IllegalStateException) {
    if (failure.message !in attachmentStateErrors) throw failure
    throw failure.asUnsentAttachmentMessage()
} catch (failure: IOException) {
    throw failure.asUnsentAttachmentMessage()
}

internal class UnsentQueuedAttachment(
    private val conversationId: String,
    private val message: OutgoingMessage,
    private val failure: RemoteSessionException,
) {
    fun toEvent(occurredAt: Long) = VerifiedConversationEvent.PendingDeliveryUpdated(
        "queue-attachment-not-sent:${message.clientMessageId.value}:${UUID.randomUUID()}", occurredAt,
        PendingDelivery(message.clientMessageId, ConversationId(conversationId), message.text, message.attachmentIds.size,
            PendingDeliveryState.FAILED, SUBMISSION_NOT_SENT, failure = failure.failure ?: failure.conversationFailure()),
    )
}

internal fun OutgoingMessage.queueAdmission(conversationId: String, occurredAt: Long) =
    VerifiedConversationEvent.PendingDeliveryUpdated(
        "queue:${clientMessageId.value}", occurredAt,
        PendingDelivery(clientMessageId, ConversationId(conversationId), text, attachmentIds.size, PendingDeliveryState.QUEUED),
    )

internal enum class IdentityResolution { PROMPT_FINISHED, TURN_ENDED }

internal class PendingTurn(
    val submission: RemoteSubmission,
    val requestGeneration: String,
    val identityReady: CompletableDeferred<IdentityResolution>,
    var awaitingDispatch: Boolean,
    val attemptId: String,
    val queuedHead: QueuedSubmission?,
) {
    val message get() = submission.message
    val members = submission.drafts.map { it.clientMessageId }
    var generation = requestGeneration
    // 只在正文尚未提交时使用，和取消操作一起在会话锁下登记。
    var preparation: Job? = null
    var cancelledBeforeDispatch = false
    // 已退出活跃跟踪，只保留对原轮次迟到终态的关联。
    var awaitingTerminalEvidence = false

    fun provisionalAcceptance() = MessageAcceptance(message.clientMessageId.value, message.clientMessageId.value,
        requestGeneration, message.delivery, authoritative = false)

    fun consumeQueueHead() { queuedHead?.consume() }

    fun canOwn(ended: RemoteFollowTurnEnd): Boolean = !awaitingDispatch &&
        (generation == ended.generationId || requestGeneration == ended.submittedGenerationId)

    fun ownsQueuedDispatch(target: RemoteTimelineProjection): Boolean =
        target.generationId == requestGeneration && target.generationState == GenerationState.QUEUED

    fun shouldDefer(target: RemoteTimelineProjection, cause: Exception): Boolean = awaitingDispatch &&
        (cause.isQueueDispatchDeferred() || !synchronized(target) { ownsQueuedDispatch(target) })

    fun blocksTerminal(target: RemoteTimelineProjection, generationId: String, harness: Boolean): Boolean =
        !awaitingDispatch && (!harness || target.mayOwnTerminal(generation, requestGeneration, generationId))

    fun settleReceipt(target: RemoteTimelineProjection, rejected: PendingTurn?): RemoteTimelineProjection.TerminalReceipt? {
        if (awaitingDispatch && !cancelledBeforeDispatch && this !== rejected) return null
        return target.terminal(generation)
    }

    fun eventId(phase: String, client: ClientMessageId = message.clientMessageId) = "$phase:${client.value}:$attemptId"
}

internal fun RemoteTimelineProjection.stageRemoteTurn(
    submission: RemoteSubmission, lifetime: Job, needsPreparation: Boolean, head: QueuedSubmission?,
): PendingTurn {
    val request = "request:${submission.key}"
    val attempt = UUID.randomUUID().toString()
    // 明确未送达的提交沿用原消息身份，已绑定或结束的轮次需要新身份。
    val generation = if (resolveGeneration(request) != request || terminal(request) != null) "$request:$attempt" else request
    return PendingTurn(submission, generation, CompletableDeferred(lifetime), needsPreparation || head != null, attempt, head)
}

/** 未交给传输的预备轮次只撤销自身，不能结算新到的远端轮次。 */
internal fun PendingTurn.abandonPreparation(target: RemoteTimelineProjection, now: Long) {
    target.userEchoes.discard(requestGeneration)
    identityReady.complete(IdentityResolution.PROMPT_FINISHED)
    if (ownsQueuedDispatch(target)) target.finishSubmission(requestGeneration, GenerationState.FAILED, null, now)
}

internal suspend fun RemoteSessionCarrier.prepareSubmission(sessionId: String) {
    val prepare = promptPreparation ?: return
    try {
        prepare(sessionId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        throw failure.asUnsentSubmission(SUBMISSION_NOT_SENT)
    } catch (failure: IllegalArgumentException) {
        throw failure.asUnsentSubmission(SUBMISSION_NOT_SENT)
    } catch (failure: IOException) {
        throw failure.asUnsentSubmission(SUBMISSION_NOT_SENT)
    }
}

/** 准备请求的超时只影响准备结果。正文尚未派发时解除占位，保留底层诊断和队首换轮信号。 */
private fun PendingTurn.submissionFailure(cause: Exception): Exception {
    if (cause is RemoteSessionException && cause.confirmedNotDelivered) return cause
    if (cause is IllegalStateException && cause.message in attachmentStateErrors) return cause.asUnsentAttachmentMessage()
    return if (awaitingDispatch) cause.asUnsentSubmission(SUBMISSION_NOT_SENT) else cause
}

/** 恢复期派发前的错误交回正在等待的调用者，已发出的请求仍通过原生事件结算。 */
internal suspend fun PendingTurn.runPrompt(
    recovery: RemoteRecoveryDispatch?, settle: suspend (Exception) -> Unit, send: suspend () -> Unit,
) {
    suspend fun fail(cause: Exception) {
        // 切换电脑会取消原通道。此时晚到的传输错误不能再向已关闭仓储发布失败回执。
        currentCoroutineContext().ensureActive()
        val failure = submissionFailure(cause)
        if (recovery?.reject(failure) != true) settle(failure)
    }
    try {
        send()
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        fail(RemoteSessionException("RPC_TIMEOUT").apply { initCause(timeout) })
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        fail(failure)
    } catch (failure: IllegalArgumentException) {
        fail(failure)
    } catch (failure: IOException) {
        fail(failure)
    } catch (failure: ArithmeticException) {
        fail(failure)
    } finally {
        identityReady.complete(IdentityResolution.PROMPT_FINISHED)
        queuedHead?.release()
    }
}

internal suspend fun RemoteSessionCarrier.dispatchSubmission(
    sessionId: String, turn: PendingTurn, content: List<JsonValue>, model: RemoteModelSelection?, preparing: Boolean,
    beforeDispatch: suspend () -> Unit,
): JsonValue {
    val client = turn.message.clientMessageId.value
    val queued = turn.queuedHead != null
    // Harness 和 Codex 在 prompt 内仍有挂起准备，由载体在实际派发前复核。
    if (preparing) {
        return dispatchPrompt(sessionId, client, content, model, beforeDispatch)
    }
    if (queued || backend == "codex") beforeDispatch()
    return prompt(sessionId, client, content, model)
}

internal fun PendingTurn.terminalEvents(
    id: String, terminal: RemoteTimelineProjection.TerminalReceipt, revision: () -> Long, messageId: (String) -> String,
): List<VerifiedConversationEvent> {
    val conversation = ConversationId(id)
    if (terminal.state == GenerationState.CANCELLED) {
        val attachment = message.clientMessageId.takeIf { cancelledBeforeDispatch && message.attachmentIds.isNotEmpty() }
        return listOf(VerifiedConversationEvent.GenerationCancelled(eventId("cancelled"), terminal.occurredAt,
            terminal.generationId, conversation, attachment))
    }
    val status = when (terminal.state) {
        GenerationState.COMPLETED -> AgentMessageStatus.COMPLETED
        GenerationState.FAILED -> AgentMessageStatus.FAILED
        else -> return emptyList()
    }
    val statusRevision = revision()
    return members.map { member ->
        VerifiedConversationEvent.MessageStatus(eventId("terminal", member), terminal.occurredAt, conversation,
            messageId(member.value), member, status, statusRevision,
            if (status == AgentMessageStatus.FAILED) AgentMessageErrorCode.AGENT_REQUEST_FAILED else null,
            terminal.generationId, terminal.failure)
    }
}

internal class RemotePromptReceipt(private val result: JsonValue) {
    private val turn = result.at("turn")
    private val stopReason = result.text("stopReason")
    private val rejected = result.flag("accepted") == false
    val accepted get() = !rejected
    val generation = turn?.nonBlankText("id") ?: result.nonBlankText("generationId") ?: result.nonBlankText("turnId")
    val terminalState = when {
        rejected && stopReason == "cancelled" -> GenerationState.CANCELLED
        stopReason == "error" || turn?.text("status") == "failed" -> GenerationState.FAILED
        else -> null
    }
    val failure get() = if (terminalState == GenerationState.FAILED) remoteConversationFailure(turn ?: result) else null
    val codexUserItem: String? get() = turn?.takeIf { it.text("id") != null }?.array("items").orEmpty()
        .singleOrNull { it.text("type") == "userMessage" && !RemoteBodyVisibility.isHidden(it) }?.nonBlankText("id")

    init {
        if (rejected && stopReason != "cancelled") {
            throw RemoteSessionException("REMOTE_PROMPT_NOT_ACCEPTED", remoteConversationFailure(result), RemoteDeliveryOutcome.REJECTED)
        }
    }
}

internal class RemotePromptFailure(val detail: ConversationFailure, val rejected: Boolean, val code: String)

private val hostDeliveryUnknown = setOf("CODEX_REQUEST_TIMEOUT", "RPC_TIMEOUT", "OUTCOME_UNKNOWN", "TRANSPORT_CLOSED")

/** 创建和发送共享同一条判定。电脑报告超时也可能包装成拒绝，须同时核对外层和上游原因。 */
internal fun Exception.definitelyRejected(outcome: RemoteDeliveryOutcome?, detail: ConversationFailure?): Boolean {
    val code = when (this) {
        is RemoteRpcException -> code
        is RemoteSessionException -> code
        else -> return false
    }
    return outcome == RemoteDeliveryOutcome.REJECTED && code !in hostDeliveryUnknown && detail?.code !in hostDeliveryUnknown
}

internal fun Exception.promptFailure(): RemotePromptFailure {
    val detail = conversationFailure() ?: ConversationFailure(ConversationFailureOrigin.UNKNOWN)
    val outcome = when (this) {
        is RemoteRpcException -> promptDeliveryOutcome()
        is RemoteSessionException -> deliveryOutcome
        else -> null
    }
    return when {
        outcome == RemoteDeliveryOutcome.NOT_SENT -> RemotePromptFailure(detail, true, SUBMISSION_NOT_SENT)
        definitelyRejected(outcome, detail) -> RemotePromptFailure(detail, true, "REMOTE_SUBMISSION_REJECTED")
        else -> RemotePromptFailure(detail, false, "REMOTE_SUBMISSION_OUTCOME_UNKNOWN")
    }
}

private fun RemoteRpcException.promptDeliveryOutcome(): RemoteDeliveryOutcome? =
    deliveryOutcome.takeIf { origin == RemoteRpcFailureOrigin.REMOTE || it != RemoteDeliveryOutcome.REJECTED }

/** 已进入传输且没有明确回执时保留原消息身份。 */
internal fun PendingTurn.deliveryFailures(id: String, failure: RemotePromptFailure, generationId: String, time: Long) = submission.drafts.map { draft ->
    val member = draft.clientMessageId
    val phase = if (failure.rejected) "rejected" else "unknown"
    val state = if (failure.rejected) PendingDeliveryState.FAILED else PendingDeliveryState.OUTCOME_UNKNOWN
    VerifiedConversationEvent.PendingDeliveryUpdated(eventId(phase, member), time,
        PendingDelivery(member, ConversationId(id), draft.text, draft.attachmentIds.size, state, failure.code, generationId, failure.detail))
}
