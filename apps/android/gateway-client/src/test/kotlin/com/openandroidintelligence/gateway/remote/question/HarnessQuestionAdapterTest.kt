package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessQuestionAdapterTest {
    @Test fun `普通作答按原事件身份编码并确认收到`() = runTest {
        val test = Fixture(backgroundScope)
        test.adapter.acceptEvent(waterfall())
        assertTrue(test.updates.isEmpty())
        test.ready()
        test.adapter.acceptEvent(waterfall(session = "其他会话"))
        assertTrue(test.updates.isEmpty())
        test.adapter.acceptEvent(waterfall())

        val offer = test.present()
        assertTrue(offer.canSubmit && offer.canCancel)
        assertFalse(offer.managedByProjection || offer.nextTurn)
        assertEquals("方向", offer.form.questions.single().title)
        assertEquals("优先处理", offer.form.questions.single().options.first().description)
        assertEquals(RemoteQuestionResult.UNSUPPORTED_ANSWER, offer.reply(AgentQuestionAction.Answer(emptyList())))
        assertTrue(test.calls.isEmpty())
        assertEquals(RemoteQuestionResult.RECEIVED, offer.reply())
        assertEquals(RemoteQuestionResult.RECEIVED, offer.reply())
        assertEquals(listOf(EVENT_RESULT to obj("clientId" to "client-1", "eventId" to "event-1", "outcome" to
            obj("kind" to "result", "value" to encodedAnswer))), test.calls)
        assertTrue(test.updates.none { it is RemoteQuestionUpdate.Ended })
    }

    @Test fun `取消原事件发送 ASK_CANCELLED，空回执只证明收到`() = runTest {
        val test = Fixture(backgroundScope)
        test.ready()
        test.adapter.acceptEvent(waterfall())
        val offer = test.present()

        assertEquals(RemoteQuestionResult.RECEIVED, offer.reply(AgentQuestionAction.Cancel))
        assertEquals("ASK_CANCELLED", test.calls.single().second.field("outcome").field("error").text("code"))
        assertTrue(test.updates.none { it is RemoteQuestionUpdate.Ended })
        test.adapter.acceptEvent(cancelFrame())
        assertEquals(RemoteQuestionUpdate.Ended(offer.key, AgentQuestionState.CLOSED), test.updates.last())
        assertEquals(RemoteQuestionResult.CLOSED, offer.reply())
        assertEquals(1, test.calls.size)
    }

    @Test fun `普通 cancel 可来自另一端，在写入前和写入中都只关闭`() = runTest {
        val test = Fixture(backgroundScope)
        test.ready()
        test.adapter.acceptEvent(waterfall())
        val offer = test.present()
        test.adapter.acceptEvent(cancelFrame())
        assertEquals(RemoteQuestionUpdate.Ended(offer.key, AgentQuestionState.CLOSED), test.updates.last())
        assertEquals(RemoteQuestionResult.CLOSED, offer.reply(AgentQuestionAction.Cancel))

        val receipt = CompletableDeferred<JsonValue>()
        test.receipt = { receipt.await() }
        test.adapter.acceptEvent(waterfall(id = "event-2"))
        val writing = test.present()
        val reply = async { writing.reply(AgentQuestionAction.Cancel) }
        runCurrent()
        test.adapter.acceptEvent(cancelFrame("event-2"))
        receipt.complete(ack())
        assertEquals(RemoteQuestionResult.CLOSED, reply.await())
        assertEquals(RemoteQuestionUpdate.Ended(writing.key, AgentQuestionState.CLOSED), test.updates.last())
        assertEquals(1, test.calls.size)
    }

    @Test fun `断开事件源令旧回调失效，新 ready 绑定新客户端身份`() = runTest {
        val test = Fixture(backgroundScope)
        test.ready()
        test.adapter.acceptEvent(waterfall())
        val first = test.present()
        test.adapter.closeEventSource()
        test.adapter.acceptEvent(waterfall())
        assertEquals(RemoteQuestionUpdate.Ended(first.key, AgentQuestionState.CLOSED, recoverable = true), test.updates.last())
        assertEquals(RemoteQuestionResult.CLOSED, first.reply())
        assertTrue(test.calls.isEmpty())

        test.ready("client-2")
        test.adapter.acceptEvent(waterfall())
        val second = test.present()
        assertEquals(first.key, second.key)
        assertEquals(RemoteQuestionResult.RECEIVED, second.reply())
        assertEquals("client-2", test.calls.single().second.text("clientId"))
    }

    @Test fun `同一事件源重开只恢复断流撤下的普通题`() = runTest {
        val test = Fixture(backgroundScope)
        test.ready()
        test.adapter.acceptEvent(waterfall())
        val first = test.present()
        test.adapter.acceptEvent(obj("type" to "remote-stream-closed"))
        assertEquals(RemoteQuestionUpdate.Ended(first.key, AgentQuestionState.CLOSED, recoverable = true), test.updates.last())

        test.ready()
        test.adapter.acceptEvent(waterfall())
        val restored = test.present()
        assertEquals(first.key, restored.key)
        assertEquals(RemoteQuestionResult.CLOSED, first.reply())
        assertEquals(RemoteQuestionResult.RECEIVED, restored.reply())
        assertEquals("client-1", test.calls.single().second.text("clientId"))

        test.adapter.acceptEvent(cancelFrame())
        val settled = RemoteQuestionUpdate.Ended(first.key, AgentQuestionState.CLOSED)
        assertEquals(settled, test.updates.last())
        test.adapter.closeEventSource()
        test.ready("client-2")
        test.adapter.acceptEvent(waterfall())
        assertEquals(settled, test.updates.last())
        assertEquals(RemoteQuestionResult.CLOSED, restored.reply())
    }

    @Test fun `未发送可重试，未知拒绝不能再次写入`() = runTest {
        val test = Fixture(backgroundScope)
        test.ready()
        test.adapter.acceptEvent(waterfall())
        val offer = test.present()
        test.receipt = { throw RemoteRpcException("TRANSPORT_CLOSED", RemoteDeliveryOutcome.NOT_SENT) }
        assertEquals(RemoteQuestionResult.RETRY, offer.reply())

        test.receipt = { obj("ok" to true, "value" to obj("ok" to false, "error" to obj("code" to "UNVERIFIED_FAILURE"))) }
        assertEquals(RemoteQuestionResult.UNKNOWN, offer.reply())
        assertEquals(RemoteQuestionResult.UNKNOWN, offer.reply())
        assertEquals(2, test.calls.size)
    }

    @Test fun `timed 等到 attachWait 开窗才允许填写，并在超时后等待 continued`() = runTest {
        val test = Fixture(backgroundScope)
        test.ready()
        test.adapter.acceptProjection(snapshot(1, active("open")))
        val projected = test.present()
        assertTrue(projected.managedByProjection)
        assertFalse(projected.canSubmit || projected.canCancel)
        assertNull(projected.respond)

        test.adapter.acceptEvent(waterfall(timed = true))
        test.adapter.acceptEvent(waterfall(timed = true))
        runCurrent()
        val foreground = test.present()
        assertEquals(projected.key, foreground.key)
        assertTrue(foreground.canSubmit && foreground.canCancel)
        assertNotNull(foreground.deadlineAtMillis)
        assertEquals(listOf(obj("agentId" to SESSION, "callId" to CALL)), test.attachArguments)

        advanceTimeBy(1_000)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("ASK_TIMED_OUT", test.calls.single().second.field("outcome").field("error").text("code"))
        assertEquals(RemoteQuestionResult.CLOSED, foreground.reply())
        assertFalse(test.present().canSubmit || test.present().nextTurn)
        assertEquals(1, test.released)

        test.adapter.acceptProjection(controlChange(2, active("continued")))
        test.adapter.acceptEvent(cancelFrame())
        val continued = test.present()
        assertEquals(foreground.key, continued.key)
        assertTrue(continued.canSubmit && continued.nextTurn && continued.managedByProjection)
        assertFalse(continued.canCancel)
        assertNull(continued.deadlineAtMillis)
        assertEquals(RemoteQuestionResult.CLOSED, continued.reply(AgentQuestionAction.Cancel))

        test.receipt = { ack(true) }
        assertEquals(RemoteQuestionResult.QUEUED, continued.reply())
        assertEquals("userQuestions/answer" to obj("agentId" to SESSION, "callId" to CALL, "answer" to encodedAnswer),
            test.calls.last())
        val settled = listOf(obj("callId" to CALL, "answers" to listOf(obj("id" to "q1", "selected" to listOf("第二项")))))
        test.adapter.acceptProjection(snapshot(3, emptyList(), settled))
        assertEquals(RemoteQuestionUpdate.Ended(continued.key, AgentQuestionState.ANSWERED,
            listOf(AgentQuestionAnswer("q1", listOf("第二项")))), test.updates.last())
        test.adapter.acceptProjection(controlChange(2, active("continued")))
        assertEquals(1, test.updates.count { it is RemoteQuestionUpdate.Ended })
        assertTrue(test.updates.last() is RemoteQuestionUpdate.Ended)
    }

    @Test fun `撤销未进入投影的计时题后由新的权威投影结算`() = runTest {
        val test = Fixture(backgroundScope)
        test.ready()
        test.adapter.acceptProjection(snapshot(1, emptyList()))
        test.adapter.acceptEvent(waterfall(timed = true))
        runCurrent()
        val foreground = test.present()
        assertTrue(foreground.canSubmit && foreground.canCancel)

        test.adapter.acceptProjection(snapshot(2, emptyList()))
        assertTrue(test.present().canSubmit)
        test.adapter.acceptEvent(cancelFrame())
        assertFalse(test.present().canSubmit || test.present().canCancel)
        test.adapter.acceptProjection(snapshot(2, emptyList()))
        test.adapter.acceptProjection(snapshot(1, emptyList()))
        test.adapter.acceptProjection(obj("type" to "projection", "sessionId" to SESSION, "seq" to 3,
            "key" to "userQuestions", "value" to obj("active" to emptyList<JsonValue>())))
        assertTrue(test.updates.none { it is RemoteQuestionUpdate.Ended })

        test.adapter.acceptProjection(controlChange(3, emptyList()))
        assertEquals(listOf(RemoteQuestionUpdate.Ended(foreground.key, AgentQuestionState.CLOSED)),
            test.updates.filterIsInstance<RemoteQuestionUpdate.Ended>())
        assertEquals(RemoteQuestionResult.CLOSED, foreground.reply())
        assertTrue(test.calls.isEmpty())
    }

    @Test fun `计时题结算后同一源的旧前台事件不可重开`() = runTest {
        val test = Fixture(backgroundScope)
        test.ready()
        test.adapter.acceptEvent(waterfall(timed = true))
        runCurrent()
        val foreground = test.present()
        test.adapter.acceptProjection(snapshot(1, active("open")))
        test.adapter.acceptProjection(snapshot(2, emptyList()))
        val ended = RemoteQuestionUpdate.Ended(foreground.key, AgentQuestionState.CLOSED)
        assertEquals(ended, test.updates.last())

        test.adapter.acceptEvent(waterfall(timed = true))
        runCurrent()
        assertEquals(ended, test.updates.last())
        assertEquals(1, test.attachArguments.size)
    }

    @Test fun `撤销原事件后保留权威投影中仍待答的计时题`() = runTest {
        val test = Fixture(backgroundScope)
        test.ready()
        test.adapter.acceptEvent(waterfall(timed = true))
        runCurrent()
        val foreground = test.present()

        test.adapter.acceptEvent(cancelFrame())
        test.adapter.acceptProjection(snapshot(1, active("continued")))
        val continued = test.present()
        assertEquals(foreground.key, continued.key)
        assertTrue(continued.nextTurn && continued.canSubmit)
        assertFalse(continued.canCancel)
        assertTrue(test.updates.none { it is RemoteQuestionUpdate.Ended })
        test.receipt = { ack(true) }
        assertEquals(RemoteQuestionResult.QUEUED, continued.reply())
        assertEquals("userQuestions/answer", test.calls.single().first)
    }

    @Test fun `前台回复在途时不并发送 timeout，确定未发送后才放行`() = runTest {
        val test = Fixture(backgroundScope)
        val receipt = CompletableDeferred<Unit>()
        test.receipt = { args ->
            if (args.field("outcome").text("kind") == "result") {
                receipt.await()
                throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.NOT_SENT)
            }
            ack()
        }
        test.ready()
        test.adapter.acceptEvent(waterfall(timed = true))
        runCurrent()
        val offer = test.present()
        val answer = async { offer.reply() }
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, test.calls.size)
        receipt.complete(Unit)
        assertEquals(RemoteQuestionResult.RETRY, answer.await())
        runCurrent()
        assertEquals(2, test.calls.size)
        assertEquals("ASK_TIMED_OUT", test.calls.last().second.field("outcome").field("error").text("code"))
    }

    @Test fun `打开的等待正常结束后不再主动超时`() = runTest {
        val test = Fixture(backgroundScope).apply { attach = { flowOf(obj("remainingMs" to 1_000)) } }
        test.ready()
        test.adapter.acceptEvent(waterfall(timed = true))
        runCurrent()
        assertFalse(test.present().canSubmit)
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(test.calls.isEmpty())
    }

    @Test fun `没有逻辑首帧时不会发布可提交的 timed 问卷`() = runTest {
        val test = Fixture(backgroundScope).apply { attach = { emptyFlow() } }
        test.ready()
        test.adapter.acceptEvent(waterfall(timed = true))
        runCurrent()
        assertTrue(test.updates.isEmpty())
        assertTrue(test.calls.isEmpty())
    }

    @Test fun `control baseline 恢复迟答，明确 false 结束并停用当前回调`() = runTest {
        val test = Fixture(backgroundScope)
        test.adapter.acceptProjection(obj("type" to "baseline", "value" to obj("projections" to
            obj("other-session" to projectionBlock(5, active("continued"), emptyList())))))
        assertTrue(test.updates.isEmpty())
        test.adapter.acceptProjection(obj("type" to "baseline", "value" to obj("projections" to
            obj(SESSION to projectionBlock(5, active("continued"), emptyList())))))
        val restored = test.present()
        assertTrue(restored.nextTurn && restored.managedByProjection)
        assertTrue(test.attachArguments.isEmpty())
        test.receipt = { ack(false) }
        assertEquals(RemoteQuestionResult.CLOSED, restored.reply())
        assertEquals(RemoteQuestionResult.CLOSED, restored.reply())
        assertEquals(1, test.calls.size)
        test.adapter.acceptProjection(obj("type" to "projection", "sessionId" to SESSION, "seq" to 6,
            "key" to "userQuestions", "value" to obj("active" to emptyList<Any>(), "settled" to emptyList<Any>())))
        assertEquals(RemoteQuestionUpdate.Ended(restored.key, AgentQuestionState.CLOSED), test.updates.last())
    }

    @Test fun `重开 follow 的首个快照可结算旧卡，后续投影不会撤回已知答案`() = runTest {
        val previous = Fixture(backgroundScope)
        previous.adapter.acceptProjection(snapshot(1, active("continued")))
        val originalKey = previous.present().key
        val reopened = Fixture(backgroundScope)
        val answer = AgentQuestionAnswer("q1", listOf("第二项"))
        val settled = listOf(obj("callId" to CALL, "answers" to listOf(obj("id" to "q1", "selected" to answer.selectedOptionIds))))

        reopened.adapter.acceptProjection(snapshot(3, emptyList(), settled))
        reopened.adapter.acceptProjection(snapshot(3, emptyList(), settled))
        reopened.adapter.acceptProjection(snapshot(2, active("continued")))
        reopened.adapter.acceptProjection(snapshot(4, active("continued")))
        reopened.ready()
        reopened.adapter.acceptEvent(waterfall(timed = true))

        assertEquals(listOf(RemoteQuestionUpdate.Ended(originalKey, AgentQuestionState.ANSWERED, listOf(answer))), reopened.updates)
        assertTrue(reopened.attachArguments.isEmpty())
    }

    @Test fun `无本地题目的 control 基线仅发出同会话的权威结算`() = runTest {
        val previous = Fixture(backgroundScope)
        previous.adapter.acceptProjection(snapshot(1, active("continued")))
        val reopened = Fixture(backgroundScope)
        val answer = AgentQuestionAnswer("q1", emptyList(), "自定义答案")
        val settled = listOf(obj("callId" to CALL, "answers" to listOf(obj("id" to "q1", "selected" to emptyList<String>(),
            "custom" to answer.customText))))
        val block = projectionBlock(2, emptyList(), settled)
        reopened.adapter.acceptProjection(obj("type" to "baseline", "value" to obj("projections" to obj("其他会话" to block))))
        assertTrue(reopened.updates.isEmpty())

        reopened.adapter.acceptProjection(obj("type" to "baseline", "value" to obj("projections" to obj(SESSION to block))))

        assertEquals(RemoteQuestionUpdate.Ended(previous.present().key, AgentQuestionState.ANSWERED, listOf(answer)),
            reopened.updates.single())
    }

    @Test fun `迟答只在用户主动提交时再次发出且由 Host 拒绝重复入队`() = runTest {
        val test = Fixture(backgroundScope)
        test.adapter.acceptProjection(snapshot(1, active("continued")))
        val offer = test.present()
        test.receipt = { ack(true) }
        assertEquals(RemoteQuestionResult.QUEUED, offer.reply())
        test.adapter.acceptProjection(snapshot(2, active("continued")))
        assertEquals(1, test.calls.size)
        test.receipt = { obj("ok" to false, "error" to obj("code" to "REPLY_QUEUED")) }
        assertEquals(RemoteQuestionResult.QUEUED, offer.reply())
        test.receipt = { ack(true) }
        assertEquals(RemoteQuestionResult.QUEUED, offer.reply())
        assertEquals(3, test.calls.size)
    }

    @Test fun `本端迟答在途时保留投影结算的真实答案`() = runTest {
        val test = Fixture(backgroundScope)
        test.adapter.acceptProjection(snapshot(1, active("continued")))
        val offer = test.present()
        val receipt = CompletableDeferred<JsonValue>()
        test.receipt = { receipt.await() }
        val reply = async { offer.reply() }
        runCurrent()
        val other = AgentQuestionAnswer("q1", listOf("第二项"))
        test.adapter.acceptProjection(snapshot(2, emptyList(),
            listOf(obj("callId" to CALL, "answers" to listOf(obj("id" to "q1", "selected" to other.selectedOptionIds))))))
        receipt.complete(ack(true))
        assertEquals(RemoteQuestionResult.CLOSED, reply.await())
        assertEquals(RemoteQuestionUpdate.Ended(offer.key, AgentQuestionState.ANSWERED, listOf(other)), test.updates.last())
    }

    @Test fun `连接作用域取消后停止计时且不重发写入`() = runTest {
        val test = Fixture(backgroundScope)
        test.ready()
        test.adapter.acceptEvent(waterfall(timed = true))
        runCurrent()
        val offer = test.present()
        backgroundScope.cancel()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(RemoteQuestionResult.CLOSED, offer.reply())
        assertTrue(test.calls.isEmpty())
        assertEquals(1, test.released)
    }

    private class Fixture(scope: CoroutineScope) {
        val calls = mutableListOf<Pair<String, JsonValue.JObject>>()
        val attachArguments = mutableListOf<JsonValue.JObject>()
        val updates = mutableListOf<RemoteQuestionUpdate>()
        var released = 0
        var receipt: suspend (JsonValue.JObject) -> JsonValue = { ack() }
        var attach: () -> Flow<JsonValue> = {
            flow {
                try {
                    emit(obj("remainingMs" to 1_000))
                    awaitCancellation()
                } finally {
                    released++
                }
            }
        }
        val adapter = HarnessQuestionAdapter(
            SESSION,
            scope,
            call = { endpoint, args -> calls += endpoint to args; receipt(args) },
            attachWait = { args -> attachArguments += args; attach() },
            emit = { updates += it },
        )

        suspend fun ready(clientId: String = "client-1") = adapter.acceptEvent(obj("type" to "ready", "clientId" to clientId))
        fun present() = updates.last() as RemoteQuestionUpdate.Present
    }

    private companion object {
        const val SESSION = "测试会话"
        const val CALL = "call-1"
        const val EVENT_RESULT = "\$events/result"
        val questions = listOf(obj("id" to "q1", "question" to "选择哪一项？", "header" to "方向",
            "options" to listOf(obj("label" to "第一项", "description" to "优先处理"), obj("label" to "第二项"))))
        val action = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("q1", listOf("第一项"))))
        val encodedAnswer = obj("answers" to listOf(obj("id" to "q1", "selected" to listOf("第一项"))))

        suspend fun RemoteQuestionUpdate.Present.reply(action: AgentQuestionAction = HarnessQuestionAdapterTest.action) =
            requireNotNull(respond)(action)

        fun waterfall(id: String = "event-1", session: String = SESSION, timed: Boolean = false): JsonValue {
            val request = if (timed) obj("questions" to questions, "wait" to obj("timed" to true, "callId" to CALL))
                else obj("questions" to questions)
            return obj("type" to "waterfall", "event" to "user-questions/request", "agentId" to session,
                "eventId" to id, "request" to request)
        }

        fun cancelFrame(id: String = "event-1") = obj("type" to "cancel", "eventId" to id)
        fun ack(value: Boolean? = null) = obj("ok" to true, "value" to obj("ok" to true, "value" to value))
        fun active(state: String) = listOf(obj("callId" to CALL, "state" to state, "questions" to questions))
        fun projectionBlock(seq: Int, active: List<JsonValue>, settled: List<JsonValue>) = obj("asOfSeq" to seq,
            "values" to obj("userQuestions" to obj("active" to active, "settled" to settled)))

        fun snapshot(seq: Int, active: List<JsonValue>, settled: List<JsonValue> = emptyList()) =
            obj("type" to "snapshot", "header" to obj("id" to SESSION), "projections" to projectionBlock(seq, active, settled))

        fun controlChange(seq: Int, active: List<JsonValue>) = obj("type" to "projection", "sessionId" to SESSION, "seq" to seq,
            "changes" to listOf(obj("key" to "userQuestions", "val" to obj("active" to active, "settled" to emptyList<Any>()))))
    }
}
