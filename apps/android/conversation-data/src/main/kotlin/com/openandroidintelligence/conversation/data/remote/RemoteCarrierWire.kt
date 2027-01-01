package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.gateway.remote.protocol.RemoteProtocolException
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.diagnostics.ConnectionDelivery.Stage as WaitStage
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import kotlinx.coroutines.CancellationException
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

/** 各载体校验自己的外层帧，分片读取、限流和关闭由连接统一处理。 */
internal fun interface RemoteStreamFrameDecoder {
    suspend fun decode(
        data: JsonValue, streamId: String, read: suspend (JsonValue) -> JsonValue, discard: suspend (String) -> Unit,
    ): JsonValue
}

private val defaultFrameDecoder = RemoteStreamFrameDecoder { data, _, read, _ ->
    data.at("frame") ?: data.at("transfer")?.let { read(it) } ?: throw RemoteSessionException("REMOTE_INVALID_STREAM_FRAME")
}

/** 固定上游的三个 transfer carrier 使用同一分块格式，但 RPC 名称保持各自领域。 */
internal class RemoteCarrierWire(private val rpc: RemoteRpcChannel, private val prefix: String) {
    // 复用固定协议每个载体的传输上限，限制读取中和待确认关闭的分片总数。
    private val streamTransfers = Semaphore(MAX_ACTIVE_STREAM_TRANSFERS)

    suspend fun call(
        envelope: JsonValue.JObject,
        transfer: Boolean = false,
        timeoutMs: Long = 30_000,
        beforeDispatch: (suspend () -> Unit)? = null,
    ): JsonValue {
        val json = Json.canonical(envelope)
        val images = if (transfer && beforeDispatch != null) currentCoroutineContext()[RemotePromptImages] else null
        val body = images?.plan(json) ?: RemoteTransferBody().apply { append(json) }
        if (!transfer && body.size <= DIRECT_BYTES) {
            body.clear()
            return dispatchCarrierWrite(beforeDispatch) {
                rpc.invoke("$prefix.call", envelope, timeoutMs = timeoutMs)
            }.unwrapJsonRpc()
        }
        if (body.size == 0) throw unsentPromptError("REMOTE_TRANSFER_TOO_LARGE")
        val id = UUID.randomUUID().toString()
        try {
            stageTransfer(id, body)
            val result = dispatchCarrierWrite(beforeDispatch) { commitTransfer(id, envelope, timeoutMs) }
            if (result.text("kind") == "inline") return result.at("response")?.unwrapJsonRpc() ?: JsonValue.JNull
            return transferResponse(result, id)
        } finally {
            body.clear()
            closeAfterUse("TRANSFER_CLOSE") {
                rpc.invoke("$prefix.transfer.close", obj("transferId" to id), timeoutMs = 5_000)
            }
        }
    }

