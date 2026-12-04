package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals

internal class RepositoryTestCarrier(workspace: RemoteWorkspace) : RemoteSessionCarrier {
    override val channel = object : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.hermes.v1")
        override val events = emptyFlow<RemoteRpcEvent>()
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long) = obj()
        override suspend fun close() = Unit
    }
    override val backend = workspace.endpoint.key.backendId.value
    override val capabilities = setOf(SessionCapability.LIST, SessionCapability.HISTORY, SessionCapability.CREATE, SessionCapability.SEND)
    val frames = MutableSharedFlow<JsonValue>()
    var followFrames: (String) -> Flow<JsonValue> = { frames }
    val prompts = mutableListOf<Pair<String, List<JsonValue>>>()
    var promptResult: suspend () -> JsonValue = { obj("accepted" to true, "stopReason" to "in_progress") }
    override var promptPreparation: (suspend (String) -> Unit)? = null
    var historyRead: suspend () -> RemoteHistoryPage = { RemoteHistoryPage(listOf(obj("type" to "event", "event" to obj(
        "seq" to 0, "type" to "assistant/message", "data" to obj("message" to obj("id" to "message", "content" to listOf(obj("type" to "text", "text" to "历史")))))))) }
    private val row = workspace
    override suspend fun workspaces() = listOf(row)
    override suspend fun sessions(workspace: RemoteWorkspace, page: PageRequest) = RemoteSessionPage(listOf(RemoteSessionRow("hermes:相同/session", "会话", 0, 1)))
    override suspend fun create(workspace: RemoteWorkspace) = RemoteSessionRow("hermes:相同/session", "", 0, 0)
    override suspend fun history(sessionId: String, page: PageRequest): RemoteHistoryPage { assertEquals("hermes:相同/session", sessionId); return historyRead() }
    override fun follow(sessionId: String): Flow<JsonValue> = flow { emit(obj("type" to "remote-stream-ready")); emitAll(followFrames(sessionId)) }
    override suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?): JsonValue {
        prompts += sessionId to content; return promptResult()
    }
    override suspend fun interrupt(sessionId: String, generationId: String) = obj("accepted" to true)
    override suspend fun respond(sessionId: String, handle: String, allow: Boolean) = obj()
    override suspend fun models(sessionId: String) = RemoteModelCatalog(emptyList(), emptyMap())
    override suspend fun selectModel(sessionId: String, selection: RemoteModelSelection) = selection
}
