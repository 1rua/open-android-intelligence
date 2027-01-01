package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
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
        val fixture = openAttachmentWorkbench()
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
        val fixture = openAttachmentWorkbench()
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
        val fixture = openAttachmentWorkbench()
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
        val fixture = openAttachmentWorkbench()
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
        val fixture = openAttachmentWorkbench()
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
        val fixture = openAttachmentWorkbench()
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
        val fixture = openAttachmentWorkbench()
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

    @Test fun lateQueueReceiptDoesNotHideTheAlreadyAcceptedMessage() = runTest {
        val fixture = openAttachmentWorkbench()
        val reply = fixture.deferQueueReceipt()
        val attachment = fixture.stage("queued", verified = true)
        val client = requireNotNull(fixture.workbench.enqueueDraft(MessageDeliveryMode.QUEUE))
        runCurrent()
        fixture.host.accept(client, messageId = "accepted-queued")
        runCurrent()
        assertEquals("accepted-queued", fixture.userRows.single { it.clientMessageId?.value == client }.key)

        reply.complete(queueReceipt(client))
        runCurrent()
        val row = fixture.userRows.single { it.clientMessageId?.value == client }
        assertEquals("accepted-queued", row.key)
        assertFalse(row.localPlaceholder)
        assertTrue(fixture.state.pendingDeliveries.none { it.clientMessageId.value == client })
        assertEquals(LocalSubmissionState.ACCEPTED, fixture.persistedSubmission(client))
        assertEquals(listOf(attachment), fixture.uploads.released)
        assertEquals(ComposerState.EDITING, fixture.state.composer)
    }

    @Test fun lateQueueReceiptDoesNotReinsertTheAlreadyUnsentMessage() = runTest {
        val fixture = openAttachmentWorkbench()
        val reply = fixture.deferQueueReceipt()
        val attachment = fixture.stage("queued", verified = true)
        val client = requireNotNull(fixture.workbench.enqueueDraft(MessageDeliveryMode.QUEUE))
        runCurrent()
        fixture.host.reject(client, beforeDispatch = true)
        runCurrent()
        assertEquals(LocalSubmissionState.FAILED, fixture.persistedSubmission(client))

        reply.complete(queueReceipt(client))
        runCurrent()
        assertEquals(listOf(attachment), fixture.visibleIds)
        assertTrue(fixture.state.pendingDeliveries.none { it.clientMessageId.value == client })
        assertEquals(LocalSubmissionState.FAILED, fixture.persistedSubmission(client))
        assertTrue(fixture.uploads.released.isEmpty())
        assertEquals(ComposerState.EDITING, fixture.state.composer)
    }

    @Test fun dispatchResultDoesNotRegressWhenQueueReceiptArrivesLate() = runTest {
        for (unknown in listOf(true, false)) {
            val fixture = openAttachmentWorkbench()
            val reply = fixture.deferQueueReceipt()
            val attachment = fixture.stage("queued", verified = true)
            val client = requireNotNull(fixture.workbench.enqueueDraft(MessageDeliveryMode.QUEUE))
            runCurrent()
            fixture.host.deliveryState(client, PendingDeliveryState.QUEUED)
            runCurrent()
            if (unknown) fixture.host.deliveryState(client, PendingDeliveryState.OUTCOME_UNKNOWN, "REMOTE_SUBMISSION_OUTCOME_UNKNOWN")
            else fixture.host.cancelBeforeDispatch(client)
            runCurrent()
            reply.complete(queueReceipt(client))
            runCurrent()
            val pending = fixture.state.pendingDeliveries.singleOrNull { it.clientMessageId.value == client }
            assertEquals(if (unknown) PendingDeliveryState.OUTCOME_UNKNOWN else null, pending?.state)
            assertEquals(if (unknown) LocalSubmissionState.OUTCOME_UNKNOWN else LocalSubmissionState.FAILED, fixture.persistedSubmission(client))
            // 迟到的入队回执不能重新占用已经退回输入栏的附件，结果未知时仍需核对原消息。
            assertEquals(listOf(attachment), fixture.visibleIds)
        }
    }

    @Test fun queuedCommitUnknownRecoversTheOriginalUploadAndMessageAfterSwitchingBack() = runTest {
        val fixture = openAttachmentWorkbench(withMedia = true)
        val reply = fixture.deferQueueReceipt()
        val attachment = fixture.stage("queued", verified = true)
        fixture.workbench.editDraft("A 的原始文件消息")
        val client = requireNotNull(fixture.workbench.enqueueDraft(MessageDeliveryMode.QUEUE))
        reply.complete(queueReceipt(client))
        runCurrent()
        fixture.workbench.openThread("other")
        runCurrent()
        val other = fixture.stage("other", verified = true)
        fixture.workbench.editDraft("B 的草稿")
        fixture.uploads.transition(attachment, AttachmentState.OUTCOME_UNKNOWN)
        fixture.host.reject(client, beforeDispatch = true)
        runCurrent()
        assertEquals(listOf(other), fixture.visibleIds)
        assertEquals("B 的草稿", fixture.state.draft)

        fixture.workbench.openThread(ATTACHMENT_THREAD)
        runCurrent()
        assertEquals("A 的原始文件消息", fixture.state.draft)
        assertEquals(AttachmentState.OUTCOME_UNKNOWN, fixture.state.composerAttachments.single { it.id.value == attachment }.state)
        fixture.workbench.retryAttachment(attachment)
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to attachment), fixture.uploads.retriedSources)
        assertTrue(fixture.uploads.retried.isEmpty())
        assertEquals(2, fixture.host.requests.size)
        fixture.host.reply = { MessageAcceptance("accepted-retry", it.clientMessageId.value) }
        assertEquals(client, fixture.workbench.enqueueDraft())
        runCurrent()
        assertEquals(ATTACHMENT_THREAD, fixture.host.targets.last())
        assertEquals(client, fixture.host.requests.last().clientMessageId.value)
        assertEquals(listOf("remote_$attachment"), fixture.host.requests.last().attachmentIds)
    }

    @Test fun historicalUnsentCodeStillRecoversTheOriginalUploadOnResend() = runTest {
        val fixture = openAttachmentWorkbench(withMedia = true)
        val attachment = fixture.stage("file", verified = true)
        fixture.workbench.editDraft("原始文件")
        fixture.host.reply = {
            fixture.uploads.transition(attachment, AttachmentState.OUTCOME_UNKNOWN)
            error("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:REMOTE_ATTACHMENT_OUTCOME_UNKNOWN")
        }
        val client = requireNotNull(fixture.workbench.enqueueDraft())
        runCurrent()
        assertEquals(LocalSubmissionState.FAILED, fixture.persistedSubmission(client))
        fixture.workbench.openThread("other")
        runCurrent()
        fixture.workbench.openThread(ATTACHMENT_THREAD)
        runCurrent()

        fixture.workbench.retryAttachment(attachment)
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to attachment), fixture.uploads.retriedSources)
        fixture.host.reply = { MessageAcceptance("accepted-retry", it.clientMessageId.value) }
        assertEquals(client, fixture.workbench.enqueueDraft())
        runCurrent()
        assertEquals(client, fixture.host.requests.last().clientMessageId.value)
    }

    @Test fun repeatedUnsentMessagesCanRecoverTheSameUploadAfterSwitching() = runTest {
        val fixture = openAttachmentWorkbench(withMedia = true)
        val attachment = fixture.stage("file", verified = true)
        fixture.host.reply = { error("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:RPC_TIMEOUT") }
        fixture.workbench.editDraft("first attempt")
        val first = fixture.workbench.enqueueDraft()
        runCurrent()
        assertEquals(listOf(attachment), fixture.visibleIds)
        assertTrue(fixture.userRows.flatMap { it.attachments }.isEmpty())
        fixture.workbench.editDraft("second attempt")
        val second = requireNotNull(fixture.workbench.enqueueDraft())
        runCurrent()
        assertTrue(first != second)
        fixture.workbench.openThread("other")
        fixture.uploads.transition(attachment, AttachmentState.OUTCOME_UNKNOWN)
        runCurrent()
        fixture.workbench.openThread(ATTACHMENT_THREAD)
        runCurrent()
        fixture.workbench.retryAttachment(attachment)
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to attachment), fixture.uploads.retriedSources)
        assertTrue(fixture.uploads.retried.isEmpty())
        assertEquals(second, fixture.workbench.enqueueDraft())
    }

    @Test fun undeliveredAttachmentCanRecoverItsUploadWithoutLookingUpAnUnsentMessage() = runTest {
        val fixture = openAttachmentWorkbench()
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
        val fixture = openAttachmentWorkbench()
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
        val fixture = openAttachmentWorkbench()
        val first = fixture.stage("a")
        val second = fixture.stage("b", verified = true)
        val clientId = fixture.workbench.enqueueDraft()
        val next = fixture.stage("next", verified = true)
        fixture.workbench.editDraft("下一条草稿")
        val frames = mutableListOf<WorkbenchUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            fixture.workbench.state.collect { frames += it }
        }
        fixture.uploads.transition(first, AttachmentState.RETRYABLE_FAILURE)
        runCurrent()
        assertEquals(setOf(first, next), fixture.visibleIds.toSet())
        assertEquals(AttachmentState.RETRYABLE_FAILURE, fixture.state.composerAttachments.single { it.id.value == first }.state)
        assertTrue(fixture.userRows.none { it.clientMessageId?.value == clientId })
        assertEquals(listOf(next), fixture.state.editableAttachments.map { it.id.value })
        assertTrue(fixture.host.requests.isEmpty())
        assertNull(fixture.workbench.enqueueDraft())

        fixture.workbench.retryAttachment(first)
        runCurrent()
        assertEquals(listOf(first), fixture.uploads.retried)
        assertEquals(listOf(next), fixture.visibleIds)
        assertEquals(clientId, fixture.userRows.single().clientMessageId?.value)
        fixture.uploads.transition(first, AttachmentState.VERIFIED)
        runCurrent()
        assertEquals(clientId, fixture.host.requests.single().clientMessageId.value)
        assertEquals(listOf("remote_$first", "remote_$second"), fixture.host.requests.single().attachmentIds)
        assertEquals("下一条草稿", fixture.state.draft)
        assertTrue(frames.none { it.showsAttachmentInBothPlaces(first) })
    }

    @Test fun removingFailedValidationCancelsOnlyTheOriginalFrozenSubmission() = runTest {
        val fixture = openAttachmentWorkbench()
        val first = fixture.stage("first")
        fixture.workbench.editDraft("原消息")
        val clientId = fixture.workbench.enqueueDraft()
        val next = fixture.stage("next", verified = true)
        fixture.workbench.editDraft("")
        fixture.uploads.transition(first, AttachmentState.RETRYABLE_FAILURE)
        runCurrent()
        assertEquals(setOf(first, next), fixture.visibleIds.toSet())
        assertTrue(fixture.userRows.none { it.clientMessageId?.value == clientId })

        fixture.workbench.removeAttachment(first)
        runCurrent()
        assertEquals(listOf(first), fixture.uploads.discarded)
        assertEquals(listOf(next), fixture.visibleIds)
        assertEquals("", fixture.state.draft)
        assertEquals(ComposerState.EDITING, fixture.state.composer)
        assertTrue(fixture.userRows.none { it.clientMessageId?.value == clientId })
        assertTrue(fixture.host.requests.isEmpty())
    }

    @Test fun attachmentFailureRestoresOnlyItsOriginalConversation() = runTest {
        val fixture = openAttachmentWorkbench()
        val previous = fixture.stage("a", verified = true)
        val reply = CompletableDeferred<MessageAcceptance>()
        fixture.host.reply = { reply.await() }
        fixture.workbench.enqueueDraft()
        runCurrent()
        val next = fixture.stage("b", verified = true)
        fixture.workbench.openThread("other")
        runCurrent()
        val otherDraft = fixture.stage("c", verified = true)
        fixture.workbench.openThread(ATTACHMENT_THREAD)
        runCurrent()
        assertEquals(listOf(next), fixture.visibleIds)
        assertEquals(8, fixture.workbench.availableAttachmentSlots)
        fixture.workbench.openThread("other")
        runCurrent()
        reply.completeExceptionally(IllegalStateException("SEND_REJECTED"))
        runCurrent()
        assertEquals(listOf(otherDraft), fixture.visibleIds)

        fixture.workbench.openThread(ATTACHMENT_THREAD)
        runCurrent()
        assertEquals(setOf(previous, next), fixture.visibleIds.toSet())
    }

    @Test fun failureWhileAnotherConversationIsOpenRestoresUntouchedTextWithTheAttachment() = runTest {
        val fixture = openAttachmentWorkbench()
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

        fixture.workbench.openThread(ATTACHMENT_THREAD)
        runCurrent()
        assertEquals("original draft", fixture.state.draft)
        assertEquals(listOf(previous), fixture.visibleIds)
        assertEquals(clientId, fixture.workbench.enqueueDraft())
    }

    private fun WorkbenchUiState.showsAttachmentInBothPlaces(draftId: String): Boolean =
        composerAttachments.any { it.id.value == draftId } &&
            (displayedTimeline as? Loadable.Ready)?.value.orEmpty().any { row -> row.attachments.any { it.draftId == draftId } }

    private fun AttachmentSubmissionFixture.deferQueueReceipt(): CompletableDeferred<MessageAcceptance> {
        workbench.editDraft("当前轮次")
        requireNotNull(workbench.enqueueDraft())
        scope.runCurrent()
        return CompletableDeferred<MessageAcceptance>().also { deferred -> host.reply = { deferred.await() } }
    }

    private fun queueReceipt(client: String) =
        MessageAcceptance("queued", client, delivery = MessageDeliveryMode.QUEUE, authoritative = false)

    private fun AttachmentSubmissionFixture.persistedSubmission(client: String): LocalSubmissionState =
        persistence.loadSendAtoms(ATTACHMENT_THREAD).single { it.clientMessageId.value == client }.submissionState
}
