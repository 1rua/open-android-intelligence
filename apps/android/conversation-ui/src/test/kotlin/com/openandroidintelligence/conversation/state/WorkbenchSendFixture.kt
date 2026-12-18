package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
abstract class WorkbenchSendFixture {
    protected fun TestScope.controllerWithAttachments(
        repository: RecordingRepository,
        coordinator: AttachmentDraftCoordinator,
        supportsMessageBatches: Boolean = false,
    ) = sendController(repository, coordinator, supportsMessageBatches)

    protected fun TestScope.batchedController(
        repository: RecordingRepository,
        replyTimeouts: WorkbenchController.ReplyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    ) = sendController(
        repository, supportsMessageBatches = true, replyTimeouts = replyTimeouts,
        debouncePolicy = DebouncePolicy(delay = 1_500.milliseconds),
    )

    protected fun TestScope.controller(
        repository: RecordingRepository,
        replyTimeouts: WorkbenchController.ReplyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    ) = sendController(repository, replyTimeouts = replyTimeouts).apply { conversationNoticeText = Int::toString }

    private fun TestScope.sendController(
        repository: RecordingRepository,
        coordinator: AttachmentDraftCoordinator? = null,
        supportsMessageBatches: Boolean = false,
        replyTimeouts: WorkbenchController.ReplyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        debouncePolicy: DebouncePolicy = DebouncePolicy(),
    ) = WorkbenchController(
        workbenchTestScope(), repository, catalogRepository(), ::testScopeIdentity,
        attachmentCoordinator = coordinator,
        supportsMessageBatches = supportsMessageBatches,
        debouncePolicy = debouncePolicy,
        replyTimeouts = replyTimeouts,
    )

    protected fun testScopeIdentity() = ConversationScope("profile", "gateway", "account", "install")

    protected fun catalogRepository() = object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
    }

    protected fun eventRepository(events: MutableSharedFlow<VerifiedConversationEvent>) = object : RecordingRepository() {
        override fun observeEvents(scope: ConversationScope) = events
    }

    protected fun upsert(
        eventId: String, occurredAt: Long, revision: Long, id: String, conversation: String,
        text: String, state: String, timestamp: Long = occurredAt, sender: String = "assistant", generation: String? = null,
    ) = VerifiedConversationEvent.TimelineUpsert(
        eventId = eventId, occurredAt = occurredAt, revision = revision,
        message = TimelineMessage(
            id = id, sender = sender, parts = listOf(MessagePart.Text(text)), timestamp = timestamp,
            state = state, conversationId = ConversationId(conversation), generationId = generation,
        ),
    )

    /** 立即完成校验，避免真实上传影响提交时序。 */
    protected open class RecordingAttachmentCoordinator : AttachmentDraftCoordinator {
        private var created = 0

        override suspend fun prepare(selection: LocalAttachmentSelection): AttachmentDraft {
            created++
            val bytes = selection.contentSource.openStream().use { it.readBytes() }
            return AttachmentDraft(
                id = AttachmentDraftId("draft_$created"),
                filename = selection.filename,
                mediaType = selection.mediaType,
                sizeBytes = bytes.size.toLong(),
                sha256 = "sha256:" + "0".repeat(64),
                state = AttachmentState.VERIFIED,
            )
        }

        override suspend fun armSubmission(draftId: String, revision: Long) = PendingSubmissionIntent(
            intentId = SubmitIntentId("intent_$draftId"),
            clientMessageId = ClientMessageId("client_$draftId"),
            draftRevision = revision,
            text = "",
        )

        override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)

        override fun observe(draftId: String): kotlinx.coroutines.flow.Flow<AttachmentDraftState> =
            kotlinx.coroutines.flow.flowOf(
                AttachmentDraftState(draftId = AttachmentDraftId(draftId), state = AttachmentState.VERIFIED, progress = 1f),
            )

        override fun retry(draftId: String) = Unit
        override suspend fun discard(draftId: String) = Unit
        override suspend fun releaseAfterSubmit(draftId: String) = Unit

        override fun remoteAttachmentId(draftId: String): String? = "att_$draftId"
    }

    protected open class RecordingRepository : ConversationRepository, GenerationTracker {
        var creates = 0
        var failCreate = false
        val sent = mutableListOf<OutgoingMessage>()
        override val generationId = kotlinx.coroutines.flow.MutableStateFlow<String?>("gen_test_id")
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation {
            creates++
            if (failCreate) error("CREATE_FAILED:offline")
            return Conversation(ConversationId("conv_created"), "", 0)
        }
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance {
            sent += batch.messages
            return BatchAcceptance(batch.batchId, batch.messages.associate { it.clientMessageId.value to "msg_server" })
        }
        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
            sent += message
            return MessageAcceptance("msg_server", message.clientMessageId.value)
        }
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.CANCELLED, "已停止生成")
    }
}
