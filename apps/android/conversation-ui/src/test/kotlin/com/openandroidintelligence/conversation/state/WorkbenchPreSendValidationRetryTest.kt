package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConfirmedUnsentFailure
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.SubmitIntentId
import com.openandroidintelligence.conversation.ports.HistoricalMediaMetadata
import com.openandroidintelligence.conversation.ports.HistoricalMediaPort
import com.openandroidintelligence.conversation.ports.AgentCommand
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
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.MessageOutcomeQuery
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.PendingSubmissionIntent
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 覆盖 Issue #370 本地前置校验失败后重试不得误查远端并退化为结果未知的回归测试。 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchPreSendValidationRetryTest {

    @Test
    fun `超长文本前置校验失败后点重试保持FAILED且不误查远端`() = runTest {
        val repo = ValidationFailingRepo(errorCode = "MESSAGE_TEXT_TOO_LONG", throwAsIo = false)
        val store = AtomStore()
        val controller = newController(repo, store, coordinator = null)
        try {
            runCurrent()
            controller.openThread("conv_val")
            runCurrent()
            controller.editDraft("过长正文")
            controller.sendDraft()
            runCurrent()

            val first = store.atoms.getValue("conv_val").single()
            assertEquals(LocalSubmissionState.FAILED, first.submissionState)
            assertEquals("MESSAGE_TEXT_TOO_LONG", first.submissionErrorCode)

            controller.retryPendingSubmissions()
            runCurrent()

            val retried = store.atoms.getValue("conv_val").single()
            assertEquals("前置校验未发出，重试不得误查远端", 0, repo.queryCalls)
            assertEquals(2, repo.submitCalls)
            assertEquals(LocalSubmissionState.FAILED, retried.submissionState)
            assertEquals("MESSAGE_TEXT_TOO_LONG", retried.submissionErrorCode)
            assertFalse(controller.state.value.hasUnknownSubmissionOutcome)
            assertEquals("SEND_FAILED:MESSAGE_TEXT_TOO_LONG", controller.state.value.notice)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `超限图片前置校验失败后点重试保持FAILED且不误查远端`() = runTest {
        val repo = ValidationFailingRepo(errorCode = "IMAGE_TOO_LARGE", throwAsIo = true)
        val store = AtomStore()
        val coordinator = ReadyAttachmentCoordinator()
        val controller = newController(repo, store, coordinator)
        try {
            runCurrent()
            controller.openThread("conv_val")
            runCurrent()
            controller.addAttachment(
                LocalAttachmentSelection(
                    filename = "huge.png",
                    mediaType = "image/png",
                    contentSource = AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
                ),
            )
            runCurrent()
            controller.editDraft("带超限图片")
            controller.sendDraft()
            runCurrent()

            val first = store.atoms.getValue("conv_val").single()
            assertEquals(LocalSubmissionState.FAILED, first.submissionState)
            assertEquals("IMAGE_TOO_LARGE", first.submissionErrorCode)

            controller.retryPendingSubmissions()
            runCurrent()

            val retried = store.atoms.getValue("conv_val").single()
            assertEquals("图片超限前置校验未发出，重试不得误查远端", 0, repo.queryCalls)
            assertEquals(2, repo.submitCalls)
            assertEquals(LocalSubmissionState.FAILED, retried.submissionState)
            assertEquals("IMAGE_TOO_LARGE", retried.submissionErrorCode)
            assertFalse(controller.state.value.hasUnknownSubmissionOutcome)
            assertEquals("SEND_FAILED:IMAGE_TOO_LARGE", controller.state.value.notice)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `其余前置校验码与带后缀REMOTE_SUBMISSION_NOT_SENT均稳定识别为已确认未送达`() {
        val codes = listOf(
            "MESSAGE_TEXT_TOO_LONG",
            "IMAGE_TOO_LARGE",
            "IMAGE_FORMAT_UNSUPPORTED",
            "IMAGE_DIMENSIONS_INVALID",
            "ATTACHMENT_COUNT_EXCEEDED",
            "IMAGE_ATTACHMENT_UNSUPPORTED",
            "STEERING_UNSUPPORTED",
            "REMOTE_SUBMISSION_NOT_SENT",
            "REMOTE_SUBMISSION_NOT_SENT:CHANNEL_CLOSED",
        )
        codes.forEach { code ->
            val atom = LocalSendAtom(
                conversationId = ConversationId("conv_val"),
                clientMessageId = ClientMessageId("cm_test"),
                parts = emptyList(),
                timestamp = 1L,
                submissionState = LocalSubmissionState.FAILED,
                submissionErrorCode = code,
            )
            assertTrue("isConfirmedUnsentCode 应识别 $code", isConfirmedUnsentCode(code))
            assertTrue("isConfirmedDeliveryFailureCode 应识别 $code", isConfirmedDeliveryFailureCode(code))
            assertTrue("isConfirmedNotDelivered 应识别 FAILED / $code", isConfirmedNotDelivered(atom))
        }
    }

    @Test
    fun `无远端查询端口时超长文本前置校验重试仍保持FAILED而不退化为结果未知`() = runTest {
        val repo = NoQueryValidationFailingRepo("MESSAGE_TEXT_TOO_LONG")
        val store = AtomStore()
        val controller = WorkbenchController(
            scope = workbenchTestScope(),
            repository = repo,
            catalogRepository = object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            scopeFactory = { ConversationScope("p", "g", "a", "i") },
            persistence = store,
            persistenceDispatcher = StandardTestDispatcher(testScheduler),
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )
        try {
            runCurrent()
            controller.openThread("conv_val")
            runCurrent()
            controller.editDraft("无查询端口的超长正文")
            controller.sendDraft()
            runCurrent()

            controller.retryPendingSubmissions()
            runCurrent()

            val retried = store.atoms.getValue("conv_val").single()
            assertEquals(2, repo.submitCalls)
            assertEquals(LocalSubmissionState.FAILED, retried.submissionState)
            assertEquals("MESSAGE_TEXT_TOO_LONG", retried.submissionErrorCode)
            assertFalse(controller.state.value.hasUnknownSubmissionOutcome)
            assertEquals("SEND_FAILED:MESSAGE_TEXT_TOO_LONG", controller.state.value.notice)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `未派发的句中技能重试保留点选身份和原文手输同文仍是普通消息`() = runTest {
        for (selected in listOf(true, false)) {
            val repo = ValidationFailingRepo("INVALID_MESSAGE", throwAsIo = false, confirmedUnsent = true)
            val store = AtomStore()
            val controller = newController(repo, store, coordinator = null)
            try {
                runCurrent()
                controller.openThread("conv_val")
                runCurrent()
                controller.editDraft("请用 \$tdd")
                runCurrent()
                if (selected) controller.selectCommand("\$tdd")
                controller.editDraft("请用 \$tdd")
                controller.sendDraft()
                runCurrent()
                val first = repo.submitted.single()
                val expected = if (selected) MessagePart.Command("\$tdd", CatalogVersion("v1")) else null
                assertEquals(expected, first.command)
                assertTrue(store.atoms.getValue("conv_val").single().confirmedNotDelivered)

                controller.retryPendingSubmissions()
                runCurrent()
                val retry = repo.submitted.last()
                assertEquals(2, repo.submitted.size)
                assertEquals(first.clientMessageId, retry.clientMessageId)
                assertEquals("请用 \$tdd", retry.text)
                assertEquals(expected, retry.command)
                assertEquals(0, repo.queryCalls)
            } finally {
                controller.close()
            }
        }
    }

    @Test
    fun `非白名单ConfirmedUnsentFailure独立记录未派发事实且重试不误查远端`() = runTest {
        val codes = listOf(
            "REMOTE_TRANSFER_TOO_LARGE",
            "REMOTE_INVALID_PERMISSION_PRESET",
            "REMOTE_QUEUE_DISPATCH_DEFERRED",
            "STALE_GENERATION",
            "INVALID_MESSAGE",
        )
        codes.forEach { code ->
            val repo = ValidationFailingRepo(code, throwAsIo = false, confirmedUnsent = true)
            val store = AtomStore()
            val controller = newController(repo, store, coordinator = null)
            try {
                runCurrent()
                controller.openThread("conv_val")
                runCurrent()
                controller.editDraft("触发 $code")
                controller.sendDraft()
                runCurrent()

                val first = store.atoms.getValue("conv_val").single()
                assertEquals(LocalSubmissionState.FAILED, first.submissionState)
                assertEquals(code, first.submissionErrorCode)
                assertTrue("应持久化 confirmedNotDelivered=true ($code)", first.confirmedNotDelivered)
                assertTrue(isConfirmedNotDelivered(first))

                controller.retryPendingSubmissions()
                runCurrent()

                val retried = store.atoms.getValue("conv_val").single()
                assertEquals("非白名单未派发错误重试不得误查远端 ($code)", 0, repo.queryCalls)
                assertEquals(2, repo.submitCalls)
                assertEquals(LocalSubmissionState.FAILED, retried.submissionState)
                assertEquals(code, retried.submissionErrorCode)
                assertTrue(retried.confirmedNotDelivered)
                assertFalse(controller.state.value.hasUnknownSubmissionOutcome)
            } finally {
                controller.close()
            }
        }
    }

    @Test
    fun `SubmissionAttempt重试阶段附件IOException保留原FAILED与未派发事实`() = runTest {
        val repo = ValidationFailingRepo("REMOTE_TRANSFER_TOO_LARGE", throwAsIo = false, confirmedUnsent = true)
        val store = AtomStore()
        val coordinator = FailingRetryAttachmentCoordinator()
        val media = StubHistoricalMediaPort()
        val controller = newController(repo, store, coordinator, media)
        try {
            runCurrent()
            controller.openThread("conv_val")
            runCurrent()
            controller.addAttachment(
                LocalAttachmentSelection(
                    filename = "retry.png",
                    mediaType = "image/png",
                    contentSource = AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
                ),
            )
            runCurrent()
            controller.editDraft("附件重试故障")
            controller.sendDraft()
            runCurrent()

            val first = store.atoms.getValue("conv_val").single()
            assertEquals(LocalSubmissionState.FAILED, first.submissionState)
            assertEquals("REMOTE_TRANSFER_TOO_LARGE", first.submissionErrorCode)
            assertTrue(first.confirmedNotDelivered)

            coordinator.failRetryWithIo = true
            controller.sendDraft()
            runCurrent()

            val afterRetryIo = store.atoms.getValue("conv_val").single()
            assertEquals(LocalSubmissionState.FAILED, afterRetryIo.submissionState)
            assertEquals("REMOTE_TRANSFER_TOO_LARGE", afterRetryIo.submissionErrorCode)
            assertTrue("附件重试 IO 失败不得清除未派发事实", afterRetryIo.confirmedNotDelivered)
            assertFalse(controller.state.value.hasUnknownSubmissionOutcome)
            assertEquals(0, repo.queryCalls)
            assertEquals(1, repo.submitCalls)
        } finally {
            controller.close()
        }
    }

    private class NoQueryValidationFailingRepo(private val errorCode: String) : ConversationRepository {
        var submitCalls = 0
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
            listOf(ConversationSummary(ConversationId("conv_val"), "校验会话", 1L)), null,
        )
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            Conversation(ConversationId("created"), "新会话", 2L)
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun submitMessage(message: OutgoingMessage) = submitMessage("conv_val", message)
        override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
            submitCalls++
            error(errorCode)
        }
        override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId, emptyMap())
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }

    private fun TestScope.newController(
        repo: ValidationFailingRepo,
        store: AtomStore,
        coordinator: AttachmentDraftCoordinator?,
        media: HistoricalMediaPort? = null,
    ) = WorkbenchController(
        scope = workbenchTestScope(),
        repository = repo,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), listOf(AgentCommand("\$tdd", "测试")))
        },
        scopeFactory = { ConversationScope("p", "g", "a", "i") },
        attachmentCoordinator = coordinator,
        persistence = store,
        persistenceDispatcher = StandardTestDispatcher(testScheduler),
        media = media,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    private class FailingRetryAttachmentCoordinator : AttachmentDraftCoordinator {
        var failRetryWithIo = false
        private val draft = AttachmentDraft(
            id = AttachmentDraftId("img_retry"),
            filename = "retry.png",
            mediaType = "image/png",
            sizeBytes = 3L,
            sha256 = "sha256:" + "0".repeat(64),
            state = AttachmentState.VERIFIED,
        )
        private val state = MutableStateFlow(AttachmentDraftState(draft.id, AttachmentState.VERIFIED, progress = 1f))
        override suspend fun prepare(selection: LocalAttachmentSelection) = draft
        override suspend fun armSubmission(draftId: String, revision: Long) = PendingSubmissionIntent(
            SubmitIntentId("intent_$draftId"), ClientMessageId("client_$draftId"), revision, "",
        )
        override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)
        override fun observe(draftId: String): Flow<AttachmentDraftState> = state
        override fun retry(draftId: String) = Unit
        override suspend fun discard(draftId: String) = Unit
        override suspend fun releaseAfterSubmit(draftId: String) = Unit
        override fun remoteAttachmentId(draftId: String) = "remote_$draftId"
        override fun restoredDrafts(): List<AttachmentDraft> = listOf(draft)
        override suspend fun archiveSubmitted(conversationId: String, draftId: String, media: HistoricalMediaPort) = Unit
        override suspend fun retrySubmittedSource(conversationId: String, draftId: String, media: HistoricalMediaPort): AttachmentDraft {
            if (failRetryWithIo) throw IOException("UPLOAD_NETWORK_DOWN")
            return draft
        }
    }

    private class StubHistoricalMediaPort : HistoricalMediaPort {
        override suspend fun metadata(conversationId: String, attachmentId: String): HistoricalMediaMetadata =
            error("UNUSED")
        override suspend fun retain(metadata: HistoricalMediaMetadata) = Unit
        override fun isRetained(attachmentId: String) = false
        override fun preview(attachmentId: String): ByteArray? = null
        override fun remove(attachmentId: String) = Unit
    }

    private class ConfirmedUnsentException(code: String) : IllegalStateException(code), ConfirmedUnsentFailure {
        override val confirmedNotDelivered: Boolean = true
    }

    private class ReadyAttachmentCoordinator : AttachmentDraftCoordinator {
        private val state = MutableStateFlow(AttachmentDraftState(AttachmentDraftId("img_big"), AttachmentState.VERIFIED, progress = 1f))
        override suspend fun prepare(selection: LocalAttachmentSelection) = AttachmentDraft(
            id = state.value.draftId,
            filename = selection.filename,
            mediaType = selection.mediaType,
            sizeBytes = 3L,
            sha256 = "sha256:" + "0".repeat(64),
            state = AttachmentState.VERIFIED,
        )

        override suspend fun armSubmission(draftId: String, revision: Long) = PendingSubmissionIntent(
            SubmitIntentId("intent_$draftId"), ClientMessageId("client_$draftId"), revision, "",
        )

        override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)
        override fun observe(draftId: String): Flow<AttachmentDraftState> = state
        override fun retry(draftId: String) = Unit
        override suspend fun discard(draftId: String) = Unit
        override suspend fun releaseAfterSubmit(draftId: String) = Unit
        override fun remoteAttachmentId(draftId: String) = "remote_$draftId"
    }

    private class AtomStore : WorkbenchPersistence {
        var checkpoint: WorkbenchCheckpoint? = null
        val atoms = mutableMapOf<String, List<LocalSendAtom>>()
        override fun load() = checkpoint
        override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
        override fun loadSendAtoms(conversationId: String) = atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) { this.atoms[conversationId] = atoms }
    }

    private class ValidationFailingRepo(
        private val errorCode: String,
        private val throwAsIo: Boolean,
        private val confirmedUnsent: Boolean = false,
    ) : ConversationRepository, MessageOutcomeQuery {
        val submitted = mutableListOf<OutgoingMessage>()
        var submitCalls = 0
        var queryCalls = 0

        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
            listOf(ConversationSummary(ConversationId("conv_val"), "校验会话", 1L)),
            null,
        )

        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            Conversation(ConversationId("created"), "新会话", 2L)

        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)

        override suspend fun submitMessage(message: OutgoingMessage) = submitMessage("conv_val", message)

        override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
            submitCalls++
            submitted += message
            if (confirmedUnsent) throw ConfirmedUnsentException(errorCode)
            if (throwAsIo) throw IOException(errorCode)
            error(errorCode)
        }

        override suspend fun queryMessage(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? {
            queryCalls++
            throw IOException("REMOTE_MESSAGE_QUERY_UNAVAILABLE")
        }

        override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId, emptyMap())

        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()

        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
