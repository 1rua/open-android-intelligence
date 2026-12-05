package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals

internal const val ACP_FIXTURE_SESSION = "11111111-2222-4333-8444-555555555555"
private const val WORKSPACE = "/fixture"
internal const val ACP_HISTORY_INLINE_BYTES = 2 * 1024 * 1024
private const val CHUNK_BYTES = 512 * 1024

/** 重放 Host 的目录和归档回包，保留客户端真实的请求包与分片解析。 */
internal class AcpHistoryTestChannel(
    private val response: JsonValue,
    private val historyError: (Int) -> RemoteRpcException? = { null },
    private val wireResponse: ByteArray? = null,
    private val backend: String = "pi",
    private val requestedSession: String = ACP_FIXTURE_SESSION,
    private val catalog: JsonValue = obj("items" to listOf(obj("conversationId" to ACP_FIXTURE_SESSION, "cwd" to WORKSPACE))),
) : RemoteRpcChannel {
    override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
    override val capabilities = setOf("agent.acp.v1", "agent.acp.$backend.v1")
    override val events = MutableSharedFlow<RemoteRpcEvent>()
    var streamError: RemoteRpcException? = null
    var transformDescriptor: (JsonValue.JObject) -> JsonValue = { it }
    var transformChunk: (JsonValue.JObject) -> JsonValue = { it }
    val streamOpenIds = mutableListOf<String>()
    var historyReads = 0
        private set
    var historyChunksRead = 0
        private set
    private val bytes = wireResponse ?: Json.canonical(response).encodeToByteArray()
    private val transferRequests = mutableMapOf<String, JsonValue>()

    override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
        when (method) {
            "agent.acp.call" -> call(params)
            "agent.acp.transfer.chunk" -> upload(params)
            "agent.acp.transfer.commit" -> commit(params.requiredText("transferId"))
            "agent.acp.transfer.read" -> read(params)
            "agent.acp.stream.open" -> openStream(params)
            "agent.acp.transfer.close" -> obj().also { transferRequests.remove(params.requiredText("transferId")) }
            "agent.acp.transfer.open", "agent.acp.stream.close" -> obj()
            else -> error("意外的 Remote 调用 $method")
        }

    private fun call(params: JsonValue): JsonValue {
        val args = requireNotNull(params.at("params"))
        assertEquals(backend, args.text("backend"))
        return when (params.text("method")) {
            "dsh/workspaceList" -> JsonValue.JArray(listOf(obj("path" to WORKSPACE)))
            "dsh/sessionList" -> {
                assertEquals(WORKSPACE, args.text("path"))
                catalog
            }
            else -> error("意外的 ACP 调用")
        }
    }

    private fun upload(params: JsonValue): JsonValue {
        val id = params.requiredText("transferId")
        transferRequests[id] = RemoteWireJson.decode(Base64.getDecoder().decode(params.requiredText("data")))
        return obj()
    }

    private fun commit(id: String): JsonValue {
        val request = transferRequests.getValue(id)
        assertEquals("dsh/sessionHistory", request.text("method"))
        val args = requireNotNull(request.at("params"))
        assertEquals(Json.canonical(obj("sessionId" to requestedSession, "backend" to backend)), Json.canonical(args))
        historyReads++
        historyError(historyReads)?.let { throw it }
        if (wireResponse == null && bytes.size <= ACP_HISTORY_INLINE_BYTES) return obj("kind" to "inline", "response" to response)
        return transformDescriptor(obj("kind" to "chunked", "transferId" to id, "totalBytes" to bytes.size,
            "totalChunks" to (bytes.size + CHUNK_BYTES - 1) / CHUNK_BYTES))
    }

    private fun read(params: JsonValue): JsonValue {
        historyChunksRead++
        val index = requireNotNull(params.number("index")).toInt()
        val part = bytes.copyOfRange(index * CHUNK_BYTES, minOf(bytes.size, (index + 1) * CHUNK_BYTES))
        return transformChunk(obj("transferId" to params.requiredText("transferId"), "index" to index,
            "data" to Base64.getEncoder().encodeToString(part)))
    }

    private fun openStream(params: JsonValue): JsonValue {
        assertEquals(requestedSession, params.text("sessionId"))
        streamOpenIds += params.requiredText("streamId")
        streamError?.let { throw it }
        return obj()
    }

    override suspend fun close() = Unit
}
