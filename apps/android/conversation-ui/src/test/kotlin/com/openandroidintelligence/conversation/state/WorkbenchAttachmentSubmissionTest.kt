package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.ConversationId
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
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchAttachmentSubmissionTest {
    @Test fun editingNextAttachmentsDoesNotWithdrawWaitingMessage() = runTest {
        val fixture = openWorkbench()
        val previous = fixture.stage("a")
        val clientId = fixture.workbench.enqueueDraft()

        assertEquals(listOf(previous), fixture.userRows.single().attachments.map { it.draftId })
        assertEquals(clientId, fixture.userRows.single().clientMessageId?.value)
        assertTrue(fixture.visibleIds.isEmpty())
        assertTrue(fixture.host.requests.isEmpty())

        val next = fixture.stage("b", verified = true)
        assertEquals(listOf(next), fixture.visibleIds)
        assertEquals(listOf(next), fixture.workbench.assistantDraftForHandoff().attachments.map { it.id.value })
        fixture.workbench.removeAttachment(previous)
        fixture.workbench.removeAttachment(next)
        runCurrent()
        assertEquals(listOf(next), fixture.uploads.discarded)
        assertTrue(fixture.visibleIds.isEmpty())
        assertEquals(ComposerState.WAITING_ATTACHMENTS, fixture.state.composer)
        assertEquals(clientId, fixture.userRows.single().clientMessageId?.value)

        fixture.uploads.transition(previous, AttachmentState.VERIFIED)
        runCurrent()
        assertEquals(clientId, fixture.host.requests.single().clientMessageId.value)
        assertEquals(listOf("remote_a"), fixture.host.requests.single().attachmentIds)
    }

    @Test fun acceptedAttachmentsNeverReenterTheComposerDuringRelease() = runTest {
        val fixture = openWorkbench()
        val first = fixture.stage("a", verified = true)
        val second = fixture.stage("b", verified = true)
        val deferReply = CompletableDeferred<MessageAcceptance>()
        fixture.host.reply = { deferReply.await() }
        val clientId = requireNotNull(fixture.workbench.enqueueDraft())
        val visibleFrames = mutableListOf<List<String>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            fixture.workbench.state.collect { state -> visibleFrames += state.composerAttachments.map { it.id.value } }
        }
        runCurrent()
        assertEquals(ComposerState.SUBMITTING, fixture.state.composer)
        assertTrue(fixture.visibleIds.isEmpty())
        assertTrue(fixture.uploads.released.isEmpty())

        deferReply.complete(MessageAcceptance("temporary", clientId, authoritative = false))
        runCurrent()
        assertEquals(ComposerState.EDITING, fixture.state.composer)
        assertTrue(fixture.visibleIds.isEmpty())
        assertTrue(fixture.uploads.released.isEmpty())
        val next = fixture.stage("c", verified = true)
        val release = CompletableDeferred<Unit>()
        fixture.uploads.releaseGates[first] = release
        fixture.host.accept(clientId)
        runCurrent()
        assertEquals(listOf(first), fixture.uploads.released)
        assertEquals(listOf(next), fixture.visibleIds)

        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(first, second), fixture.uploads.released)
        assertEquals(listOf(next), fixture.visibleIds)
        assertFalse(visibleFrames.flatten().any { it == first || it == second })
    }

    @Test fun theNextSendAfterAProvisionalReceiptOnlyContainsNewAttachments() = runTest {
        val fixture = openWorkbench()
        fixture.host.reply = { MessageAcceptance("temporary", it.clientMessageId.value, authoritative = false) }
        fixture.stage("a", verified = true)
        val previous = fixture.workbench.enqueueDraft()
        runCurrent()
        assertNull(fixture.workbench.enqueueDraft())

        fixture.stage("b", verified = true)
        val next = fixture.workbench.enqueueDraft()
        runCurrent()
        assertEquals(listOf(previous, next), fixture.host.requests.map { it.clientMessageId.value })
        assertEquals(listOf(listOf("remote_a"), listOf("remote_b")), fixture.host.requests.map { it.attachmentIds })
        assertTrue(fixture.visibleIds.isEmpty())
    }

    @Test fun failedSendRestoresOriginalAttachmentAndPreservesNextDraftAndLimit() = runTest {
        val fixture = openWorkbench()
        val previous = fixture.stage("a", verified = true)
        val reply = CompletableDeferred<MessageAcceptance>()
        fixture.host.reply = { reply.await() }
        fixture.workbench.editDraft("previous draft")
        fixture.workbench.enqueueDraft()
        runCurrent()
        assertEquals(9, fixture.workbench.availableAttachmentSlots)

        fixture.workbench.editDraft("next draft")
        val next = (1..9).map { fixture.stage("next-$it", verified = true) }
        fixture.stage("excess", verified = true)
        assertEquals(next, fixture.visibleIds)
        assertEquals(0, fixture.workbench.availableAttachmentSlots)
        reply.completeExceptionally(IllegalStateException("SEND_REJECTED"))
        runCurrent()

        assertEquals(setOf(previous) + next, fixture.visibleIds.toSet())
        assertEquals(10, fixture.visibleIds.size)
        assertEquals("next draft", fixture.state.draft)
        assertEquals(0, fixture.workbench.availableAttachmentSlots)
    }

    @Test fun remoteRejectionAfterProvisionalReceiptRestoresTheOriginalAttachment() = runTest {
        val fixture = openWorkbench()
        fixture.host.reply = { MessageAcceptance("temporary", it.clientMessageId.value, authoritative = false) }
        val previous = fixture.stage("a", verified = true)
        fixture.workbench.editDraft("original draft")
        val clientId = requireNotNull(fixture.workbench.enqueueDraft())
        runCurrent()
        assertTrue(fixture.visibleIds.isEmpty())

        fixture.workbench.editDraft("next draft")
        val next = fixture.stage("b", verified = true)
        fixture.host.reject(clientId)
        runCurrent()

        assertEquals(setOf(previous, next), fixture.visibleIds.toSet())
        assertEquals("next draft", fixture.state.draft)
        assertEquals(clientId, fixture.host.requests.single().clientMessageId.value)
        assertTrue(fixture.uploads.released.isEmpty())
    }

    @Test fun remoteDeliveryStatusReleasesProvisionalAttachmentWithoutASeparateMessageAck() = runTest {
        val fixture = openWorkbench()
        fixture.host.reply = { MessageAcceptance("temporary", it.clientMessageId.value, authoritative = false) }
        val previous = fixture.stage("a", verified = true)
        val clientId = requireNotNull(fixture.workbench.enqueueDraft())
        runCurrent()
        val next = fixture.stage("b", verified = true)

        fixture.host.delivered(clientId)
        runCurrent()

        assertEquals(listOf(previous), fixture.uploads.released)
        assertEquals(listOf(next), fixture.visibleIds)
        assertEquals(9, fixture.workbench.availableAttachmentSlots)
    }

    @Test fun queueReceiptKeepsAttachmentsUntilTheAgentAcceptsOrRejects() = runTest {
        val fixture = openWorkbench()
        fixture.workbench.editDraft("current turn")
        fixture.workbench.enqueueDraft()
        runCurrent()
        fixture.host.reply = {
            MessageAcceptance("queued", it.clientMessageId.value, delivery = MessageDeliveryMode.QUEUE, authoritative = false)
        }
        val first = fixture.stage("a", verified = true)
        val firstClient = requireNotNull(fixture.workbench.enqueueDraft(MessageDeliveryMode.QUEUE))
        runCurrent()
        assertEquals(MessageDeliveryMode.QUEUE, fixture.host.requests.last().delivery)
        assertTrue("本地入队不能提前释放暂存", fixture.uploads.released.isEmpty())
        assertTrue(fixture.visibleIds.isEmpty())

        fixture.host.delivered(firstClient)
        runCurrent()
        assertEquals(listOf(first), fixture.uploads.released)
        assertTrue(fixture.visibleIds.isEmpty())

        val second = fixture.stage("b", verified = true)
        val secondClient = requireNotNull(fixture.workbench.enqueueDraft(MessageDeliveryMode.QUEUE))
        runCurrent()
        assertTrue(fixture.visibleIds.isEmpty())
        fixture.host.reject(secondClient)
        runCurrent()
        assertEquals(listOf(first), fixture.uploads.released)
        assertEquals(listOf(second), fixture.visibleIds)
        assertEquals(secondClient, fixture.workbench.enqueueDraft(MessageDeliveryMode.NORMAL))
    }

    @Test fun undeliveredAttachmentCanRecoverItsUploadWithoutLookingUpAnUnsentMessage() = runTest {
        val fixture = openWorkbench()
        fixture.host.reply = { MessageAcceptance("temporary", it.clientMessageId.value, authoritative = false) }
        val previous = fixture.stage("a", verified = true)
        val clientId = requireNotNull(fixture.workbench.enqueueDraft())
        runCurrent()
        fixture.uploads.transition(previous, AttachmentState.OUTCOME_UNKNOWN)
        fixture.host.reject(clientId, beforeDispatch = true)
        runCurrent()

        assertEquals(listOf(previous), fixture.visibleIds)
        assertTrue(fixture.state.pendingDeliveries.none { it.clientMessageId.value == clientId })
        fixture.workbench.retryAttachment(previous)
        runCurrent()
        assertEquals(listOf(previous), fixture.uploads.retried)
        assertEquals(1, fixture.host.requests.size)
    }

    @Test fun cancellationBeforeDispatchRestoresOnlyItsOwnAttachment() = runTest {
        val fixture = openWorkbench()
        fixture.host.reply = { MessageAcceptance("temporary", it.clientMessageId.value, "unstarted", authoritative = false) }
        val sent = fixture.stage("a", verified = true)
        fixture.workbench.editDraft("待发送的图文")
        val clientId = requireNotNull(fixture.workbench.enqueueDraft())
        runCurrent()
        val next = fixture.stage("b", verified = true)
        fixture.workbench.editDraft("新的草稿")

        fixture.host.cancelBeforeDispatch(clientId)
        runCurrent()

        assertEquals(setOf(sent, next), fixture.visibleIds.toSet())
        assertEquals("新的草稿", fixture.state.draft)
        assertTrue(fixture.uploads.released.isEmpty())
    }

    @Test fun uploadFailureKeepsTheRetryActionAndOriginalSubmission() = runTest {
        val fixture = openWorkbench()
        val first = fixture.stage("a")
        val second = fixture.stage("b", verified = true)
        val clientId = fixture.workbench.enqueueDraft()
        fixture.uploads.transition(first, AttachmentState.RETRYABLE_FAILURE)
        runCurrent()
        assertEquals(listOf(first), fixture.visibleIds)
        assertEquals(AttachmentState.RETRYABLE_FAILURE, fixture.state.composerAttachments.single().state)
        assertTrue(fixture.state.editableAttachments.isEmpty())
        assertTrue(fixture.host.requests.isEmpty())
        assertNull(fixture.workbench.enqueueDraft())

        fixture.workbench.retryAttachment(first)
        runCurrent()
        assertEquals(listOf(first), fixture.uploads.retried)
        assertTrue(fixture.visibleIds.isEmpty())
        fixture.uploads.transition(first, AttachmentState.VERIFIED)
        runCurrent()
        assertEquals(clientId, fixture.host.requests.single().clientMessageId.value)
        assertEquals(listOf("remote_$first", "remote_$second"), fixture.host.requests.single().attachmentIds)
    }

    @Test fun attachmentFailureRestoresOnlyItsOriginalConversation() = runTest {
        val fixture = openWorkbench()
        val previous = fixture.stage("a", verified = true)
        val reply = CompletableDeferred<MessageAcceptance>()
        fixture.host.reply = { reply.await() }
        fixture.workbench.enqueueDraft()
        runCurrent()
        val next = fixture.stage("b", verified = true)
        fixture.workbench.openThread("other")
        runCurrent()
        val otherDraft = fixture.stage("c", verified = true)
        fixture.workbench.openThread(THREAD_ID)
        runCurrent()
        assertEquals(listOf(next), fixture.visibleIds)
        assertEquals(8, fixture.workbench.availableAttachmentSlots)
        fixture.workbench.openThread("other")
        runCurrent()
        reply.completeExceptionally(IllegalStateException("SEND_REJECTED"))
        runCurrent()
        assertEquals(listOf(otherDraft), fixture.visibleIds)

        fixture.workbench.openThread(THREAD_ID)
        runCurrent()
        assertEquals(setOf(previous, next), fixture.visibleIds.toSet())
    }

    @Test fun failureWhileAnotherConversationIsOpenRestoresUntouchedTextWithTheAttachment() = runTest {
        val fixture = openWorkbench()
        val previous = fixture.stage("a", verified = true)
        val reply = CompletableDeferred<MessageAcceptance>()
        fixture.host.reply = { reply.await() }
        fixture.workbench.editDraft("original draft")
        val clientId = requireNotNull(fixture.workbench.enqueueDraft())
        runCurrent()
        fixture.workbench.openThread("other")
        runCurrent()
        reply.completeExceptionally(IllegalStateException("SEND_REJECTED"))
        runCurrent()

        fixture.workbench.openThread(THREAD_ID)
        runCurrent()
        assertEquals("original draft", fixture.state.draft)
        assertEquals(listOf(previous), fixture.visibleIds)
        assertEquals(clientId, fixture.workbench.enqueueDraft())
    }

    private fun TestScope.openWorkbench(): Fixture {
        val host = Host()
        val uploads = Uploads()
        val catalog = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }
        val workbench = WorkbenchController(workbenchTestScope(), host, catalog,
            { ConversationScope("profile", "gateway", "account", "install") }, attachmentCoordinator = uploads,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
        runCurrent()
        workbench.openThread(THREAD_ID)
        runCurrent()
        return Fixture(this, workbench, host, uploads)
    }

    private class Fixture(val scope: TestScope, val workbench: WorkbenchController, val host: Host, val uploads: Uploads) {
        val state: WorkbenchUiState get() = workbench.state.value
        val visibleIds: List<String> get() = state.composerAttachments.map { it.id.value }
        val userRows: List<TimelineEntry> get() = (state.displayedTimeline as Loadable.Ready).value.filter { it.isUser }

        fun stage(id: String, verified: Boolean = false): String {
            uploads.transition(id, if (verified) AttachmentState.VERIFIED else AttachmentState.UPLOADING)
            workbench.addAttachment(LocalAttachmentSelection("$id.png", "image/png",
                AttachmentContentSource { byteArrayOf(1).inputStream() }))
            scope.runCurrent()
            return id
        }
    }

    private class Host : ConversationRepository {
        val requests = mutableListOf<OutgoingMessage>()
        private val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 1)
        var reply: suspend (OutgoingMessage) -> MessageAcceptance = { MessageAcceptance("accepted", it.clientMessageId.value) }
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            Conversation(ConversationId(THREAD_ID), "", 0)
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("UNEXPECTED_BATCH")
        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
            requests += message
            return reply(message)
        }
        override fun observeEvents(scope: ConversationScope) = events
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.CANCELLED)

        suspend fun accept(clientId: String) {
            events.emit(VerifiedConversationEvent.MessageAccepted("acceptance", 1L, "accepted", clientId, ConversationId(THREAD_ID)))
        }

        suspend fun reject(clientId: String, beforeDispatch: Boolean = false) {
            val code = if (beforeDispatch) "REMOTE_SUBMISSION_NOT_SENT" else "REMOTE_SUBMISSION_REJECTED"
            val delivery = PendingDelivery(ClientMessageId(clientId), ConversationId(THREAD_ID), "original draft", 1,
                PendingDeliveryState.FAILED, code, generationId = "generation".takeUnless { beforeDispatch })
            events.emit(VerifiedConversationEvent.PendingDeliveryUpdated("rejection", 2L, delivery))
        }

        suspend fun cancelBeforeDispatch(clientId: String) {
            events.emit(VerifiedConversationEvent.GenerationCancelled("cancel-before-dispatch", 2L, "unstarted",
                ConversationId(THREAD_ID), undispatchedAttachmentClientId = ClientMessageId(clientId)))
        }

        suspend fun delivered(clientId: String) {
            events.emit(VerifiedConversationEvent.MessageStatus("delivered", 2L, ConversationId(THREAD_ID), "accepted",
                ClientMessageId(clientId), AgentMessageStatus.DELIVERED, 1L, null, "generation"))
        }
    }

    private class Uploads : AttachmentDraftCoordinator {
        private val states = mutableMapOf<String, MutableStateFlow<AttachmentDraftState>>()
        val discarded = mutableListOf<String>()
        val retried = mutableListOf<String>()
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
        override fun remoteAttachmentId(draftId: String): String? = "remote_$draftId"
        override suspend fun armSubmission(draftId: String, revision: Long) =
            PendingSubmissionIntent(SubmitIntentId("intent-$draftId"), ClientMessageId("client-$draftId"), revision, "")
        override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)
        override fun retry(draftId: String) {
            retried += draftId
            transition(draftId, AttachmentState.UPLOADING)
        }
        override suspend fun discard(draftId: String) {
            discarded += draftId
        }
        override suspend fun releaseAfterSubmit(draftId: String) {
            released += draftId
            releaseGates[draftId]?.await()
        }
    }

    private companion object {
        const val THREAD_ID = "thread"
    }
}
