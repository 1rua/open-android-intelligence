package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope

@OptIn(ExperimentalCoroutinesApi::class)
abstract class HarnessSharedEventsFixture {
    internal fun approvalFrame(id: String) = obj("type" to "waterfall", "event" to "approval/request",
        "agentId" to "session-1", "eventId" to id, "request" to obj("toolName" to "审批"))

    internal fun RemoteFollowFrame.controlFailureCode() =
        (questionControlStatus as? RemoteSharedEventsStatus.Failed)?.failure?.code

    internal fun activeQuestion(callId: String) = obj("callId" to callId, "state" to "continued",
        "questions" to listOf(obj("id" to "q1", "question" to "是否继续？")))

    internal fun controlBaseline(sequence: Int, active: List<JsonValue>, settled: List<JsonValue> = emptyList()) =
        obj("type" to "baseline", "value" to obj("projections" to obj("session-1" to questionProjection(sequence, active, settled))))

    internal fun followSnapshot(sessionId: String, sequence: Int, active: List<JsonValue>, settled: List<JsonValue> = emptyList()) =
        obj("type" to "snapshot", "header" to obj("id" to sessionId), "projections" to questionProjection(sequence, active, settled))

    internal fun questionProjection(sequence: Int, active: List<JsonValue>, settled: List<JsonValue>) = obj(
        "asOfSeq" to sequence, "values" to obj("userQuestions" to obj("active" to active, "settled" to settled)),
    )

    internal class FakeHost : RemoteRpcChannel {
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
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to streamId(endpoint), "hasValue" to true, "value" to value)))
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

    internal fun RemoteConversationRepository.cards(id: String): List<AgentQuestionCard> =
        (observeAgentQuestions(id) as StateFlow<List<AgentQuestionCard>>).value

    internal fun TestScope.repository(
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

    internal companion object {
        const val CONTROL = "session/control"
        const val FOLLOW = "session/follow"
        const val EVENTS = "\$events"
        fun thread(sessionId: String) = RemoteLocalIds.encode(sessionId)
    }
}
