package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlin.coroutines.CoroutineContext

internal class ActiveConversationEvent(
    val threadId: String,
    val epoch: Long,
    val turnRevision: Long,
    val settlesCurrentTurn: Boolean,
    val context: CoroutineContext,
)

internal fun VerifiedConversationEvent.routedThreadId(): String? = when (this) {
    is VerifiedConversationEvent.TitleUpdated -> conversationId.value
    is VerifiedConversationEvent.TurnFileChangesUpdated -> conversationId.value
    else -> sendAtomThreadId()
}

internal fun VerifiedConversationEvent.sendAtomThreadId(): String? = when (this) {
    is VerifiedConversationEvent.MessageAccepted -> conversationId?.value
    is VerifiedConversationEvent.MessageStatus -> conversationId.value
    is VerifiedConversationEvent.ExecutionStepsUpdated -> conversationId.value
    is VerifiedConversationEvent.TimelineUpsert -> message.conversationId?.value
    is VerifiedConversationEvent.TimelineTombstoned -> conversationId?.value
    is VerifiedConversationEvent.PendingDeliveryUpdated -> delivery.conversationId.value
    else -> null
}

internal fun VerifiedConversationEvent.CommandResult.matchesCreationSource(threadId: String?, messageId: String?): Boolean =
    threadId == sourceConversationId?.value && (messageId == null || sourceMessageId.isNullOrBlank() || messageId == sourceMessageId)
