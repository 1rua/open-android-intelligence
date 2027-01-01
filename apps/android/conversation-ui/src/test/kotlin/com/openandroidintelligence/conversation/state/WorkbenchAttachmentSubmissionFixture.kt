package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.SubmitIntentId
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.AttachmentContentSource
import com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator
import com.openandroidintelligence.conversation.ports.AttachmentDraftState
import com.openandroidintelligence.conversation.ports.BatchAcceptance
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.CancelSubmissionResult
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.HistoricalMediaMetadata
import com.openandroidintelligence.conversation.ports.HistoricalMediaPort
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.PendingSubmissionIntent
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.openAttachmentWorkbench(
    withMedia: Boolean = false,
    localSendRecoveryClock: () -> Long = { testScheduler.currentTime },
    checkpoint: WorkbenchCheckpoint? = null,
    host: AttachmentSubmissionHost = AttachmentSubmissionHost(),
): AttachmentSubmissionFixture {
    val fixtureMedia = if (withMedia) AttachmentRecoveryMedia() else null
    val uploads = AttachmentSubmissionUploads()
    val persistence = AttachmentSubmissionPersistence(checkpoint)
    val catalog = object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) =
            AgentCommandCatalog(CatalogVersion("v1"), emptyList())
    }
    val workbench = WorkbenchController(workbenchTestScope(), host, catalog,
        { ConversationScope("profile", "gateway", "account", "install") }, attachmentCoordinator = uploads,
        media = fixtureMedia, persistence = persistence, persistenceDispatcher = StandardTestDispatcher(testScheduler),
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false)).apply {
        this.localSendRecoveryClock = localSendRecoveryClock
    }
    runCurrent()
    workbench.openThread(ATTACHMENT_THREAD)
    runCurrent()
    return AttachmentSubmissionFixture(this, workbench, host, uploads, persistence)
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class AttachmentSubmissionFixture(
    val scope: TestScope,
    val workbench: WorkbenchController,
    val host: AttachmentSubmissionHost,
    val uploads: AttachmentSubmissionUploads,
    val persistence: WorkbenchPersistence,
) {
    val state: WorkbenchUiState get() = workbench.state.value
    val visibleIds: List<String> get() = state.composerAttachments.map { it.id.value }
    val userRows: List<TimelineEntry> get() = (state.displayedTimeline as? Loadable.Ready)?.value.orEmpty().filter { it.isUser }

    fun stage(id: String, verified: Boolean = false): String {
        uploads.transition(id, if (verified) AttachmentState.VERIFIED else AttachmentState.UPLOADING)
        workbench.addAttachment(LocalAttachmentSelection("$id.png", "image/png",
            AttachmentContentSource { byteArrayOf(1).inputStream() }))
        scope.runCurrent()
        return id
    }
}

internal open class AttachmentSubmissionHost : ConversationRepository {
    val requests = mutableListOf<OutgoingMessage>()
    val targets = mutableListOf<String>()
    private val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 1)
    var reply: suspend (OutgoingMessage) -> MessageAcceptance = { MessageAcceptance("accepted", it.clientMessageId.value) }
    override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
    override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
        Conversation(ConversationId(ATTACHMENT_THREAD), "", 0)
    override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
    override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("UNEXPECTED_BATCH")
    override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
        requests += message
        return reply(message)
    }
    override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
        targets += conversationId
        return submitMessage(message)
    }
    override fun observeEvents(scope: ConversationScope) = events
    override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.CANCELLED)

    suspend fun accept(clientId: String, messageId: String = "accepted") {
        events.emit(VerifiedConversationEvent.MessageAccepted("acceptance", 1L, messageId, clientId, ConversationId(ATTACHMENT_THREAD)))
    }

    suspend fun reject(clientId: String, beforeDispatch: Boolean = false) {
        val code = if (beforeDispatch) "REMOTE_SUBMISSION_NOT_SENT" else "REMOTE_SUBMISSION_REJECTED"
        val delivery = PendingDelivery(ClientMessageId(clientId), ConversationId(ATTACHMENT_THREAD), "original draft", 1,
            PendingDeliveryState.FAILED, code, generationId = "generation".takeUnless { beforeDispatch })
        events.emit(VerifiedConversationEvent.PendingDeliveryUpdated("rejection", 2L, delivery))
    }

    suspend fun deliveryState(clientId: String, state: PendingDeliveryState, errorCode: String? = null) {
        val delivery = PendingDelivery(ClientMessageId(clientId), ConversationId(ATTACHMENT_THREAD), "user draft", 1,
            state, errorCode)
        events.emit(VerifiedConversationEvent.PendingDeliveryUpdated("$clientId:${state.wireValue}", 2L, delivery))
    }

    suspend fun cancelBeforeDispatch(clientId: String) {
        events.emit(VerifiedConversationEvent.GenerationCancelled("cancel-before-dispatch", 2L, "unstarted",
            ConversationId(ATTACHMENT_THREAD), undispatchedAttachmentClientId = ClientMessageId(clientId)))
    }

    suspend fun delivered(clientId: String) {
        events.emit(VerifiedConversationEvent.MessageStatus("delivered", 2L, ConversationId(ATTACHMENT_THREAD), "accepted",
            ClientMessageId(clientId), AgentMessageStatus.DELIVERED, 1L, null, "generation"))
    }
}

