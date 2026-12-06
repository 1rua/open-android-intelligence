package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

internal val generationTestThread = ConversationId("conv-a")

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.openGenerationWorkbench(host: WorkbenchGenerationHost) = WorkbenchController(
    workbenchTestScope(), host,
    object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) =
            AgentCommandCatalog(CatalogVersion("v1"), emptyList())
    },
    { ConversationScope("profile", "gateway", "account", "install") },
    replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
).also { controller ->
    controller.conversationNoticeText = host::resolveStopNotice
    runCurrent()
    controller.openThread(generationTestThread.value)
    runCurrent()
}

internal class WorkbenchGenerationHost(exposesSnapshots: Boolean = true) : ConversationRepository, GenerationTracker, EventCommitBarrier {
    private val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 16)
    override val generationId = MutableStateFlow<String?>(null)
    override val generationState = MutableStateFlow(GenerationState.IDLE)
    private val snapshots = MutableStateFlow(GenerationSnapshot(null, GenerationState.IDLE, generationTestThread.value))
    override val generationSnapshot = snapshots.takeIf { exposesSnapshots }
    var timeline = emptyList<TimelineMessage>()
    var onTimelineRead: (suspend () -> Unit)? = null
    var commit: CompletableDeferred<Unit>? = null
    var cancelReply: CompletableDeferred<CancelGenerationResult>? = null
    val cancellations = mutableListOf<String>()
    var queued = emptyList<PendingDelivery>()
    var drainFailure: Exception? = null
    val stopNoticeResources = mutableListOf<Int>()

    fun setGeneration(
        id: String?, state: GenerationState, conversationId: String? = generationTestThread.value, idleConfirmed: Boolean = false,
    ) {
        generationId.value = id
        generationState.value = state
        snapshots.value = GenerationSnapshot(id, state, conversationId, idleConfirmed = idleConfirmed)
    }

    fun resolveStopNotice(resource: Int): String {
        stopNoticeResources += resource
        return resource.toString()
    }

    suspend fun emit(event: VerifiedConversationEvent) = events.emit(event)
    override suspend fun awaitPendingEventCommits() { commit?.await() }
    override fun observeEvents(scope: ConversationScope) = events
    override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
        ConversationPage(emptyList(), null)
    override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
        Conversation(generationTestThread, "", 0)
    override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
        onTimelineRead?.invoke()
        return TimelinePage(timeline, null)
    }
    override suspend fun submitMessage(message: OutgoingMessage) =
        MessageAcceptance(message.clientMessageId.value, message.clientMessageId.value, authoritative = false)
    override suspend fun pendingDeliveries(conversationId: String) = queued
    override suspend fun retryPendingDeliveries(conversationId: String) {
        drainFailure?.let { throw it }
    }
    override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("UNEXPECTED_BATCH")
    override suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult {
        cancellations += generationId
        return cancelReply?.await() ?: CancelGenerationResult(CancelGenerationOutcome.CANCELLED)
    }
}
