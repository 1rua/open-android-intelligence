package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailureException
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteProtocolException
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

private const val ATTACHMENT_MESSAGE_NOT_SENT = "REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:"
private const val SUBMISSION_NOT_SENT = "REMOTE_SUBMISSION_NOT_SENT"

/** 队首重发复用普通发送入口，在当前协程标识此次开流失败可安全保留队首。 */
private class QueuedSubmission : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<QueuedSubmission>
}

/** 普通文本保留订阅失败的原始诊断，队列和附件需要确认尚未派发。 */
internal suspend fun OutgoingMessage.ensureSubmissionFollow(ensureFollow: suspend () -> Unit) {
    if (attachmentIds.isEmpty() && currentCoroutineContext()[QueuedSubmission] == null) return ensureFollow()
    try {
        ensureFollow()
    } catch (failure: ConversationFailureException) {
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
internal fun Exception.asUnsentAttachmentMessage(): RemoteSessionException =
    asUnsentSubmission("$ATTACHMENT_MESSAGE_NOT_SENT$message")

private fun Exception.asUnsentSubmission(code: String) = RemoteSessionException(
    code, (this as? ConversationFailureException)?.failure ?: conversationFailure(), RemoteDeliveryOutcome.NOT_SENT,
).apply { initCause(this@asUnsentSubmission) }

private val generationsHoldingQueue = setOf(GenerationState.RUNNING, GenerationState.QUEUED, GenerationState.OUTCOME_UNKNOWN)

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

/** 调用方按会话持有队列锁，订阅失败时保留队首，附件准备失败时只结算该条。 */
internal suspend fun drainRemoteDeliveryQueue(
    conversationId: String,
    queue: LinkedHashMap<String, OutgoingMessage>,
    generation: () -> GenerationState,
    submit: suspend (String, OutgoingMessage) -> MessageAcceptance,
    reject: suspend (UnsentQueuedAttachment) -> Unit,
) {
    while (generation() !in generationsHoldingQueue) {
        val next = synchronized(queue) { queue.entries.firstOrNull()?.let { queue.remove(it.key) } } ?: return
        try {
            withContext(QueuedSubmission()) { submit(conversationId, next) }
            return
        } catch (failure: RemoteSessionException) {
            if (failure.deliveryOutcome != RemoteDeliveryOutcome.NOT_SENT) throw failure
            if (failure.isUnsentSubscription()) {
                queue.restoreHead(next)
                throw failure
            }
            if (!failure.code.startsWith(ATTACHMENT_MESSAGE_NOT_SENT)) throw failure
            reject(UnsentQueuedAttachment(conversationId, next, failure))
        }
    }
}

/** 订阅异常只暂停队列，恢复时仍从原队首开始。 */
private fun LinkedHashMap<String, OutgoingMessage>.restoreHead(message: OutgoingMessage) = synchronized(this) {
    val remaining = entries.filter { it.key != message.clientMessageId.value }.map { it.key to it.value }
    clear()
    put(message.clientMessageId.value, message)
    putAll(remaining)
}

internal class UnsentQueuedAttachment(
    private val conversationId: String,
    private val message: OutgoingMessage,
    private val failure: RemoteSessionException,
) {
    fun toEvent(occurredAt: Long) = VerifiedConversationEvent.PendingDeliveryUpdated(
        "queue-attachment-not-sent:${message.clientMessageId.value}:${UUID.randomUUID()}", occurredAt,
        PendingDelivery(message.clientMessageId, ConversationId(conversationId), message.text, message.attachmentIds.size,
            PendingDeliveryState.FAILED, SUBMISSION_NOT_SENT, failure = failure.failure),
    )
}

internal fun OutgoingMessage.queueAdmission(conversationId: String, occurredAt: Long) =
    VerifiedConversationEvent.PendingDeliveryUpdated(
        "queue:${clientMessageId.value}", occurredAt,
        PendingDelivery(clientMessageId, ConversationId(conversationId), text, attachmentIds.size, PendingDeliveryState.QUEUED),
    )

internal fun OutgoingMessage.enqueueIn(queue: LinkedHashMap<String, OutgoingMessage>): MessageAcceptance {
    synchronized(queue) { queue[clientMessageId.value] = copy(delivery = MessageDeliveryMode.NORMAL) }
    return MessageAcceptance(clientMessageId.value, clientMessageId.value, delivery = MessageDeliveryMode.QUEUE, authoritative = false)
}
