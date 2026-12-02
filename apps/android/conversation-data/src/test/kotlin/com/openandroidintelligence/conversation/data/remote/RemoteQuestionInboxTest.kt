package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionOption
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionResult
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteQuestionInboxTest {
    private val form = AgentQuestionForm(questions = listOf(AgentQuestionItem("language", "使用哪种语言？",
        options = listOf(AgentQuestionOption("id-1", "中文")), allowsCustom = false)))
    private val answers = listOf(AgentQuestionAnswer("language", listOf("id-1")))
    private val answer = AgentQuestionAction.Answer(answers)
    private val key = "问题键"

    private fun offer(nextTurn: Boolean = false, respond: suspend (AgentQuestionAction) -> RemoteQuestionResult) =
        RemoteQuestionUpdate.Present(key, form, canSubmit = true, canCancel = !nextTurn,
            nextTurn = nextTurn, respond = respond)

    @Test fun `重复帧保留同一张卡和提交权且明确失败可以重试`() = runTest {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话一")
        val first = CompletableDeferred<RemoteQuestionResult>()
        var writes = 0
        val offer = offer { if (++writes == 1) first.await() else RemoteQuestionResult.ANSWERED }
        inbox.accept("会话一", offer, "轮一")
        val id = flow.value.single().id
        val submission = async { inbox.submit("会话一", id, answer) { true } }
        runCurrent()
        inbox.accept("会话一", offer, "轮一")
        assertEquals(AgentQuestionState.SUBMITTING, flow.value.single().state)
        assertEquals(id, flow.value.single().id)
        assertFalse(inbox.submit("会话一", id, answer) { true })
        assertEquals(1, writes)

        first.complete(RemoteQuestionResult.RETRY)
        assertTrue(submission.await())
        assertTrue(flow.value.single().retryableError)
        assertFalse(inbox.submit("会话一", id, answer) { false })
        assertFalse(inbox.submit("会话二", id, answer) { true })
        assertFalse(inbox.submit("会话一", id, AgentQuestionAction.Answer(emptyList())) { true })
        assertTrue(inbox.submit("会话一", id, answer) { true })
        assertEquals(AgentQuestionState.ANSWERED, flow.value.single().state)
        assertEquals(answers, flow.value.single().answers)
        assertEquals(2, writes)
    }

    @Test fun `未知结果不重发而权威结算覆盖待确认`() = runTest {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        val offer = offer { RemoteQuestionResult.UNKNOWN }
        inbox.accept("会话", offer, "轮一")
        val id = flow.value.single().id
        inbox.submit("会话", id, answer) { true }
        inbox.accept("会话", offer, "轮一")
        assertEquals(AgentQuestionState.CONFIRMING, flow.value.single().state)
        assertFalse(inbox.submit("会话", id, answer) { true })
        inbox.accept("会话", RemoteQuestionUpdate.Ended(key, AgentQuestionState.ANSWERED, answers), null)
        assertEquals(AgentQuestionState.ANSWERED, flow.value.single().state)
        assertEquals(answers, flow.value.single().answers)
    }

    @Test fun `结束旧轮不会关闭迟答且排队等权威结算`() = runTest {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        inbox.accept("会话", offer(nextTurn = true) { RemoteQuestionResult.QUEUED }, "轮一")
        val id = flow.value.single().id
        inbox.endTurn("会话", "轮一", cancelled = true)
        assertEquals(AgentQuestionState.PENDING, flow.value.single().state)
        assertFalse(inbox.submit("会话", id, AgentQuestionAction.Cancel) { true })
        assertTrue(inbox.submit("会话", id, answer) { true })
        assertEquals(AgentQuestionState.QUEUED, flow.value.single().state)
        inbox.remove(RemoteQuestionUpdate.Ended(key, AgentQuestionState.CLOSED))
        assertEquals(AgentQuestionState.CLOSED, flow.value.single().state)
        assertTrue(flow.value.single().answers.isEmpty())
        inbox.accept("会话", offer(nextTurn = true) { RemoteQuestionResult.QUEUED }, "轮二")
        assertFalse(flow.value.single().canSubmit)
    }

    @Test fun `前台回执比迟答投影晚时保留同一问卷供用户再次确认`() = runTest {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        val first = CompletableDeferred<RemoteQuestionResult>()
        inbox.accept("会话", offer { first.await() }.copy(managedByProjection = true), "轮一")
        val id = flow.value.single().id
        inbox.endTurn("会话", "轮一", cancelled = true)
        assertTrue(flow.value.single().canSubmit)
        val submission = async { inbox.submit("会话", id, answer) { true } }
        runCurrent()
        inbox.accept("会话", offer(nextTurn = true) { RemoteQuestionResult.QUEUED }, "轮一")
        assertEquals(AgentQuestionState.SUBMITTING, flow.value.single().state)
        first.complete(RemoteQuestionResult.CLOSED)
        assertTrue(submission.await())
        assertEquals(id, flow.value.single().id)
        assertEquals(AgentQuestionState.PENDING, flow.value.single().state)
        assertTrue(flow.value.single().nextTurn)
        assertTrue(flow.value.single().canSubmit)
        assertFalse(flow.value.single().canCancel)
        assertTrue(inbox.submit("会话", id, answer) { true })
        assertEquals(AgentQuestionState.QUEUED, flow.value.single().state)
    }

    @Test fun `终止只清除对应轮次且断流使旧回执失效`() = runTest {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        val first = CompletableDeferred<RemoteQuestionResult>()
        inbox.accept("会话", offer { first.await() }, "轮一")
        val id = flow.value.single().id
        inbox.endTurn("会话", "过期的轮次", cancelled = true)
        assertEquals(AgentQuestionState.PENDING, flow.value.single().state)
        val submission = async { inbox.submit("会话", id, answer) { true } }
        runCurrent()
        inbox.disconnect("会话")
        first.complete(RemoteQuestionResult.ANSWERED)
        assertTrue(submission.await())
        assertEquals(AgentQuestionState.CLOSED, flow.value.single().state)
        assertFalse(inbox.submit("会话", id, answer) { true })
        inbox.close()
        assertTrue(flow.value.isEmpty())
    }

    @Test fun `同轮中止先于问答成功回执时保留已确认答案`() = runTest {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        val receipt = CompletableDeferred<RemoteQuestionResult>()
        inbox.accept("会话", offer { receipt.await() }, "轮一")
        val id = flow.value.single().id
        val submitted = async { inbox.submit("会话", id, answer) { true } }
        runCurrent()
        inbox.endTurn("会话", "轮一", cancelled = true)
        assertFalse(flow.value.single().canEditAnswers)
        receipt.complete(RemoteQuestionResult.ANSWERED)
        assertTrue(submitted.await())
        assertEquals(AgentQuestionState.ANSWERED, flow.value.single().state)
        assertEquals(answers, flow.value.single().answers)
    }

    @Test fun `跨端移除先于待答帧时不会创建活跃卡片`() {
        val inbox = RemoteQuestionInbox { 10L }
        inbox.remove(RemoteQuestionUpdate.Ended(key, AgentQuestionState.CLOSED))
        inbox.accept("会话", offer { error("不应提交") }, null)
        assertTrue(inbox.observe("会话").value.isEmpty())
    }
}
