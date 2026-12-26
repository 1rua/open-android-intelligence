package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionOption
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionResult
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import com.openandroidintelligence.gateway.remote.question.cursorQuestionRemoval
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
    private val key = "acp:cursor:approval:question-1"

    private fun attentionRemoval() = requireNotNull(cursorQuestionRemoval(obj("type" to "remove", "itemId" to key)))

    private fun offer(nextTurn: Boolean = false, respond: suspend (AgentQuestionAction) -> RemoteQuestionResult) =
        RemoteQuestionUpdate.Present(key, form, canSubmit = true, canCancel = !nextTurn,
            nextTurn = nextTurn, respond = respond)

    @Test fun `宿主回传已答结果也不能把敏感选项写入卡片`() {
        val inbox = RemoteQuestionInbox { 10L }
        val secret = form.copy(questions = listOf(form.questions.single().copy(isSecret = true)))
        val request = offer { RemoteQuestionResult.ANSWERED }.copy(form = secret)
        inbox.accept("thread", request, "turn")
        inbox.accept("thread", RemoteQuestionUpdate.Ended(key, AgentQuestionState.ANSWERED, answers), "turn")
        val card = inbox.observe("thread").value.single()
        assertEquals(AgentQuestionState.ANSWERED, card.state)
        assertTrue(card.answers.isEmpty())
    }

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

    @Test fun `收件箱淘汰后 Host 重发可恢复同一张待答卡片`() = runTest {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        inbox.accept("会话", offer { error("已撤下的回调不应执行") }, "轮一")
        val id = flow.value.single().id

        inbox.remove(attentionRemoval())
        assertEquals(AgentQuestionState.CLOSED, flow.value.single().state)
        assertFalse(inbox.submit("会话", id, answer) { true })
        inbox.accept("会话", offer { RemoteQuestionResult.ANSWERED }, "轮一")
        assertEquals(id, flow.value.single().id)
        assertEquals(AgentQuestionState.PENDING, flow.value.single().state)
        assertTrue(inbox.submit("会话", id, answer) { true })
        assertEquals(answers, flow.value.single().answers)
    }

    @Test fun `收件箱移除先于首次待答帧时不屏蔽 Host 待答请求`() {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        inbox.remove(attentionRemoval())
        assertTrue(flow.value.isEmpty())

        inbox.accept("会话", offer { RemoteQuestionResult.ANSWERED }, "轮一")
        assertEquals(AgentQuestionState.PENDING, flow.value.single().state)
        assertTrue(flow.value.single().canEditAnswers)
    }

    @Test fun `收件箱移除后仅由同轮明确中止补全中性关闭状态`() {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        val offer = offer { RemoteQuestionResult.ANSWERED }
        inbox.accept("会话", offer, "提交时的轮次")
        inbox.remove(attentionRemoval())
        assertEquals(AgentQuestionState.CLOSED, flow.value.single().state)

        inbox.endTurn("会话", "其他轮次", cancelled = true)
        assertEquals(AgentQuestionState.CLOSED, flow.value.single().state)
        inbox.endTurn("会话", "Host 轮次", cancelled = false, submittedAlias = "提交时的轮次")
        assertEquals(AgentQuestionState.CLOSED, flow.value.single().state)
        inbox.endTurn("会话", "Host 轮次", cancelled = true, submittedAlias = "提交时的轮次")
        assertEquals(AgentQuestionState.CANCELLED, flow.value.single().state)
        inbox.accept("会话", offer, "Host 轮次")
        assertEquals(AgentQuestionState.CANCELLED, flow.value.single().state)
    }

    @Test fun `接管后未绑定轮次的问卷先被移除仍可接收本轮取消`() {
        for (sawRunning in listOf(false, true)) {
            val inbox = RemoteQuestionInbox { 10L }
            val flow = inbox.observe("会话")
            inbox.accept("会话", offer { RemoteQuestionResult.ANSWERED }, null)
            inbox.remove(attentionRemoval())
            if (sawRunning) {
                inbox.bindTurn("会话", "刚接管的轮次")
                inbox.endTurn("会话", "更早的轮次", cancelled = true)
                assertEquals(AgentQuestionState.CLOSED, flow.value.single().state)
            }
            inbox.endTurn("会话", "刚接管的轮次", cancelled = true)
            assertEquals(AgentQuestionState.CANCELLED, flow.value.single().state)
        }
    }

    @Test fun `无轮次的问卷正常结束后不会被下一轮取消改写`() {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        inbox.accept("会话", offer { RemoteQuestionResult.ANSWERED }, null)
        inbox.remove(attentionRemoval())
        inbox.endTurn("会话", "已正常结束的轮次", cancelled = false)
        inbox.bindTurn("会话", "下一轮")
        inbox.endTurn("会话", "下一轮", cancelled = true)
        assertEquals(AgentQuestionState.CLOSED, flow.value.single().state)
    }

    @Test fun `答复在途时收件箱移除和重发不开放重复提交`() = runTest {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        val receipt = CompletableDeferred<RemoteQuestionResult>()
        inbox.accept("会话", offer { receipt.await() }, "轮一")
        val id = flow.value.single().id
        val submission = async { inbox.submit("会话", id, answer) { true } }
        runCurrent()
        inbox.remove(attentionRemoval())
        inbox.accept("会话", offer { RemoteQuestionResult.ANSWERED }, "轮一")
        assertEquals(id, flow.value.single().id)
        assertEquals(AgentQuestionState.SUBMITTING, flow.value.single().state)
        assertFalse(inbox.submit("会话", id, answer) { true })

        receipt.complete(RemoteQuestionResult.RETRY)
        assertTrue(submission.await())
        assertEquals(AgentQuestionState.PENDING, flow.value.single().state)
        assertTrue(flow.value.single().retryableError)
        assertTrue(inbox.submit("会话", id, answer) { true })
        assertEquals(answers, flow.value.single().answers)
    }

    @Test fun `同轮中止与收件箱移除的两种顺序都只允许同一次确认答案补全取消`() = runTest {
        for (removeFirst in listOf(true, false)) {
            val inbox = RemoteQuestionInbox { 10L }
            val flow = inbox.observe("会话")
            val receipt = CompletableDeferred<RemoteQuestionResult>()
            inbox.accept("会话", offer { receipt.await() }, "轮一")
            val id = flow.value.single().id
            val submitted = async { inbox.submit("会话", id, answer) { true } }
            runCurrent()

            if (removeFirst) inbox.remove(attentionRemoval())
            inbox.endTurn("会话", "轮一", cancelled = true)
            assertEquals(AgentQuestionState.CANCELLED, flow.value.single().state)
            if (!removeFirst) inbox.remove(attentionRemoval())
            assertEquals(AgentQuestionState.CANCELLED, flow.value.single().state)
            assertFalse(inbox.submit("会话", id, answer) { true })

            receipt.complete(RemoteQuestionResult.ANSWERED)
            assertTrue(submitted.await())
            assertEquals(AgentQuestionState.ANSWERED, flow.value.single().state)
            assertEquals(answers, flow.value.single().answers)

            inbox.remove(attentionRemoval())
            inbox.endTurn("会话", "轮一", cancelled = true)
            inbox.accept("会话", offer { error("已确认答案不应重新提交") }, "轮一")
            assertEquals(id, flow.value.single().id)
            assertEquals(AgentQuestionState.ANSWERED, flow.value.single().state)
            assertEquals(answers, flow.value.single().answers)
        }
    }

    @Test fun `同轮取消后关闭回执与断流撤销均保留已取消`() = runTest {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        val receipt = CompletableDeferred<RemoteQuestionResult>()
        val offer = offer { receipt.await() }
        inbox.accept("会话", offer, "轮一")
        val id = flow.value.single().id
        val submitted = async { inbox.submit("会话", id, answer) { true } }
        runCurrent()

        inbox.endTurn("会话", "轮一", cancelled = true)
        inbox.accept("会话", RemoteQuestionUpdate.Ended(key, AgentQuestionState.CLOSED, recoverable = true), null)
        inbox.accept("会话", RemoteQuestionUpdate.Ended(key, AgentQuestionState.CLOSED), null)
        receipt.complete(RemoteQuestionResult.CLOSED)
        assertTrue(submitted.await())
        inbox.disconnect("会话")
        inbox.accept("会话", offer, "轮一")
        assertEquals(id, flow.value.single().id)
        assertEquals(AgentQuestionState.CANCELLED, flow.value.single().state)
        assertFalse(inbox.submit("会话", id, answer) { true })
        assertTrue(flow.value.single().answers.isEmpty())
    }

    @Test fun `事件源重开使用新回调并使旧源未完成的提交失效`() = runTest {
        val inbox = RemoteQuestionInbox { 10L }
        val flow = inbox.observe("会话")
        val oldReceipt = CompletableDeferred<RemoteQuestionResult>()
        val oldOffer = offer { oldReceipt.await() }.copy(key = "harness:event:原事件源")
        inbox.accept("会话", oldOffer, "轮一")
        val id = flow.value.single().id
        val submitting = async { inbox.submit("会话", id, answer) { true } }
        runCurrent()
        inbox.accept("会话", RemoteQuestionUpdate.Ended(oldOffer.key, AgentQuestionState.CLOSED, recoverable = true), null)
        assertEquals(AgentQuestionState.CLOSED, flow.value.single().state)
        assertFalse(inbox.submit("会话", id, answer) { true })

        val replay = oldOffer.copy(respond = { RemoteQuestionResult.RECEIVED })
        inbox.accept("会话", replay, "轮一")
        oldReceipt.complete(RemoteQuestionResult.CLOSED)
        assertTrue(submitting.await())
        assertEquals(id, flow.value.single().id)
        assertEquals(AgentQuestionState.PENDING, flow.value.single().state)
        assertTrue(inbox.submit("会话", id, answer) { true })
        assertEquals(AgentQuestionState.RECEIVED, flow.value.single().state)

        inbox.accept("会话", RemoteQuestionUpdate.Ended(oldOffer.key, AgentQuestionState.CLOSED), null)
        inbox.accept("会话", replay, "轮一")
        assertFalse(inbox.submit("会话", id, answer) { true })
        assertEquals(AgentQuestionState.CLOSED, flow.value.single().state)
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

    @Test fun `明确结束先于待答帧时不会创建活跃卡片`() {
        val inbox = RemoteQuestionInbox { 10L }
        inbox.remove(RemoteQuestionUpdate.Ended(key, AgentQuestionState.CLOSED))
        inbox.accept("会话", offer { error("不应提交") }, null)
        assertTrue(inbox.observe("会话").value.isEmpty())
    }
}
