package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteMessageTransport
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred

/** 只替换认证后的宿主字节传输，客户端仍通过真实 RPC 入口。 */
internal class RemoteStreamTestHost(private val holdClose: Boolean = false) : RemoteMessageTransport {
    private var onMessage: ((ByteArray) -> Unit)? = null
    private var eventSequence = 0L
    val opened = CompletableDeferred<String>()
    private val streams = mutableMapOf<String, String>()
    val readRequest = CompletableDeferred<String>()
    var rejectHistory = false
    var holdHistory: CompletableDeferred<Unit>? = null

    data class Traffic(
        val offeredEvents: Int,
        val offeredBytes: Long,
        val callbackEvents: Int,
        val callbackBytes: Long,
        val maxFrameBytes: Int,
    )

    private var offeredEvents = 0
    private var offeredBytes = 0L
    private var callbackEvents = 0
    private var callbackBytes = 0L
    private var maxFrameBytes = 0

    fun traffic() = Traffic(offeredEvents, offeredBytes, callbackEvents, callbackBytes, maxFrameBytes)

    override suspend fun send(bytes: ByteArray) {
        val request = RemoteWireJson.decode(bytes)
        val id = request.requiredText("id")
        val payload = requireNotNull(request.at("payload"))
        val params = requireNotNull(payload.at("params"))
        when (payload.requiredText("method")) {
            "codex.app.call" -> respond(id, workspaceResult(params))
            "codex.app.transfer.open", "codex.app.transfer.chunk" -> respond(id, obj())
            "codex.app.transfer.commit" -> respondHistory(id)
            "codex.app.stream.open" -> {
                val stream = params.requiredText("streamId")
                streams[params.requiredText("threadId")] = stream
                respond(id, obj())
                opened.complete(stream)
            }
            "codex.app.transfer.read" -> readRequest.complete(id)
            "codex.app.transfer.close" -> if (!holdClose) respond(id, obj())
            "codex.app.stream.close" -> respond(id, obj())
            else -> error("收到超出订阅协议的请求")
        }
    }

    private suspend fun respondHistory(id: String) {
        holdHistory?.await()
        if (rejectHistory) deliver("rpc.error", obj("requestId" to id, "code" to "HISTORY_UNAVAILABLE"))
        else respond(id, obj("kind" to "inline", "response" to obj("records" to emptyList<JsonValue>(), "cursor" to 0L)))
    }

    private fun workspaceResult(params: JsonValue): JsonValue {
        require(params.requiredText("method") == "project/list") { "收到超出工作区协议的请求" }
        val project = obj("id" to "fixture-project", "roots" to listOf(obj("path" to "/fixture-dir")))
        return obj("data" to listOf(project))
    }

    suspend fun offerFrame(value: JsonValue, thread: String? = null) =
        deliver("event", obj("seq" to ++eventSequence, "event" to "codex.app.frame",
            "data" to obj("streamId" to streamId(thread), "frame" to value)))

    suspend fun finishStream(thread: String? = null) =
        deliver("event", obj("seq" to ++eventSequence, "event" to "codex.app.stream.closed",
            "data" to obj("streamId" to streamId(thread), "reason" to "completed")))

    suspend fun streamId(thread: String?) = if (thread == null) opened.await() else streams.getValue(thread)

    suspend fun offerReply(id: String) = offerFrame(replyFrame(id))

    fun replyFrame(id: String, text: String = "fixture-text") = obj(
        "method" to "item/completed",
        "params" to obj("threadId" to "fixture-thread", "turnId" to "fixture-turn",
            "item" to obj("id" to id, "type" to "agentMessage", "text" to text)),
    )

    fun deltaFrame(id: String, delta: String) = obj(
        "method" to "item/agentMessage/delta",
        "params" to obj("threadId" to "fixture-thread", "turnId" to "fixture-turn", "itemId" to id, "delta" to delta),
    )

    suspend fun offerTransfer(value: JsonValue) {
        val descriptor = obj(
            "kind" to "chunked", "transferId" to "fixture-transfer",
            "totalBytes" to Json.canonical(value).encodeToByteArray().size, "totalChunks" to 1,
        )
        deliver("event", obj("seq" to ++eventSequence, "event" to "codex.app.frame",
            "data" to obj("streamId" to opened.await(), "transfer" to descriptor)))
    }

    suspend fun completeTransfer(value: JsonValue) {
        val data = Base64.getEncoder().encodeToString(Json.canonical(value).encodeToByteArray())
        respond(readRequest.await(), obj("transferId" to "fixture-transfer", "index" to 0, "data" to data))
    }

    suspend fun rejectTransfer() =
        deliver("rpc.error", obj("requestId" to readRequest.await(),
            "code" to "FIXTURE_PRIVATE_ERROR", "message" to "fixture-error-message"))

    private fun respond(id: String, result: JsonValue) =
        deliver("rpc.response", obj("requestId" to id, "result" to result))

    private fun deliver(type: String, payload: JsonValue) {
        val bytes = Json.canonical(obj("v" to 1, "id" to "fixture-envelope", "timestamp" to 1,
            "type" to type, "payload" to payload)).encodeToByteArray()
        val receiver = onMessage
        if (type == "event") recordEvent(bytes.size, receiver != null)
        receiver?.invoke(bytes)
    }

    private fun recordEvent(size: Int, hasReceiver: Boolean) {
        offeredEvents++
        offeredBytes += size
        maxFrameBytes = maxOf(maxFrameBytes, size)
        // 回调仍存在只代表字节进入传输入口，队列可能当场拒绝该帧。
        if (hasReceiver) {
            callbackEvents++
            callbackBytes += size
        }
    }

    override fun onMessage(handler: (ByteArray) -> Unit): AutoCloseable {
        onMessage = handler
        return AutoCloseable { onMessage = null }
    }

    override fun onClose(handler: (String) -> Unit) = AutoCloseable {}
    override suspend fun close() = Unit
}