    /** 宿主只有收到 commit 才派发内部调用。分片暂存失败可以确认尚未送达。 */
    private suspend fun stageTransfer(id: String, body: RemoteTransferBody) {
        try {
            rpc.invoke("$prefix.transfer.open", obj("transferId" to id, "totalBytes" to body.size,
                "totalChunks" to chunks(body.size)))
            body.sendChunks(CHUNK_BYTES) { index, data ->
                rpc.invoke("$prefix.transfer.chunk", obj("transferId" to id, "index" to index,
                    "data" to Base64.getEncoder().encodeToString(data)))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: RemoteRpcException) {
            throw failure.notDispatched()
        } catch (failure: IllegalArgumentException) {
            throw failure.transferNotDispatched()
        } catch (failure: IllegalStateException) {
            throw failure.transferNotDispatched()
        } catch (failure: java.io.IOException) {
            throw failure.transferNotDispatched()
        }
    }

    private fun Exception.transferNotDispatched() = RemoteSessionException(
        (this as? RemoteSessionException)?.code ?: "REMOTE_TRANSFER_NOT_SENT", conversationFailure(), RemoteDeliveryOutcome.NOT_SENT,
    ).apply { initCause(this@transferNotDispatched) }

    private fun RemoteRpcException.notDispatched() =
        RemoteRpcException(code, RemoteDeliveryOutcome.NOT_SENT, origin, diagnostic, localTransportTimedOut)
            .apply { initCause(this@notDispatched) }

    private suspend fun transferResponse(result: JsonValue, id: String): JsonValue {
        val response = remoteOperation {
            if (result.text("transferId") != id) throw RemoteSessionException("REMOTE_INVALID_TRANSFER")
            readTransfer(result)
        }.getOrElse { failure ->
            // 提交已到达宿主，读取回执失败无法判断消息是否运行。
            throw RemoteSessionException("REMOTE_RESPONSE_UNAVAILABLE", failure.conversationFailure(), RemoteDeliveryOutcome.UNKNOWN)
        }
        return response.unwrapJsonRpc()
    }

    private suspend fun commitTransfer(id: String, envelope: JsonValue.JObject, timeoutMs: Long): JsonValue = try {
        rpc.invoke("$prefix.transfer.commit", obj("transferId" to id), timeoutMs = timeoutMs)
    } catch (failure: RemoteRpcException) {
        if (prefix != "agent.acp" || envelope.text("method") != "session/prompt" ||
            failure.code != "TRANSFER_NOT_FOUND" ||
            failure.origin != RemoteRpcFailureOrigin.REMOTE || failure.deliveryOutcome != RemoteDeliveryOutcome.REJECTED
        ) throw failure
        // 固定 Host eef232d2 查不到入站分块时在 callDomain 前拒绝提交，提示词尚未发出。
        throw failure.notDispatched()
    }

    suspend fun readTransfer(descriptor: JsonValue): JsonValue {
        val id = descriptor.requiredText("transferId")
        val total = descriptor.transferNumber("totalBytes")?.takeIf { it in 1..MAX_BYTES.toLong() }?.toInt()
            ?: throw RemoteSessionException("REMOTE_INVALID_TRANSFER")
        if (descriptor.text("kind") != "chunked" || descriptor.transferNumber("totalChunks") != chunks(total).toLong()) {
            throw RemoteSessionException("REMOTE_INVALID_TRANSFER")
        }
        val response = ByteArray(total)
        try {
            repeat(chunks(total)) { index ->
                val part = rpc.invoke("$prefix.transfer.read", obj("transferId" to id, "index" to index))
                if (part.text("transferId") != id || part.transferNumber("index") != index.toLong()) {
                    throw RemoteSessionException("REMOTE_INVALID_TRANSFER")
                }
                val encoded = part.requiredText("data")
                if (encoded.length > ((CHUNK_BYTES + 2) / 3) * 4) throw RemoteSessionException("REMOTE_INVALID_TRANSFER")
                val data = decodeRemoteBytes(encoded, "REMOTE_INVALID_TRANSFER")
                try {
                    if (data.size != minOf(CHUNK_BYTES, total - index * CHUNK_BYTES) || Base64.getEncoder().encodeToString(data) != encoded) {
                        throw RemoteSessionException("REMOTE_INVALID_TRANSFER")
                    }
                    data.copyInto(response, index * CHUNK_BYTES)
                } finally { data.fill(0) }
            }
            return RemoteWireJson.decode(response)
        } finally { response.fill(0) }
    }

    /** 先注册事件再打开流；取消和换代都以同一个旧通道关闭原订阅。 */
    fun stream(open: (String) -> JsonValue.JObject, decoder: RemoteStreamFrameDecoder = defaultFrameDecoder,
        acceptsSessionId: String? = null): Flow<JsonValue> =
        streamWithEnvelope(open, decoder, acceptsSessionId) { _, frame -> frame }

    /** 活动状态只来自已认证的外层事件。保留同一解码和分片关闭流程，不改变帧正文。 */
    fun <T> streamWithEnvelope(
        open: (String) -> JsonValue.JObject, decoder: RemoteStreamFrameDecoder, acceptsSessionId: String?,
        wrap: (JsonValue?, JsonValue) -> T,
    ): Flow<T> = channelFlow {
        val streamId = UUID.randomUUID().toString()
        val diagnostics = RemoteStreamDiagnostics(rpc.scope.generation, this)
        val queued = Channel<RemoteRpcEvent>(STREAM_QUEUE_CAPACITY)
        val ready = CompletableDeferred<Unit>()
        val listener = launch(start = CoroutineStart.UNDISPATCHED) {
            collectMatchingFrames(queued, streamId, acceptsSessionId?.let { "session:$it" })
        }
        val delivery = launch { forwardFrames(queued, decoder, diagnostics, ready, streamId, wrap) }
        try {
            rpc.invoke("$prefix.stream.open", open(streamId))
            send(wrap(null, obj("type" to "remote-stream-ready")))
            ready.complete(Unit)
            awaitClose()
        } finally {
            listener.cancel()
            delivery.cancel()
            queued.cancel()
            diagnostics.close()
            closeAfterUse("STREAM_CLOSE") {
                rpc.invoke("$prefix.stream.close", obj("streamId" to streamId), timeoutMs = 5_000)
            }
        }
    }

    private suspend fun collectMatchingFrames(
        queued: Channel<RemoteRpcEvent>, streamId: String, sessionStreamId: String?,
    ) {
        val frameEvent = "$prefix.frame"
        val endEvent = "$prefix.stream.closed"
        try {
            // 只保留匹配流的事件引用，实际分片取回由下游串行完成。
            rpc.events.catch { queued.close(it) }.firstOrNull { event ->
                if (event.event != frameEvent && event.event != endEvent) return@firstOrNull false
                val receivedId = event.data.text("streamId")
                if (receivedId == null || (receivedId != streamId && receivedId != sessionStreamId)) return@firstOrNull false
                queued.send(event)
                event.event == endEvent
            }
        } finally {
            queued.close()
        }
    }

    private suspend fun <T> ProducerScope<T>.forwardFrames(
        queued: ReceiveChannel<RemoteRpcEvent>, decoder: RemoteStreamFrameDecoder, diagnostics: RemoteStreamDiagnostics,
        ready: CompletableDeferred<Unit>, streamId: String, wrap: (JsonValue?, JsonValue) -> T,
    ) {
        val endEvent = "$prefix.stream.closed"
        while (true) {
            val next = queued.receiveCatching()
            val event = next.getOrNull()
            if (event == null) {
                close(next.exceptionOrNull() ?: RemoteSessionException("REMOTE_CHANNEL_CLOSED"))
                return
            }
            if (event.event == endEvent) {
                ready.await()
                forwardStreamEnd(event.data, wrap)
                return
            }
            val value = decoder.decode(event.data, streamId,
                read = { readStreamTransfer(it, diagnostics) },
                discard = { closeStreamTransfer(it, diagnostics) },
            )
            diagnostics.observeWait(WaitStage.CARRIER_SEND) { send(wrap(event.data, value)) }
        }
    }

    private suspend fun ProducerScope<*>.readStreamTransfer(descriptor: JsonValue, diagnostics: RemoteStreamDiagnostics): JsonValue {
        val transferId = descriptor.requiredText("transferId")
        streamTransfers.acquire()
        return try {
            diagnostics.readTransfer { readTransfer(descriptor) }
        } finally {
            // 校验完成的帧可以立即交付。清理仍归属于原流和原连接，并在取消时收尾。
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    closeStreamTransfer(transferId, diagnostics)
                } finally {
                    streamTransfers.release()
                }
            }
        }
    }

    private suspend fun closeStreamTransfer(id: String, diagnostics: RemoteStreamDiagnostics) {
        closeAfterUse("TRANSFER_CLOSE") {
            diagnostics.observeWait(WaitStage.TRANSFER_CLOSE) {
                rpc.invoke("$prefix.transfer.close", obj("transferId" to id), timeoutMs = 5_000)
            }
        }
    }

    /** 关闭失败单独留痕，不能把已读完的分片或已完成的提交改判为未送达。 */
    private suspend fun closeAfterUse(reason: String, release: suspend () -> Unit) = withContext(NonCancellable) {
        try {
            release()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            reportCleanupFailure(reason, failure)
        } catch (failure: RemoteProtocolException) {
            reportCleanupFailure(reason, failure)
        } catch (failure: java.io.IOException) {
            reportCleanupFailure(reason, failure)
        }
    }

    private fun reportCleanupFailure(reason: String, failure: Exception) {
        GatewayLog.connectionEvent("STREAM_CLEANUP", rpc.scope.generation, reason, result = "FAILED",
            fields = mapOf("exception" to failure.javaClass.simpleName))
    }

    private suspend fun <T> ProducerScope<T>.forwardStreamEnd(data: JsonValue, wrap: (JsonValue?, JsonValue) -> T) {
        val reason = data.requiredText("reason")
        if (reason == "completed" || reason == "cancelled") {
            send(wrap(null, obj("type" to "remote-stream-closed", "reason" to reason)))
            close()
        } else {
            val code = data.at("failure")?.text("code") ?: "REMOTE_STREAM_CLOSED"
            val failure = if (reason == "failed") remoteConversationFailure(data, code)
                else ConversationFailure(ConversationFailureOrigin.UNKNOWN, code, reason = reason)
            close(RemoteSessionException(code, failure))
        }
    }

    companion object {
        private const val STREAM_QUEUE_CAPACITY = 16
        private const val MAX_ACTIVE_STREAM_TRANSFERS = 2
        private const val DIRECT_BYTES = 2 * 1024 * 1024
        private const val CHUNK_BYTES = 512 * 1024
        internal const val MAX_BYTES = 288 * 1024 * 1024
        private fun chunks(bytes: Int) = (bytes + CHUNK_BYTES - 1) / CHUNK_BYTES
    }
}

/** 分片字段必须是可无损转为整数的 JSON 数值。 */
private fun JsonValue.transferNumber(key: String): Long? = try {
    number(key)
} catch (failure: ArithmeticException) {
    throw RemoteSessionException("REMOTE_INVALID_TRANSFER").apply { initCause(failure) }
}

private fun JsonValue.unwrapJsonRpc(): JsonValue {
    if (text("jsonrpc") != "2.0" || at("id") == null) return this
    val error = at("error")?.takeUnless { it == JsonValue.JNull }
    if (error != null) {
        throw RemoteSessionException("REMOTE_JSON_RPC_ERROR", remoteConversationFailure(this), RemoteDeliveryOutcome.REJECTED)
    }
    return at("result") ?: this
}

internal fun decodeRemoteBytes(encoded: String, code: String): ByteArray = try {
    Base64.getDecoder().decode(encoded)
} catch (failure: IllegalArgumentException) {
    throw RemoteSessionException(code).apply { initCause(failure) }
}
