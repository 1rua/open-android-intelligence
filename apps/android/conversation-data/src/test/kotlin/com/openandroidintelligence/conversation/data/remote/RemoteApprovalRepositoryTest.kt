package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.ApprovalSubmissionOutcome
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.openandroidintelligence.conversation.model.ApprovalId

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteApprovalRepositoryTest : RemoteApprovalFixture() {
    @Test fun `会话跟随收到审批后用来源事件流送答且空回执等待权威日志`() = runTest {
        val channel = Channel()
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = repository(HarnessSessionCarrier(channel)) { events.add(it) }
        try {
            repository.timeline(first, PageRequest())
            runCurrent()
            val streamId = channel.streamId()
            channel.ready(streamId)
            channel.audit("asked", 1, "id" to "audit-id", "callId" to "tool-call-id")
            channel.asked(streamId, callId = "tool-call-id")
            runCurrent()

            val request = events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().single().request
            val result = repository.submitApprovalDecision(request.approvalId, ApprovalChoice.ONCE)

            assertEquals(listOf("harness.remote.call" to obj("endpoint" to "\$events/result", "payload" to obj("args" to obj(
                "clientId" to "event-client", "eventId" to "approval:一/1", "outcome" to obj("kind" to "result", "value" to "allowed-once")
            )))), channel.decisions)
            assertEquals(ApprovalSubmissionOutcome.SUBMITTED, result.outcome)
            assertNull(result.settledOutcome)
            assertNull(result.decidedAt)
            assertTrue(events.none { it is VerifiedConversationEvent.ApprovalResolved })

            channel.audit("decided", 2, "id" to "audit-id", "outcome" to "allowed-once")
            runCurrent()
            val terminal = events.filterIsInstance<VerifiedConversationEvent.ApprovalResolved>().single()
            assertEquals(request.approvalId, terminal.approvalId)
            assertEquals(ApprovalOutcome.ALLOWED_ONCE, terminal.outcome)
            assertEquals(1002L, terminal.decidedAt)
        } finally {
            repository.close()
        }
    }

    @Test fun `同名审批按订阅和会话隔离且另一工作区不能使用旧卡片`() = runTest {
        val channel = Channel()
        var active = first
        val events = mutableListOf<VerifiedConversationEvent>()
        val carrier = HarnessSessionCarrier(channel)
        val repository = repository(carrier, active = { active }) { events.add(it) }
        val otherWorkspace = repository(carrier, workspace = "other") {}
        try {
            repository.timeline(first, PageRequest())
            runCurrent()
            val firstStream = channel.streamId()
            sendFirstApproval(channel, firstStream)
            val firstRequest = events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().single().request

            repository.timeline(second, PageRequest())
            runCurrent()
            assertEquals(1, channel.calls.count { (method, params) ->
                method == "harness.remote.stream.open" && params.text("endpoint") == "\$events"
            })
            channel.frame(firstStream, obj("type" to "cancel", "eventId" to "approval:二/1", "agentId" to "session/一"))
            runCurrent()
            val secondRequest = events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().last().request
            assertNotEquals(firstRequest.approvalId, secondRequest.approvalId)
            assertTrue(events.none { it is VerifiedConversationEvent.ApprovalResolved })

            verifyIsolatedApproval(repository, otherWorkspace, channel, firstRequest.approvalId, secondRequest.approvalId)

            active = second
            channel.ready(firstStream, "replacement-client")
            channel.asked(firstStream, id = "approval:二/1", sessionId = "session/二")
            runCurrent()
            val stale = repository.submitApprovalDecision(secondRequest.approvalId, ApprovalChoice.ONCE)
            assertEquals(ApprovalSubmissionOutcome.FAILED, stale.outcome)
            assertEquals("APPROVAL_STREAM_CLOSED", stale.errorCode)
            assertEquals(1, channel.decisions.size)

            val replacement = events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().last().request
            assertNotEquals(secondRequest.approvalId, replacement.approvalId)
            assertEquals(ApprovalSubmissionOutcome.OUTCOME_UNKNOWN,
                repository.submitApprovalDecision(replacement.approvalId, ApprovalChoice.ONCE).outcome)
            assertEquals("replacement-client", channel.decisions.last().second.at("payload")?.at("args")?.text("clientId"))
        } finally {
            repository.close()
            otherWorkspace.close()
        }
    }

    private suspend fun verifyIsolatedApproval(repository: RemoteConversationRepository, otherWorkspace: RemoteConversationRepository, channel: Channel, firstRequest: ApprovalId, secondRequest: ApprovalId) {
        assertEquals(ApprovalSubmissionOutcome.NOT_FOUND, repository.submitApprovalDecision(secondRequest, ApprovalChoice.ONCE).outcome)
        assertEquals(ApprovalSubmissionOutcome.NOT_FOUND, otherWorkspace.submitApprovalDecision(firstRequest, ApprovalChoice.ONCE).outcome)
        assertTrue(channel.decisions.isEmpty())
        val denied = repository.submitApprovalDecision(firstRequest, ApprovalChoice.DENY)
        assertEquals(ApprovalSubmissionOutcome.OUTCOME_UNKNOWN, denied.outcome)
        assertNull(denied.settledOutcome)
        val firstArgs = channel.decisions.single().second.at("payload")?.at("args")
        assertEquals("original-client", firstArgs?.text("clientId"))
        assertEquals("rejected", firstArgs?.at("outcome")?.text("value"))
    }

    private suspend fun TestScope.sendFirstApproval(channel: Channel, firstStream: String) {
        channel.asked(firstStream)
        channel.ready(channel.streamId(endpoint = "session/follow"), "wrong-ready")
        channel.asked(channel.streamId(endpoint = "session/follow"))
        channel.ready(firstStream, "original-client")
        channel.asked(firstStream, id = "approval:二/1", sessionId = "session/二")
        channel.asked(firstStream)
        runCurrent()
    }

    @Test fun `清理先于空回执时保持结果未知直到权威日志确认其他人拒绝`() = runTest {
        val channel = Channel()
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = repository(HarnessSessionCarrier(channel)) { events.add(it) }
        try {
            repository.timeline(first, PageRequest())
            runCurrent()
            val stream = channel.streamId()
            channel.ready(stream)
            channel.audit("asked", 1, "id" to "audit-id", "callId" to "tool-call-id")
            channel.asked(stream, callId = "tool-call-id")
            runCurrent()
            val id = events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().single().request.approvalId
            val ack = CompletableDeferred<JsonValue>()
            channel.receipt = { ack.await() }
            val decision = async { repository.submitApprovalDecision(id, ApprovalChoice.ONCE) }
            runCurrent()
            assertEquals(1, channel.decisions.size)

            channel.frame(stream, obj("type" to "cancel", "eventId" to "approval:一/1"))
            channel.asked(stream, callId = "tool-call-id")
            runCurrent()
            val closed = events.filterIsInstance<VerifiedConversationEvent.ApprovalResolved>().single()
            assertEquals(id, closed.approvalId)
            assertEquals(ApprovalOutcome.UNKNOWN, closed.outcome)

            channel.audit("decided", 2, "id" to "audit-id", "outcome" to "rejected")
            runCurrent()
            ack.complete(JsonValue.JNull)
            val result = decision.await()
            assertEquals(ApprovalSubmissionOutcome.ALREADY_RESOLVED, result.outcome)
            assertEquals(ApprovalOutcome.DENIED, result.settledOutcome)
            val terminal = events.filterIsInstance<VerifiedConversationEvent.ApprovalResolved>().last()
            assertEquals(id, terminal.approvalId)
            assertEquals(ApprovalOutcome.DENIED, terminal.outcome)
            assertEquals(1, events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().size)
            assertEquals(result, repository.submitApprovalDecision(id, ApprovalChoice.DENY))
            assertEquals(1, channel.decisions.size)
        } finally {
            repository.close()
        }
    }

    @Test fun `重复callId和缺失callId都不能用日志猜测实时审批结果`() = runTest {
        val channel = Channel()
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = repository(HarnessSessionCarrier(channel)) { events.add(it) }
        try {
            repository.timeline(first, PageRequest())
            runCurrent()
            val stream = channel.streamId()
            channel.ready(stream)
            channel.audit("asked", 1, "id" to "audit-1", "callId" to "duplicate")
            channel.audit("asked", 2, "id" to "audit-2", "callId" to "duplicate")
            channel.audit("asked", 3, "id" to "no-call")
            channel.asked(stream, id = "no-call")
            channel.asked(stream, id = "event-with-call", callId = "duplicate")
            runCurrent()
            val ids = events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().map { it.request.approvalId }
            assertEquals(2, ids.size)
            ids.forEach {
                val result = repository.submitApprovalDecision(it, ApprovalChoice.ONCE)
                assertEquals(ApprovalSubmissionOutcome.OUTCOME_UNKNOWN, result.outcome)
                assertEquals("APPROVAL_EMPTY_ACK_UNCORRELATED", result.errorCode)
                assertNull(result.settledOutcome)
                assertEquals(result, repository.submitApprovalDecision(it, ApprovalChoice.DENY))
            }

            channel.audit("decided", 4, "id" to "no-call", "outcome" to "allowed-once")
            channel.audit("decided", 5, "id" to "audit-1", "outcome" to "rejected")
            channel.frame(stream, obj("type" to "cancel", "eventId" to "no-call"))
            channel.frame(stream, obj("type" to "cancel", "eventId" to "event-with-call"))
            runCurrent()
            assertEquals(listOf(ApprovalOutcome.UNKNOWN, ApprovalOutcome.UNKNOWN),
                events.filterIsInstance<VerifiedConversationEvent.ApprovalResolved>().map { it.outcome })
            ids.forEach { assertEquals(ApprovalSubmissionOutcome.OUTCOME_UNKNOWN, repository.submitApprovalDecision(it, ApprovalChoice.DENY).outcome) }
            assertEquals(2, channel.decisions.size)
        } finally {
            repository.close()
        }
    }

    @Test fun `空回执无法关联日志时结束等待且迟到的权威日志仍可结算`() = runTest {
        val channel = Channel()
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = repository(HarnessSessionCarrier(channel)) { events.add(it) }
        try {
            repository.timeline(first, PageRequest())
            runCurrent()
            val stream = channel.streamId()
            channel.ready(stream)
            channel.asked(stream, callId = "late-tool-call")
            runCurrent()
            val id = events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().single().request.approvalId
            channel.receipt = { obj("ok" to true, "value" to obj()) }

            val unknown = repository.submitApprovalDecision(id, ApprovalChoice.ONCE)
            assertEquals(ApprovalSubmissionOutcome.OUTCOME_UNKNOWN, unknown.outcome)
            assertEquals("APPROVAL_EMPTY_ACK_UNCORRELATED", unknown.errorCode)
            assertNull(unknown.settledOutcome)
            assertEquals(unknown, repository.submitApprovalDecision(id, ApprovalChoice.ONCE))
            assertTrue(events.none { it is VerifiedConversationEvent.ApprovalResolved })

            channel.audit("asked", 1, "id" to "late-audit-id", "callId" to "late-tool-call")
            channel.audit("decided", 2, "id" to "late-audit-id", "outcome" to "rejected")
            runCurrent()
            val terminal = events.filterIsInstance<VerifiedConversationEvent.ApprovalResolved>().single()
            assertEquals(id, terminal.approvalId)
            assertEquals(ApprovalOutcome.DENIED, terminal.outcome)
            assertEquals(1002L, terminal.decidedAt)
            val resolved = repository.submitApprovalDecision(id, ApprovalChoice.ONCE)
            assertEquals(ApprovalSubmissionOutcome.ALREADY_RESOLVED, resolved.outcome)
            assertEquals(ApprovalOutcome.DENIED, resolved.settledOutcome)
            assertEquals(1, channel.decisions.size)
        } finally {
            repository.close()
        }
    }
}
