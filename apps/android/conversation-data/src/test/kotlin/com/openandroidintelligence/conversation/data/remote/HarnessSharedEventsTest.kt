package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.ApprovalSubmissionOutcome
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessSharedEventsTest {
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

            channel.end(EVENTS)
            runCurrent()
            assertEquals("HARNESS_EVENTS_UNAVAILABLE", repository.streamFailureDetail.first()?.failure?.code)
            assertEquals(AgentQuestionState.CLOSED, repository.cards(conversationId).single().state)
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
            assertEquals(ApprovalSubmissionOutcome.FAILED,
                repository.submitApprovalDecision(originalApprovalId, ApprovalChoice.ONCE).outcome)
            assertTrue(channel.replies.isEmpty())
            assertEquals(1, channel.opens.count { it.text("endpoint") == EVENTS })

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

    private fun approvalFrame(id: String) = obj("type" to "waterfall", "event" to "approval/request",
        "agentId" to "session-1", "eventId" to id, "request" to obj("toolName" to "审批"))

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

    private fun RemoteFollowFrame.controlFailureCode() =
        (questionControlStatus as? RemoteSharedEventsStatus.Failed)?.failure?.code

    private fun activeQuestion(callId: String) = obj("callId" to callId, "state" to "continued",
        "questions" to listOf(obj("id" to "q1", "question" to "是否继续？")))

    private fun controlBaseline(sequence: Int, active: List<JsonValue>, settled: List<JsonValue> = emptyList()) =
        obj("type" to "baseline", "value" to obj("projections" to obj("session-1" to questionProjection(sequence, active, settled))))

    private fun followSnapshot(sessionId: String, sequence: Int, active: List<JsonValue>, settled: List<JsonValue> = emptyList()) =
        obj("type" to "snapshot", "header" to obj("id" to sessionId), "projections" to questionProjection(sequence, active, settled))

    private fun questionProjection(sequence: Int, active: List<JsonValue>, settled: List<JsonValue>) = obj(
        "asOfSeq" to sequence, "values" to obj("userQuestions" to obj("active" to active, "settled" to settled)),
    )

    private class FakeHost : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("harness.remote.v3")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val activeStreams = linkedMapOf<String, String>()
        val opens = mutableListOf<JsonValue.JObject>()
        val replies = mutableListOf<JsonValue>()
        var receipt: JsonValue = obj("ok" to true, "value" to obj("ok" to true))
        var rejectedOpens = 0

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue = when (method) {
            "harness.remote.stream.open" -> {
                if (activeStreams.size >= 16) {
                    rejectedOpens++
                    throw RemoteRpcException("RATE_LIMITED")
                }
                activeStreams[params.requiredText("streamId")] = params.requiredText("endpoint")
                opens += params
                obj("ok" to true)
            }
            "harness.remote.stream.close" -> {
                activeStreams.remove(params.requiredText("streamId"))
                obj("ok" to true)
            }
            "harness.remote.call" -> when (params.text("endpoint")) {
                "session/page" -> obj("ok" to true, "value" to obj("cursor" to 0, "records" to emptyList<JsonValue>()))
                "\$events/result" -> {
                    replies += checkNotNull(params.at("payload")?.at("args"))
                    receipt
                }
                else -> error("未预期的 Harness 调用")
            }
            else -> error("未预期的远端调用")
        }

        suspend fun frame(endpoint: String, value: JsonValue) {
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to streamId(endpoint), "value" to value)))
        }

        suspend fun asked(sessionId: String, id: String, callId: String? = null) {
            val fields = listOf("questions" to listOf(obj("id" to "q1", "question" to "是否继续？")))
            val request = if (callId == null) obj(*fields.toTypedArray())
                else obj(*(fields + ("wait" to obj("timed" to true, "callId" to callId))).toTypedArray())
            frame(EVENTS, obj("type" to "waterfall", "event" to "user-questions/request", "agentId" to sessionId,
                "eventId" to id, "request" to request))
        }

        suspend fun audit(type: String, sequence: Long, vararg fields: Pair<String, Any?>) {
            frame("session/follow", obj("type" to "event", "event" to obj(
                "type" to "approval/$type", "seq" to sequence, "time" to (1000 + sequence), "data" to obj(*fields),
            )))
        }

        suspend fun end(endpoint: String, reason: String = "completed") {
            val id = streamId(endpoint)
            activeStreams.remove(id)
            events.emit(RemoteRpcEvent("harness.remote.stream.closed", obj("streamId" to id, "reason" to reason)))
        }

        private fun streamId(endpoint: String) = activeStreams.entries.single { it.value == endpoint }.key

        override suspend fun close() = Unit
    }

    private fun RemoteConversationRepository.cards(id: String): List<AgentQuestionCard> =
        (observeAgentQuestions(id) as StateFlow<List<AgentQuestionCard>>).value

    private fun TestScope.repository(
        channel: FakeHost,
        active: () -> String? = { thread("session-1") },
        onEvent: (VerifiedConversationEvent) -> Unit = {},
    ): RemoteConversationRepository {
        val scope = channel.scope
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(scope.origin), scope.accountId,
            scope.hostDeviceId, BackendId("harness"), "workspace")
        return RemoteConversationRepository(HarnessSessionCarrier(channel),
            RemoteWorkspace(AgentEndpoint(key, "工作区"), "/workspace"), backgroundScope, active,
            onEvent = { _, event -> onEvent(event) })
    }

    private companion object {
        const val CONTROL = "session/control"
        const val FOLLOW = "session/follow"
        const val EVENTS = "\$events"
        fun thread(sessionId: String) = RemoteLocalIds.encode(sessionId)
    }
}
