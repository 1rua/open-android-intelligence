package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow

@OptIn(ExperimentalCoroutinesApi::class)
abstract class ExecutionOrderFixture {
    internal val native = "session:cross-backend"

    internal val local = RemoteLocalIds.encode(native)

    internal fun acp(kind: String, content: String? = null, extra: List<Pair<String, Any?>> = emptyList()): JsonValue =
        obj(
            "method" to "session/update",
            "params" to obj(
                "sessionId" to native,
                "update" to obj(
                    *(listOf("sessionUpdate" to kind) +
                        listOfNotNull(content?.let { "content" to if (kind == "user_message_chunk") {
                        obj("type" to "text", "text" to it, "source" to obj("kind" to "user"))
                    } else obj("type" to "text", "text" to it) }) +
                        extra).toTypedArray(),
                ),
            ),
        )

    internal fun codex(method: String, vararg params: Pair<String, Any?>): JsonValue =
        obj("method" to method, "params" to obj("threadId" to native, *params))

    internal fun durable(seq: Int, kind: String, data: JsonValue, time: Long = 1_000L): JsonValue =
        obj("type" to "event", "event" to obj("seq" to seq, "type" to kind, "time" to time, "data" to data))

    internal fun kotlinx.coroutines.test.TestScope.historyRepository(
        backend: String,
        records: List<JsonValue>,
        activeGenerationId: String? = null,
        activityKnown: Boolean = false,
    ): RemoteConversationRepository = historyRepository(backend) {
        RemoteHistoryPage(records, activeGenerationId = activeGenerationId, activityKnown = activityKnown)
    }

    internal fun kotlinx.coroutines.test.TestScope.historyRepository(
        backend: String,
        followFrames: Flow<JsonValue> = MutableSharedFlow(),
        readPage: (PageRequest) -> RemoteHistoryPage,
    ): RemoteConversationRepository {
        val key = EndpointKey(
            RemoteServiceOrigin.fromCanonicalOrigin("https://remote.example"),
            "account",
            "host",
            BackendId(backend),
            "/workspace",
        )
        val workspace = RemoteWorkspace(AgentEndpoint(key, "测试工作区"), "/workspace")
        val carrier = object : RemoteSessionCarrier {
            override val channel = object : RemoteRpcChannel {
                override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "conn", 1)
                override val capabilities = setOf("agent.acp.v1")
                override val events = emptyFlow<RemoteRpcEvent>()
                override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long) = obj()
                override suspend fun close() = Unit
            }
            override val backend = backend
            override val capabilities = setOf(SessionCapability.LIST, SessionCapability.HISTORY)
            override suspend fun workspaces() = listOf(workspace)
            override suspend fun sessions(workspace: RemoteWorkspace, page: PageRequest) =
                RemoteSessionPage(listOf(RemoteSessionRow(native, "会话", 0, 1)))
            override suspend fun create(workspace: RemoteWorkspace) = RemoteSessionRow(native, "", 0, 0)
            override suspend fun history(sessionId: String, page: PageRequest) = readPage(page)
            override fun follow(sessionId: String): Flow<JsonValue> = flow {
                emit(obj("type" to "remote-stream-ready"))
                emitAll(followFrames)
            }
            override suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?) = obj()
            override suspend fun interrupt(sessionId: String, generationId: String) = obj()
            override suspend fun respond(sessionId: String, handle: String, allow: Boolean) = obj()
            override suspend fun models(sessionId: String) = RemoteModelCatalog(emptyList(), emptyMap())
            override suspend fun selectModel(sessionId: String, selection: RemoteModelSelection) = selection
        }
        return RemoteConversationRepository(carrier, workspace, backgroundScope, { local })
    }
}
