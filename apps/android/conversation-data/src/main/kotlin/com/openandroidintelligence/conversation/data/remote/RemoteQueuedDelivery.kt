package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import java.io.IOException
import java.util.UUID

/** 附件读取或上传异常发生在消息请求前，始终可以确认消息尚未发出。 */
internal class RemoteAttachmentNotSent(code: String?, cause: Exception) :
    IOException("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:$code", cause)

private val generationsHoldingQueue = setOf(GenerationState.RUNNING, GenerationState.QUEUED, GenerationState.OUTCOME_UNKNOWN)

/** 调用方按会话持有队列锁；队首准备失败时先结算该消息，再继续处理余项。 */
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
            submit(conversationId, next)
            return
        } catch (failure: RemoteAttachmentNotSent) {
            reject(UnsentQueuedAttachment(conversationId, next, failure))
        }
    }
}

internal class UnsentQueuedAttachment(
    private val conversationId: String,
    private val message: OutgoingMessage,
    private val failure: RemoteAttachmentNotSent,
) {
    fun toEvent(occurredAt: Long) = VerifiedConversationEvent.PendingDeliveryUpdated(
        "queue-attachment-not-sent:${message.clientMessageId.value}:${UUID.randomUUID()}", occurredAt,
        PendingDelivery(message.clientMessageId, ConversationId(conversationId), message.text, message.attachmentIds.size,
            PendingDeliveryState.FAILED, "REMOTE_SUBMISSION_NOT_SENT", failure = failure.cause?.conversationFailure()),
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
