package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchPausedSendDraftTest : WorkbenchSendFixture() {
    @Test fun `同页未发送回执没有轮次号时也立即撤下原请求的用户气泡`() = runTest {
        val fixture = object : WorkbenchSendPersistenceFixture() {}
        val repo = WorkbenchSendPersistenceFixture.EmptyHostHistory().apply { initiationOnly = true }
        val controller = with(fixture) { controller(repo) }
        try {
            controller.openThread("conv_a"); runCurrent()
            controller.editDraft("未派发"); controller.sendDraft(); runCurrent()
            val original = repo.messages.single()
            repo.events.emit(VerifiedConversationEvent.PendingDeliveryUpdated("not-sent", 1,
                PendingDelivery(original.clientMessageId, ConversationId("conv_a"), original.text, 0,
                    PendingDeliveryState.FAILED, "REMOTE_SUBMISSION_NOT_SENT")))
            runCurrent()
            val rows = (controller.state.value.timeline as Loadable.Ready).value
            assertEquals(emptyList<String>(), rows.filter { it.isUser }.map { it.text })
            assertEquals("REMOTE_SUBMISSION_NOT_SENT", rows.single { it.failureDiagnostic }.submissionFailureCode)
            assertEquals(original.text, controller.state.value.draft)
        } finally { controller.close() }
    }

    @Test fun `正式受理早于提交返回时迟到的失败不能回填已受理原文`() = runTest {
        val fixture = object : WorkbenchSendPersistenceFixture() {}
        val gate = CompletableDeferred<Unit>()
        val repo = WorkbenchSendPersistenceFixture.EmptyHostHistory().apply { ordinaryGates["conv_a"] = gate }
        val store = WorkbenchSendPersistenceFixture.MemoryPersistence()
        val controller = with(fixture) { controller(repo, store) }
        try {
            controller.openThread("conv_a"); runCurrent()
            controller.editDraft("已受理"); controller.sendDraft(); runCurrent()
            val original = repo.messages.single()
            repo.events.emit(VerifiedConversationEvent.MessageAccepted("accepted", 1,
                "id", original.clientMessageId.value, ConversationId("conv_a")))
            runCurrent()
            gate.completeExceptionally(IllegalStateException("REMOTE_SUBMISSION_NOT_SENT"))
            runCurrent()
            assertEquals(LocalSubmissionState.ACCEPTED, store.loadSendAtoms("conv_a").single().submissionState)
            assertEquals("", controller.state.value.draft)
            assertEquals(listOf(original.text), fixture.userTexts(controller))
        } finally { controller.close() }
    }

    @Test fun `原生未发送回执归还文字且保留原请求号`() = runTest {
        verifyNativeReply(PendingDeliveryState.FAILED, "REMOTE_SUBMISSION_NOT_SENT", expected = "原文")
    }

    @Test fun `切页后原生断线或已受理不恢复可再次发送的原文`() = runTest {
        verifyNativeReply(PendingDeliveryState.OUTCOME_UNKNOWN, "REMOTE_SUBMISSION_OUTCOME_UNKNOWN", expected = "")
        verifyNativeReply(PendingDeliveryState.FAILED, "REMOTE_SUBMISSION_NOT_SENT", expected = "", accepted = true)
    }

    @Test fun `用户后来改写或主动清空都优先于旧请求退稿`() = runTest {
        for (edited in listOf("新草稿", "")) {
            verifyNativeReply(PendingDeliveryState.FAILED, "REMOTE_SUBMISSION_NOT_SENT", expected = edited, edited = edited)
        }
    }

    private suspend fun TestScope.verifyNativeReply(
        state: PendingDeliveryState, code: String, expected: String, edited: String? = null, accepted: Boolean = false,
    ) {
        val fixture = object : WorkbenchSendPersistenceFixture() {}
        val repo = WorkbenchSendPersistenceFixture.EmptyHostHistory().apply {
            initiationOnly = true
            commitOrdinaryMessage = false
            queryFailure = true
        }
        val store = WorkbenchSendPersistenceFixture.MemoryPersistence()
        val controller = with(fixture) { controller(repo, store) }
        try {
            controller.openThread("conv_a"); runCurrent()
            controller.editDraft("原文"); controller.sendDraft(); runCurrent()
            val original = repo.messages.single()
            if (edited != null) controller.editDraft(edited)
            controller.openThread("conv_b"); runCurrent()
            val thread = ConversationId("conv_a")
            if (accepted) {
                repo.events.emit(VerifiedConversationEvent.MessageAccepted("accepted", 1, "id", original.clientMessageId.value, thread))
                runCurrent()
            }
            repo.events.emit(VerifiedConversationEvent.PendingDeliveryUpdated("delivery", 2,
                PendingDelivery(original.clientMessageId, thread, original.text, 0, state, code, generationId = "host-turn")))
            runCurrent()
            assertEquals("", controller.state.value.draft)
            controller.openThread("conv_a"); runCurrent()
            assertEquals(expected, controller.state.value.draft)
            if (expected == "原文") {
                repo.initiationOnly = false
                controller.sendDraft(); runCurrent()
                assertEquals(2, repo.messages.size)
                assertEquals(original.clientMessageId, repo.messages.last().clientMessageId)
                assertEquals(0, repo.queries)
            }
        } finally { controller.close() }
    }

    @Test fun `切换会话后明确未发送的纯文字原稿回到原会话输入框`() = runTest {
        val result = CompletableDeferred<MessageAcceptance>()
        val repo = object : RecordingRepository() {
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
                sent += message
                return result.await()
            }
        }
        val controller = controller(repo)
        try {
            controller.openThread("conv_a"); runCurrent()
            controller.editDraft("原会话纯文字")
            controller.sendDraft(); runCurrent()
            assertEquals(1, repo.sent.size)
            controller.openThread("conv_b"); runCurrent()
            controller.editDraft("另一个会话的草稿")
            result.completeExceptionally(IllegalStateException("REMOTE_SUBMISSION_NOT_SENT"))
            runCurrent()
            assertEquals("另一个会话的草稿", controller.state.value.draft)
            controller.openThread("conv_a"); runCurrent()
            assertEquals("原会话纯文字", controller.state.value.draft)
        } finally { controller.cancel() }
    }
}
