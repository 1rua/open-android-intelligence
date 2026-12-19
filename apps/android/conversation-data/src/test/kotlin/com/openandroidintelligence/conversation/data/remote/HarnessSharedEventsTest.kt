package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.ApprovalSubmissionOutcome
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.openandroidintelligence.conversation.model.ApprovalId

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessSharedEventsTest : HarnessSharedEventsFixture() {
    @Test fun `打开八个 DSH 会话只占用十条订阅并在仓储关闭时释放`() = runTest {
        val channel = FakeHost()
        val repository = repository(channel)
        try {
            for (number in 1..8) {
                repository.timeline(thread("session-$number"), PageRequest())
                runCurrent()
            }
            assertEquals(mapOf("session/follow" to 8, "session/control" to 1, EVENTS to 1),
                channel.activeStreams.values.groupingBy { it }.eachCount())
            assertEquals(0, channel.rejectedOpens)
        } finally {
            repository.close()
        }
        assertTrue(channel.activeStreams.isEmpty())
    }

    @Test fun `用共享事件身份重放普通和计时问题并只处理当前会话的取消`() = runTest {
        val channel = FakeHost()
        val late = thread("session-2")
        val repository = repository(channel, active = { late })
        try {
            repository.timeline(thread("session-1"), PageRequest())
            runCurrent()
            channel.frame(EVENTS, obj("type" to "ready", "clientId" to "共有客户端"))
            channel.asked("session-2", "已取消")
            channel.frame(EVENTS, obj("type" to "cancel", "eventId" to "已取消"))
            channel.asked("session-2", "普通")
            channel.asked("session-2", "计时", callId = "原工具调用")
            repository.timeline(late, PageRequest())
            runCurrent()
            channel.frame("userQuestions/attachWait", obj("remainingMs" to 30_000))
            runCurrent()

            assertTrue(repository.cards(thread("session-1")).isEmpty())
            val (ordinary, timed) = repository.cards(late)
            assertTrue(ordinary.canSubmit)
            assertFalse(ordinary.nextTurn)
            assertEquals(null, ordinary.deadlineAtMillis)
            assertTrue(timed.canSubmit && timed.deadlineAtMillis != null)
            val attach = channel.opens.single { it.text("endpoint") == "userQuestions/attachWait" }
            assertEquals(obj("agentId" to "session-2", "callId" to "原工具调用"), attach.at("payload")?.at("args"))
            val answer = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("q1", customText = "继续")))
            for (card in listOf(ordinary, timed)) assertTrue(repository.submitQuestionAction(late, card.id, answer))
            assertEquals(listOf("普通", "计时"), channel.replies.map { it.text("eventId") })
            assertTrue(channel.replies.all { it.text("clientId") == "共有客户端" })

            channel.frame(EVENTS, obj("type" to "cancel", "eventId" to "普通"))
            runCurrent()
            assertEquals(AgentQuestionState.CLOSED, repository.cards(late).first().state)
        } finally {
            repository.close()
        }
    }

    @Test fun `重开会话时只重放还未收到回执的审批`() = runTest {
        val channel = FakeHost()
        val approvals = mutableListOf<VerifiedConversationEvent.ApprovalRequested>()
        val resolved = mutableListOf<VerifiedConversationEvent.ApprovalResolved>()
        val repository = repository(channel) {
            if (it is VerifiedConversationEvent.ApprovalRequested) approvals += it
            if (it is VerifiedConversationEvent.ApprovalResolved) resolved += it
        }
        val conversationId = thread("session-1")
        try {
            repository.timeline(conversationId, PageRequest())
            runCurrent()
            channel.frame(EVENTS, obj("type" to "ready", "clientId" to "共有客户端"))
            for (id in listOf("空回执", "已接收", "待处理")) {
                channel.frame(EVENTS, obj("type" to "waterfall", "event" to "approval/request", "agentId" to "session-1",
                    "eventId" to id, "request" to obj("toolName" to id, "callId" to "call-$id")))
            }
            runCurrent()
            assertEquals(3, approvals.size)
            channel.receipt = JsonValue.JNull
            repository.submitApprovalDecision(approvals[0].request.approvalId, ApprovalChoice.ONCE)
            channel.receipt = obj("ok" to true, "value" to obj("accepted" to true))
            repository.submitApprovalDecision(approvals[1].request.approvalId, ApprovalChoice.ONCE)

            channel.end("session/follow")
            runCurrent()
            repository.timeline(conversationId, PageRequest())
            runCurrent()
            assertEquals(3, approvals.size)
            assertEquals(1, channel.opens.count { it.text("endpoint") == EVENTS })
            val original = approvals[2].request.approvalId
            channel.receipt = obj("ok" to true, "value" to obj("decision" to "allowed-once"))
            assertEquals(ApprovalSubmissionOutcome.SUBMITTED,
                repository.submitApprovalDecision(original, ApprovalChoice.ONCE).outcome)
            assertEquals(listOf("空回执", "已接收", "待处理"), channel.replies.map { it.text("eventId") })
            channel.audit("asked", 1, "id" to "audit-id", "callId" to "call-待处理")
            channel.audit("decided", 2, "id" to "audit-id", "outcome" to "allowed-once")
            runCurrent()
            assertEquals(original, resolved.single().approvalId)
            assertEquals(ApprovalOutcome.ALLOWED_ONCE, resolved.single().outcome)
        } finally {
            repository.close()
        }
    }

    @Test fun `事件流中断后同会话重试恢复共享订阅而不重开正文流`() = runTest {
        val channel = FakeHost()
        val approvals = mutableListOf<VerifiedConversationEvent.ApprovalRequested>()
        val repository = repository(channel) { if (it is VerifiedConversationEvent.ApprovalRequested) approvals += it }
        val conversationId = thread("session-1")
        try {
            repository.timeline(conversationId, PageRequest())
            runCurrent()
            channel.frame(EVENTS, obj("type" to "ready", "clientId" to "断开前"))
            channel.asked("session-1", "断开前的题")
            val pendingApproval = obj("type" to "waterfall", "event" to "approval/request", "agentId" to "session-1",
                "eventId" to "原待办审批", "request" to obj("toolName" to "审批"))
            channel.frame(EVENTS, pendingApproval)
            runCurrent()
            val originalApprovalId = approvals.single().request.approvalId
            val originalQuestion = repository.cards(conversationId).single()
            assertEquals(AgentQuestionState.PENDING, originalQuestion.state)

            assertInterrupted(channel, repository, conversationId, originalApprovalId)

            val retries = List(2) { async { repository.timeline(conversationId, PageRequest()) } }
            retries.forEach { it.await() }
            runCurrent()
            assertEquals(mapOf("session/follow" to 1, "session/control" to 1, EVENTS to 2),
                channel.opens.groupingBy { it.requiredText("endpoint") }.eachCount())
            channel.frame(EVENTS, obj("type" to "ready", "clientId" to "重试客户端"))
            channel.asked("session-1", "断开前的题")
            channel.frame(EVENTS, pendingApproval)
            channel.frame(EVENTS, obj("type" to "waterfall", "event" to "approval/request", "agentId" to "session-1",
                "eventId" to "新审批", "request" to obj("toolName" to "审批")))
            runCurrent()
            assertNull(repository.streamFailureDetail.first())
            assertEquals(originalQuestion.id, repository.cards(conversationId).single().id)
            assertEquals(AgentQuestionState.PENDING, repository.cards(conversationId).single().state)
            assertEquals(2, approvals.size)
            assertEquals(originalApprovalId, approvals.first().request.approvalId)
            repository.submitApprovalDecision(originalApprovalId, ApprovalChoice.ONCE)
            repository.submitApprovalDecision(approvals.last().request.approvalId, ApprovalChoice.ONCE)
            assertEquals(listOf("重试客户端", "重试客户端"), channel.replies.map { it.text("clientId") })
            assertEquals(listOf("原待办审批", "新审批"), channel.replies.map { it.text("eventId") })
        } finally {
            repository.close()
        }
    }

    private suspend fun TestScope.assertInterrupted(channel: FakeHost, repository: RemoteConversationRepository, conversationId: String, originalApprovalId: ApprovalId) {
        channel.end(EVENTS)
        runCurrent()
        assertEquals("HARNESS_EVENTS_UNAVAILABLE", repository.streamFailureDetail.first()?.failure?.code)
        assertEquals(AgentQuestionState.CLOSED, repository.cards(conversationId).single().state)
        assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
        assertEquals(ApprovalSubmissionOutcome.FAILED,
            repository.submitApprovalDecision(originalApprovalId, ApprovalChoice.ONCE).outcome)
        assertTrue(channel.replies.isEmpty())
        assertEquals(1, channel.opens.count { it.text("endpoint") == EVENTS })
    }

    @Test fun `事件缓冲区已满时先送中断通知再开新流且保留监听`() = runTest {
        for (subscriberLeaves in listOf(false, true)) {
            var opens = 0
            val resumeCollector = CompletableDeferred<Unit>()
            val closeInput = CompletableDeferred<Unit>()
            val subscriptions = HarnessEventSubscriptions(backgroundScope, FakeHost(), frames = {
                flow {
                    val client = ++opens
                    emit(obj("type" to "ready", "clientId" to "client-$client"))
                    if (client == 1) {
                        repeat(64) { emit(approvalFrame("approval-$it")) }
                        closeInput.await()
                    } else awaitCancellation()
                }
            }, sendResult = { _, _ -> error("测试只读取事件") })
            val first = backgroundScope.launch {
                subscriptions.forSession("session-1").collect { resumeCollector.await() }
            }
            runCurrent()
            val statuses = mutableListOf<RemoteSharedEventsStatus>()
            val another = backgroundScope.launch {
                subscriptions.forSession("session-2").collect { frame ->
                    frame.sharedEventsStatus?.let(statuses::add)
                }
            }
            runCurrent()
            assertEquals(listOf(RemoteSharedEventsStatus.Ready), statuses)
            closeInput.complete(Unit)
            runCurrent()
            subscriptions.restore()
            runCurrent()
            assertEquals(1, opens)

            if (subscriberLeaves) first.cancel() else resumeCollector.complete(Unit)
            runCurrent()
            assertEquals(2, opens)
            assertEquals(3, statuses.size)
            assertEquals("HARNESS_EVENTS_UNAVAILABLE", (statuses[1] as RemoteSharedEventsStatus.Failed).failure.code)
            assertEquals(RemoteSharedEventsStatus.Ready, statuses.last())
            first.cancel()
            another.cancel()
        }
    }

    @Test fun `审批发送前中断属于未送达且原卡可在重放后重试`() = runTest {
        var opens = 0
        val closeEvents = CompletableDeferred<Unit>()
        val dispatch = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val transmitted = mutableListOf<String>()
        val subscriptions = HarnessEventSubscriptions(backgroundScope, FakeHost(), frames = {
            flow {
                val client = ++opens
                emit(obj("type" to "ready", "clientId" to "client-$client"))
                emit(approvalFrame("approval-pending"))
                if (client == 1) closeEvents.await() else awaitCancellation()
            }
        }, sendResult = { args, beforeDispatch ->
            started.complete(Unit)
            dispatch.await()
            beforeDispatch()
            transmitted += args.requiredText("clientId")
            obj("decision" to "allowed-once")
        })
        val inbox = RemoteApprovalInbox { 1L }
        val conversationId = thread("session-1")
        val requested = mutableListOf<VerifiedConversationEvent.ApprovalRequested>()
        backgroundScope.launch {
            subscriptions.forSession("session-1").collect { frame ->
                requested += inbox.accept(conversationId, "session-1", frame)
                    .filterIsInstance<VerifiedConversationEvent.ApprovalRequested>()
            }
        }
        runCurrent()
        val id = requested.single().request.approvalId
        val first = async { inbox.submit(id, ApprovalChoice.ONCE) { true } }
        started.await()
        closeEvents.complete(Unit)
        runCurrent()
        dispatch.complete(Unit)
        assertEquals(ApprovalSubmissionOutcome.FAILED, first.await().outcome)
        assertTrue(transmitted.isEmpty())

        subscriptions.restore()
        runCurrent()
        assertEquals(id, requested.single().request.approvalId)
        assertEquals(ApprovalSubmissionOutcome.SUBMITTED, inbox.submit(id, ApprovalChoice.ONCE) { true }.outcome)
        assertEquals(listOf("client-2"), transmitted)
    }
}
