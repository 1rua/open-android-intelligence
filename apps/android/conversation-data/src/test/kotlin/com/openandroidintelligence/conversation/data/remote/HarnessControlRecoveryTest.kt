package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalSubmissionOutcome
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessControlRecoveryTest : HarnessSharedEventsFixture() {
    @Test fun `直接跟随会话正常结束时释放临时事件订阅`() = runTest {
        val channel = FakeHost()
        val follow = async { HarnessSessionCarrier(channel).followWithApprovalSource("session-1").toList() }
        runCurrent()
        assertEquals(setOf(EVENTS, "session/follow"), channel.activeStreams.values.toSet())
        channel.end("session/follow")
        runCurrent()
        assertTrue(follow.isCompleted)
        follow.await()
        assertTrue(channel.activeStreams.isEmpty())
    }

    @Test fun `共享控制流断开后显式重试只重开控制流并应用新基线`() = runTest {
        val channel = FakeHost()
        val follows = HarnessSessionCarrier(channel).sessionFollows(backgroundScope)
        val first = mutableListOf<RemoteFollowFrame>()
        val second = mutableListOf<RemoteFollowFrame>()
        backgroundScope.launch { follows.open("session-1").collect { first += it } }
        backgroundScope.launch { follows.open("session-2").collect { second += it } }
        runCurrent()
        val opened = channel.activeStreams.toMap()
        val originalControl = opened.entries.single { it.value == CONTROL }.key
        channel.frame(EVENTS, obj("type" to "ready", "clientId" to "原审批客户端"))
        channel.frame(EVENTS, approvalFrame("原审批"))
        channel.frame(CONTROL, controlBaseline(1, listOf(activeQuestion("已答"), activeQuestion("已撤回"))))
        runCurrent()
        val offers = first.mapNotNull { it.questionUpdate }.filterIsInstance<RemoteQuestionUpdate.Present>()
        val approval = checkNotNull(first.single { it.value.text("eventId") == "原审批" }.approvalSource)
        assertEquals(2, offers.size)

        channel.end(CONTROL)
        runCurrent()
        assertEquals("QUESTION_CONTROL_UNAVAILABLE", first.last().controlFailureCode())
        assertEquals("QUESTION_CONTROL_UNAVAILABLE", second.last().controlFailureCode())
        assertEquals(opened.filterValues { it != CONTROL }, channel.activeStreams)
        assertTrue(approval.isOpen)

        repeat(3) { follows.restoreSharedSubscriptions?.invoke() }
        runCurrent()
        assertEquals(mapOf(CONTROL to 2, "session/follow" to 2, EVENTS to 1),
            channel.opens.groupingBy { it.requiredText("endpoint") }.eachCount())
        val replacement = channel.activeStreams.entries.single { it.value == CONTROL }.key
        assertTrue(replacement != originalControl)
        assertEquals(opened.filterValues { it != CONTROL }, channel.activeStreams.filterValues { it != CONTROL })
        assertEquals("QUESTION_CONTROL_UNAVAILABLE", first.last().controlFailureCode())

        val settled = obj("callId" to "已答", "answers" to listOf(obj("id" to "q1", "selected" to listOf("继续"))))
        channel.frame(CONTROL, controlBaseline(2, listOf(activeQuestion("新待答")), listOf(settled)))
        runCurrent()
        assertEquals(listOf(
            RemoteQuestionUpdate.Ended(offers[0].key, AgentQuestionState.ANSWERED, listOf(AgentQuestionAnswer("q1", listOf("继续")))),
            RemoteQuestionUpdate.Ended(offers[1].key, AgentQuestionState.CLOSED),
        ), first.mapNotNull { it.questionUpdate }.filterIsInstance<RemoteQuestionUpdate.Ended>())
        assertTrue(first.mapNotNull { it.questionUpdate }.filterIsInstance<RemoteQuestionUpdate.Present>().last().nextTurn)
        assertTrue(second.none { it.questionUpdate != null })
        assertEquals(RemoteSharedEventsStatus.Ready, first.last().questionControlStatus)
        assertEquals(RemoteSharedEventsStatus.Ready, second.last().questionControlStatus)
        channel.receipt = obj("accepted" to true)
        assertEquals(ApprovalSubmissionOutcome.SUBMITTED, approval.submit("原审批", "session-1", ApprovalChoice.ONCE)?.outcome)
        assertEquals("原审批客户端", channel.replies.single().text("clientId"))
    }

    @Test fun `事件流恢复后仍保留控制流提示直到 Host 基线到达`() = runTest {
        val channel = FakeHost()
        val follows = HarnessSessionCarrier(channel).sessionFollows(backgroundScope)
        val received = mutableListOf<RemoteFollowFrame>()
        backgroundScope.launch { follows.open("session-1").collect { received += it } }
        runCurrent()
        channel.frame(EVENTS, obj("type" to "ready", "clientId" to "旧客户端"))
        channel.end(CONTROL, reason = "failed")
        runCurrent()
        assertEquals("QUESTION_CONTROL_UNAVAILABLE", received.last().controlFailureCode())
        channel.end(EVENTS)
        runCurrent()
        assertEquals("HARNESS_EVENTS_UNAVAILABLE", (received.last().sharedEventsStatus as? RemoteSharedEventsStatus.Failed)?.failure?.code)

        follows.restoreSharedSubscriptions?.invoke()
        runCurrent()
        channel.frame(EVENTS, obj("type" to "ready", "clientId" to "新客户端"))
        runCurrent()
        assertEquals(RemoteSharedEventsStatus.Ready, received.last().sharedEventsStatus)
        assertEquals("QUESTION_CONTROL_UNAVAILABLE", received.last { it.questionControlStatus != null }.controlFailureCode())
        channel.frame(CONTROL, obj("type" to "baseline", "value" to obj()))
        runCurrent()
        assertEquals("QUESTION_CONTROL_UNAVAILABLE", received.last { it.questionControlStatus != null }.controlFailureCode())
        channel.frame(CONTROL, controlBaseline(2, emptyList()))
        runCurrent()
        assertEquals(RemoteSharedEventsStatus.Ready, received.last().questionControlStatus)
        assertNull(received.last().sharedEventsStatus)
    }

    @Test fun `跟随流重开后补收缺席期间的控制流就绪状态`() = runTest {
        val channel = FakeHost()
        val follows = HarnessSessionCarrier(channel).sessionFollows(backgroundScope)
        val keeping = mutableListOf<RemoteFollowFrame>()
        backgroundScope.launch { follows.open("session-2").collect { keeping += it } }
        runCurrent()
        channel.frame(CONTROL, controlBaseline(1, emptyList()))
        runCurrent()
        assertEquals(RemoteSharedEventsStatus.Ready, keeping.last { it.questionControlStatus != null }.questionControlStatus)

        val original = mutableListOf<RemoteFollowFrame>()
        val originalFollow = backgroundScope.launch { follows.open("session-1").collect { original += it } }
        runCurrent()
        assertEquals(RemoteSharedEventsStatus.Ready, original.last { it.questionControlStatus != null }.questionControlStatus)
        channel.end(CONTROL)
        runCurrent()
        assertEquals("QUESTION_CONTROL_UNAVAILABLE", original.last { it.questionControlStatus != null }.controlFailureCode())
        originalFollow.cancel()
        runCurrent()

        follows.restoreSharedSubscriptions?.invoke()
        runCurrent()
        channel.frame(CONTROL, controlBaseline(2, emptyList()))
        runCurrent()
        assertEquals(RemoteSharedEventsStatus.Ready, keeping.last { it.questionControlStatus != null }.questionControlStatus)

        val reopened = mutableListOf<RemoteFollowFrame>()
        backgroundScope.launch { follows.open("session-1").collect { reopened += it } }
        runCurrent()
        assertEquals(RemoteSharedEventsStatus.Ready, reopened.single { it.questionControlStatus != null }.questionControlStatus)
        assertEquals(2, channel.opens.count { it.text("endpoint") == CONTROL })
    }

    @Test fun `重开跟随流接受固定 Host 在缓存快照后补发的同会话结算`() = runTest {
        val channel = FakeHost()
        val follows = HarnessSessionCarrier(channel).sessionFollows(backgroundScope)
        val original = mutableListOf<RemoteFollowFrame>()
        val originalFollow = backgroundScope.launch { follows.open("session-1").collect { original += it } }
        runCurrent()
        channel.frame(FOLLOW, followSnapshot("session-1", 1, listOf(activeQuestion("已问"))))
        runCurrent()
        val offer = original.mapNotNull { it.questionUpdate }.filterIsInstance<RemoteQuestionUpdate.Present>().single()
        channel.end(FOLLOW)
        runCurrent()
        assertTrue(originalFollow.isCompleted)

        val reopened = mutableListOf<RemoteFollowFrame>()
        backgroundScope.launch { follows.open("session-1").collect { reopened += it } }
        runCurrent()
        val row = obj("callId" to "已问", "answers" to listOf(obj("id" to "q1", "selected" to listOf("继续"))))
        val view = obj("active" to emptyList<JsonValue>(), "settled" to listOf(row))
        val refresh = obj("type" to "projection", "key" to "userQuestions", "seq" to 3, "value" to view)
        channel.frame(FOLLOW, followSnapshot("session-2", 3, emptyList(), listOf(row)))
        channel.frame(FOLLOW, followSnapshot("session-1", 2, emptyList()))
        channel.frame(CONTROL, refresh)
        channel.frame(FOLLOW, obj("type" to "projection", "sessionId" to "session-2", "key" to "userQuestions", "seq" to 3, "value" to view))
        runCurrent()
        assertTrue(reopened.none { it.questionUpdate != null })

        channel.frame(FOLLOW, refresh)
        runCurrent()
        assertEquals(RemoteQuestionUpdate.Ended(offer.key, AgentQuestionState.ANSWERED, listOf(AgentQuestionAnswer("q1", listOf("继续")))),
            reopened.mapNotNull { it.questionUpdate }.single())
    }
}
