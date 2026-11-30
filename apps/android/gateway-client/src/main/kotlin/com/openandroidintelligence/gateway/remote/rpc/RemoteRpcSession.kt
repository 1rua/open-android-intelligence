package com.openandroidintelligence.gateway.remote.rpc

import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** 已认证的字节通道；每个实例只能拥有一个 Noise/连接代际。 */
interface RemoteMessageTransport {
    suspend fun send(bytes: ByteArray)
    fun onMessage(handler: (ByteArray) -> Unit): AutoCloseable
    fun onClose(handler: (String) -> Unit): AutoCloseable
    suspend fun close()
}

/** RPC 等待先登记再发送；关闭同时终止待响应和所有观察者，绝不迁移到其他目标。 */
class RemoteRpcSession(
    override val scope: RemoteRpcConnectionScope,
    override val capabilities: Set<String>,
    private val transport: RemoteMessageTransport,
    parentScope: CoroutineScope,
    private val host: RemoteRpcHostHandler? = null,
    private val onClosed: (String) -> Unit = {},
) : RemoteRpcChannel {
    private val lock = Any()
    private val lifetime = SupervisorJob(parentScope.coroutineContext[Job])
    private val worker = CoroutineScope(parentScope.coroutineContext + lifetime)
    private val cleanupScope = parentScope
    private val outgoingEvents = AtomicLong(0)
    private class Pending(val result: CompletableDeferred<JsonValue>, var sent: Boolean = false)
    private val pending = mutableMapOf<String, Pending>()
    private val subscribers = mutableSetOf<Channel<RemoteRpcEvent>>()
    private val requests = mutableSetOf<String>()
    private var closedCode: String? = null
    private var lastEventSeq: Long? = null
    private val incoming = Channel<ByteArray>(128)
    private var messageSubscription: AutoCloseable? = null
    private var closeSubscription: AutoCloseable? = null
    override val events: Flow<RemoteRpcEvent> = flow {
        val channel = Channel<RemoteRpcEvent>(128)
        synchronized(lock) { closedCode?.let { throw channelFailure(it) }; subscribers += channel }
        try { for (event in channel) emit(event) } finally { synchronized(lock) { subscribers -= channel }; channel.cancel() }
    }
    init {
        lifetime.invokeOnCompletion { terminate("CLIENT_CLOSED") }
        val receive = transport.onMessage { bytes ->
            if (!incoming.trySend(bytes.copyOf()).isSuccess) terminate("TRANSPORT_CLOSED")
        }
        messageSubscription = receive
        val closed = transport.onClose(::terminate)
        closeSubscription = closed
        if (closedCode != null) { receive.close(); closed.close() }
        worker.launch {
            try { for (bytes in incoming) handle(bytes) }
            catch (_: CancellationException) { throw CancellationException() }
            catch (_: Exception) { terminate("INVALID_MESSAGE") }
        }
        if (host != null) worker.launch {
            try { host.events(scope).collect { event -> sendEnvelope("event", obj("event" to event.event, "data" to event.data, "seq" to outgoingEvents.incrementAndGet())) } }
            catch (_: Exception) { terminate("HOST_EVENT_FAILED") }
        }
    }
    override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
        require(method.isNotBlank() && requestId.isNotBlank() && timeoutMs > 0)
        val result = CompletableDeferred<JsonValue>()
        val call = Pending(result)
        synchronized(lock) {
            closedCode?.let { throw channelFailure(it, RemoteDeliveryOutcome.NOT_SENT) }
            if (pending.size >= 128) throw RemoteRpcException("RATE_LIMITED", RemoteDeliveryOutcome.NOT_SENT)
            if (pending.putIfAbsent(requestId, call) != null) throw RemoteRpcException("RPC_REQUEST_CONFLICT")
        }
        val sending = worker.launch {
            try {
                synchronized(lock) {
                    closedCode?.let { throw channelFailure(it, RemoteDeliveryOutcome.NOT_SENT) }
                    if (pending[requestId] !== call) return@launch
                    // 进入传输写入后无法证明对端未接收，后续失败一律保留未知。
                    call.sent = true
                }
                sendEnvelope("rpc.request", obj("method" to method, "params" to params), requestId)
            }
            catch (_: Exception) { terminate("TRANSPORT_CLOSED") }
        }
        return try {
            withTimeout(timeoutMs) { result.await() }
        } catch (_: TimeoutCancellationException) {
            throw channelFailure("RPC_TIMEOUT", if (call.sent) RemoteDeliveryOutcome.UNKNOWN else RemoteDeliveryOutcome.NOT_SENT)
        }
        finally { synchronized(lock) { pending.remove(requestId, call) }; sending.cancel() }
    }
    private suspend fun handle(bytes: ByteArray) {
        val message = RemoteWireJson.decode(bytes).objectValue()
        if (message.longValue("v") != 1L || message.longValue("timestamp") <= 0) throw RemoteRpcException("INVALID_MESSAGE")
        val payload = message.value("payload").objectValue()
        when (message.requiredText("type")) {
            "rpc.response" -> synchronized(lock) { pending.remove(payload.requiredText("requestId")) }?.result?.complete(payload.value("result"))
            "rpc.error" -> {
                val wireCode = payload.requiredText("code")
                val code = wireCode.takeIf { Regex("[A-Z0-9_]{1,128}").matches(it) } ?: "RPC_FAILED"
                val result = synchronized(lock) { pending.remove(payload.requiredText("requestId")) }?.result
                if (result != null) {
                    val fields = JsonValue.JObject(payload.fields.filter { it.first != "requestId" })
                    result.completeExceptionally(RemoteRpcException(
                        code, RemoteDeliveryOutcome.REJECTED, RemoteRpcFailureOrigin.REMOTE,
                        RemoteRpcDiagnostic(wireCode, fields),
                    ))
                }
            }
            "event" -> {
                val seq = (payload.fields.firstOrNull { it.first == "seq" }?.second as? JsonValue.JNumber)?.raw?.toLongOrNull()
                synchronized(lock) {
                    if (closedCode != null) return
                    if (seq != null) {
                        if (seq < 0 || lastEventSeq?.let { seq <= it } == true) throw RemoteRpcException("EVENT_SEQUENCE_INVALID")
                        lastEventSeq = seq
                    }
                    val event = RemoteRpcEvent(payload.requiredText("event"), payload.value("data"))
                    subscribers.forEach { if (!it.trySend(event).isSuccess) throw RemoteRpcException("EVENT_DELIVERY_FAILED") }
                }
            }
            "rpc.request" -> {
                val id = message.requiredText("id")
                synchronized(lock) {
                    if (closedCode != null) return
                    if (requests.size >= 128) throw RemoteRpcException("RATE_LIMITED")
                    if (!requests.add(id)) throw RemoteRpcException("RPC_REQUEST_REPLAYED")
                }
                worker.launch {
                    try {
                        val handler = host ?: throw RemoteRpcException("METHOD_NOT_ALLOWED")
                        val result = handler.invoke(scope, payload.requiredText("method"), payload.value("params").objectValue())
                        sendEnvelope("rpc.response", obj("requestId" to id, "result" to result))
                    } catch (failure: RemoteRpcException) {
                        sendEnvelope("rpc.error", obj("requestId" to id, "code" to failure.code, "message" to failure.code))
                    } catch (_: Exception) {
                        sendEnvelope("rpc.error", obj("requestId" to id, "code" to "RPC_FAILED", "message" to "RPC_FAILED"))
                    } finally { synchronized(lock) { requests -= id } }
                }
            }
            else -> throw RemoteRpcException("INVALID_MESSAGE")
        }
    }
    private suspend fun sendEnvelope(type: String, payload: JsonValue.JObject, id: String = UUID.randomUUID().toString()) {
        synchronized(lock) { closedCode?.let { throw channelFailure(it) } }
        transport.send(Json.canonical(obj("v" to 1, "id" to id, "type" to type,
            "timestamp" to System.currentTimeMillis(), "payload" to payload)).encodeToByteArray())
    }
    private fun terminate(code: String) {
        val pendingCopy: List<Pending>
        val subscriberCopy: List<Channel<RemoteRpcEvent>>
        synchronized(lock) {
            if (closedCode != null) return
            closedCode = code; pendingCopy = pending.values.toList(); pending.clear()
            subscriberCopy = subscribers.toList(); subscribers.clear(); requests.clear()
        }
        val failure = channelFailure(code, RemoteDeliveryOutcome.UNKNOWN)
        pendingCopy.forEach {
            it.result.completeExceptionally(channelFailure(code, if (it.sent) RemoteDeliveryOutcome.UNKNOWN else RemoteDeliveryOutcome.NOT_SENT))
        }
        subscriberCopy.forEach { it.close(failure) }
        closeRemoteConnectionResources(
            // 先撤销认证身份；观察取消、账本写入或某个订阅关闭失败仍须继续其余清理。
            { onClosed(code) }, { host?.connectionClosed(scope); Unit },
            { incoming.close(); Unit }, { messageSubscription?.close(); Unit }, { closeSubscription?.close(); Unit },
            { lifetime.cancel() }, { cleanupScope.launch(NonCancellable) { transport.close() }; Unit },
        )
    }
    private fun channelFailure(code: String, delivery: RemoteDeliveryOutcome = RemoteDeliveryOutcome.NOT_SENT): RemoteRpcException {
        val origin = when (code) {
            "RPC_TIMEOUT", "TRANSPORT_CLOSED", "RTC_CLOSED", "WS_CLOSED", "NOISE_HANDSHAKE_FAILED" ->
                RemoteRpcFailureOrigin.LOCAL_TRANSPORT
            else -> RemoteRpcFailureOrigin.LOCAL
        }
        return RemoteRpcException(code, delivery, origin)
    }

    override suspend fun close() {
        try { terminate("CLIENT_CLOSED") }
        finally { transport.close() }
    }
}