internal class AttachmentSubmissionUploads : AttachmentDraftCoordinator {
    private val states = mutableMapOf<String, MutableStateFlow<AttachmentDraftState>>()
    val discarded = mutableListOf<String>()
    val retried = mutableListOf<String>()
    val retriedSources = mutableListOf<Pair<String, String>>()
    val released = mutableListOf<String>()
    val releaseGates = mutableMapOf<String, CompletableDeferred<Unit>>()

    fun transition(id: String, state: AttachmentState) {
        val draft = AttachmentDraftState(AttachmentDraftId(id), state)
        states.getOrPut(id) { MutableStateFlow(draft) }.value = draft
    }

    override suspend fun prepare(selection: LocalAttachmentSelection): AttachmentDraft {
        val id = selection.filename.removeSuffix(".png")
        val bytes = selection.contentSource.openStream().use { it.readBytes() }
        return AttachmentDraft(AttachmentDraftId(id), selection.filename, selection.mediaType, bytes.size.toLong(),
            "sha256:" + "0".repeat(64), states.getValue(id).value.state)
    }

    override fun observe(draftId: String) = states.getValue(draftId)
    override fun remoteAttachmentId(draftId: String): String? =
        "remote_$draftId".takeIf { states[draftId]?.value?.state == AttachmentState.VERIFIED }
    override suspend fun armSubmission(draftId: String, revision: Long) =
        PendingSubmissionIntent(SubmitIntentId("intent-$draftId"), ClientMessageId("client-$draftId"), revision, "")
    override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)
    override fun retry(draftId: String) {
        retried += draftId
        // 和 Remote 一样，普通重试不能继续确认结果未知的已提交上传。
        if (states[draftId]?.value?.state == AttachmentState.OUTCOME_UNKNOWN) return
        transition(draftId, AttachmentState.UPLOADING)
    }
    override suspend fun archiveSubmitted(conversationId: String, draftId: String, media: HistoricalMediaPort) {
        media.archiveSubmitted(conversationId, "remote_$draftId", "$draftId.png", "image/png",
            AttachmentContentSource { byteArrayOf(1).inputStream() }, 1, "sha256:" + "0".repeat(64), draftId)
    }
    override suspend fun retrySubmittedSource(conversationId: String, draftId: String, media: HistoricalMediaPort): AttachmentDraft {
        checkNotNull(media.submittedMetadata(conversationId, draftId))
        retriedSources += conversationId to draftId
        transition(draftId, AttachmentState.VERIFIED)
        return AttachmentDraft(AttachmentDraftId(draftId), "$draftId.png", "image/png", 1, "sha256:" + "0".repeat(64),
            AttachmentState.VERIFIED)
    }
    override suspend fun discard(draftId: String) {
        discarded += draftId
    }
    override suspend fun releaseAfterSubmit(draftId: String) {
        released += draftId
        releaseGates[draftId]?.await()
    }
}

private class AttachmentSubmissionPersistence(initial: WorkbenchCheckpoint?) : WorkbenchPersistence {
    private val atoms = mutableMapOf<String, List<LocalSendAtom>>()
    private var checkpoint = initial
    override fun load(): WorkbenchCheckpoint? = checkpoint
    override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
    override fun loadSendAtoms(conversationId: String) = atoms[conversationId].orEmpty()
    override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) {
        this.atoms[conversationId] = atoms
    }
}

private class AttachmentRecoveryMedia : HistoricalMediaPort {
    private val sources = mutableMapOf<Pair<String, String>, HistoricalMediaMetadata>()

    override suspend fun metadata(conversationId: String, attachmentId: String): HistoricalMediaMetadata = error("UNEXPECTED_METADATA")
    override suspend fun retain(metadata: HistoricalMediaMetadata) = Unit
    override fun isRetained(attachmentId: String) = false
    override fun preview(attachmentId: String): ByteArray? = null
    override fun remove(attachmentId: String) = Unit

    override suspend fun submittedMetadata(conversationId: String, localDraftId: String): HistoricalMediaMetadata? =
        sources[conversationId to localDraftId]

    override suspend fun archiveSubmitted(conversationId: String, attachmentId: String, filename: String, mediaType: String,
        content: AttachmentContentSource, sizeBytes: Long, sha256: String, localDraftId: String?) {
        sources[conversationId to requireNotNull(localDraftId)] =
            HistoricalMediaMetadata(conversationId, attachmentId, filename, mediaType, sizeBytes, sha256, false, sizeBytes)
    }
}

internal const val ATTACHMENT_THREAD = "thread"
