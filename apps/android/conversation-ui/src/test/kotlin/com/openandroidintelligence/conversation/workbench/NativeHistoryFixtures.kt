package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.AwaitableWorkbenchPersistence
import com.openandroidintelligence.conversation.state.WorkbenchCheckpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emptyFlow

/** 用可控制的磁盘与远端分别验证历史读取失败和重试。 */
internal class NativeHistoryDisk(private val historyId: String) : AwaitableWorkbenchPersistence {
    var page: TimelinePage? = null
    var timelineFailure: IllegalStateException? = null
    var sendAtomFailure: IllegalStateException? = null
    private var checkpoint: WorkbenchCheckpoint? = null
    override fun load() = checkpoint
    override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
    override suspend fun loadTimeline(conversationId: String): TimelinePage? {
        if (conversationId != historyId) return null
        timelineFailure?.let { throw it }
        return page
    }
    override suspend fun loadKnownMediaMessages() = emptyList<TimelineMessage>()
    override suspend fun saveCheckpoint(checkpoint: WorkbenchCheckpoint) = save(checkpoint)
    override fun loadSendAtoms(conversationId: String): List<LocalSendAtom> {
        if (conversationId == historyId) sendAtomFailure?.let { throw it }
        return emptyList()
    }
    override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) = error("UNEXPECTED_SUBMIT")
    override suspend fun saveSendAtomsDurably(conversationId: String, atoms: List<LocalSendAtom>) = saveSendAtoms(conversationId, atoms)
    override suspend fun flush() = Unit
    override suspend fun closeStore() = Unit
}

internal class NativeHistoryRepository : ConversationRepository {
    val replies = mutableMapOf<String, Result<TimelinePage>>()
    var readGate: CompletableDeferred<Unit>? = null
    var historyReads = 0
        private set

    override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
        historyReads++
        readGate?.await()
        return replies[conversationId]?.getOrThrow() ?: TimelinePage(emptyList(), null)
    }

    override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
    override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
    override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = error("UNEXPECTED_CREATE")
    override suspend fun submitBatch(batch: MessageBatch) = error("UNEXPECTED_SUBMIT")
    override suspend fun submitMessage(message: OutgoingMessage) = error("UNEXPECTED_SUBMIT")
    override suspend fun cancelGeneration(generationId: String, requestId: String) = error("UNEXPECTED_CANCEL")
}
