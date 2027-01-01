package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.ConfirmedUnsentFailure
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext

/** Explicit read-only mode for a persisted mirror when the host is unreachable. */
class OfflineMirrorRepository(private val mirror:EncryptedConversationMirror) : ConversationRepository {
    private fun unavailable():Nothing=throw java.io.IOException("OFFLINE_MIRROR")
    override suspend fun listConversations(scope:ConversationScope,page:PageRequest)=withContext(Dispatchers.IO) { mirror.threads()?.let { ConversationPage(it,null,mirror.threadsSnapshotRevision(),authoritative=false) }
        ?: throw java.io.IOException("LOCAL_HISTORY_UNAVAILABLE") }
    override suspend fun readOrganization()=withContext(Dispatchers.IO) { mirror.organization() }
    override suspend fun timeline(conversationId:String,page:PageRequest)=mirror.loadTimeline(conversationId) ?: throw java.io.IOException("LOCAL_HISTORY_UNAVAILABLE")
    override suspend fun readRecentHistory(conversationId: String): TimelinePage =
        mirror.progressiveHistory.loadRecentWindow(conversationId, online = false) ?: throw java.io.IOException("LOCAL_HISTORY_UNAVAILABLE")
    override suspend fun readOlderHistory(conversationId: String, cursor: String): TimelinePage {
        if (!cursor.startsWith(MIRROR_HISTORY_CURSOR_PREFIX)) unavailable()
        return mirror.progressiveHistory.loadOlderWindow(conversationId, cursor) ?: throw java.io.IOException("LOCAL_HISTORY_UNAVAILABLE")
    }
    override fun observeEvents(scope:ConversationScope)=emptyFlow<VerifiedConversationEvent>()
    override suspend fun createConversation(scope:ConversationScope,clientConversationId:String):Conversation=unavailable()
    // 在线点击后可能在写盘期间掉线。镜像从未调用远端，可以确认本次没有派发。
    override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = throw OfflineSubmission()
    override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance = throw OfflineSubmission()
    override suspend fun cancelGeneration(generationId:String,requestId:String)=CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED,"OFFLINE_MIRROR")
}

private class OfflineSubmission : java.io.IOException("OFFLINE_MIRROR"), ConfirmedUnsentFailure {
    override val confirmedNotDelivered = true
}
