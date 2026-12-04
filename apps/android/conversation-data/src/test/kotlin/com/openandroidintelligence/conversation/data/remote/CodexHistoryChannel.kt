package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals

internal const val CODEX_HISTORY_TEST_THREAD = "fixture-thread"

internal class CodexHistoryChannel(generation: Long = 1L, private val history: (JsonValue) -> JsonValue) : RemoteRpcChannel {
    override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "channel", generation)
    override val capabilities = setOf("codex.appserver.v1")
    override val events = MutableSharedFlow<RemoteRpcEvent>()
    private var request: JsonValue? = null
    private lateinit var streamId: String

    suspend fun emitItem(item: JsonValue, completed: Boolean = true) {
        val method = if (completed) "item/completed" else "item/started"
        val frame = obj("method" to method, "params" to obj("threadId" to CODEX_HISTORY_TEST_THREAD, "item" to item))
        events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to streamId, "frame" to frame)))
    }

    override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
        when (method) {
            "codex.app.stream.open" -> obj().also { streamId = params.requiredText("streamId") }
            "codex.app.stream.close", "codex.app.transfer.open", "codex.app.transfer.close" -> obj()
            "codex.app.transfer.chunk" -> {
                request = RemoteWireJson.decode(Base64.getDecoder().decode(params.requiredText("data")))
                obj()
            }
            "codex.app.transfer.commit" -> obj("kind" to "inline", "response" to history(requestArgs()))
            else -> error("未预期的 Codex 请求 $method")
        }

    private fun requestArgs(): JsonValue {
        val envelope = requireNotNull(request)
        request = null
        assertEquals("dsh/sessionHistory", envelope.text("method"))
        return requireNotNull(envelope.at("params")).also { assertEquals(CODEX_HISTORY_TEST_THREAD, it.text("threadId")) }
    }

    override suspend fun close() = Unit
}
