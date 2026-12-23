package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope

@OptIn(ExperimentalCoroutinesApi::class)
abstract class RemoteApprovalFixture {
    internal class Channel : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "rpc-client", "connection", 1)
        override val capabilities = setOf("harness.remote.v3", "codex.appserver.v1", "agent.acp.v1", "agent.acp.hermes.v1", "agent.acp.cursor.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val calls = mutableListOf<Pair<String, JsonValue.JObject>>()
        var receipt: suspend () -> JsonValue = { JsonValue.JNull }
        val decisions get() = calls.filter { (method, params) ->
            params.text("endpoint")?.startsWith("\$events/") == true || method.endsWith(".respond")
        }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method to params
            return when (params.text("endpoint")) {
                "session/page" -> obj("ok" to true, "value" to obj("cursor" to 0, "records" to emptyList<JsonValue>()))
                "\$events/result", "\$events/answer" -> receipt()
                null -> if (method.endsWith(".respond")) receipt() else JsonValue.JNull
                else -> JsonValue.JNull
            }
        }

        fun streamId(prefix: String = "harness.remote", endpoint: String? = "\$events", index: Int = 0) =
            calls.filter { (method, params) -> method == "$prefix.stream.open" && params.text("endpoint") == endpoint }
                .elementAt(index).second.requiredText("streamId")

        suspend fun frame(streamId: String, value: JsonValue, prefix: String = "harness.remote") {
            val data = if (prefix == "harness.remote") obj("streamId" to streamId, "hasValue" to true, "value" to value)
                else obj("streamId" to streamId, "frame" to value)
            events.emit(RemoteRpcEvent("$prefix.frame", data))
        }

        suspend fun ready(streamId: String, clientId: String = "event-client") = frame(streamId, obj("type" to "ready", "clientId" to clientId))

        suspend fun asked(streamId: String, id: String = "approval:一/1", sessionId: String = "session/一", callId: String? = null) = frame(streamId,
            obj("type" to "waterfall", "event" to "approval/request", "agentId" to sessionId, "eventId" to id,
                "request" to obj("toolName" to "测试工具", "callId" to callId)))

        suspend fun audit(type: String, seq: Int, vararg data: Pair<String, Any?>) = frame(streamId(endpoint = "session/follow"),
            obj("type" to "event", "event" to obj("type" to "approval/$type", "seq" to seq, "time" to (1000 + seq), "data" to obj(*data))))

        override suspend fun close() = Unit
    }

    internal val first = RemoteLocalIds.encode("session/一")

    internal val second = RemoteLocalIds.encode("session/二")

    internal fun TestScope.repository(
        carrier: RemoteSessionCarrier,
        workspace: String = "workspace",
        active: () -> String = { first },
        onApproval: (VerifiedConversationEvent) -> Unit,
    ): RemoteConversationRepository {
        val scope = carrier.channel.scope
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(scope.origin), scope.accountId,
            scope.hostDeviceId, BackendId(carrier.backend), workspace)
        return RemoteConversationRepository(carrier, RemoteWorkspace(AgentEndpoint(key, "工作区"), "/$workspace"),
            backgroundScope, active, onEvent = { _, event -> onApproval(event) })
    }
}
