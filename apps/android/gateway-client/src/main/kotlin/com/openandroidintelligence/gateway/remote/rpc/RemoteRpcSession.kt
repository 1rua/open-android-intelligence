package com.openandroidintelligence.gateway.remote.rpc

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow

/** 已认证的字节通道；每个实例只能拥有一个 Noise/连接代际。 */
interface RemoteMessageTransport {
    /** 服务端授权到期后，已入队的请求也必须在交付前拦截。 */
    val authorized: Boolean get() = true
    val activeTransport: StateFlow<RemoteTransportType?> get() = EmptyActiveTransport

    suspend fun send(bytes: ByteArray)

    /** 有发送队列的传输须在取得发送权后、修改加密状态前执行检查。 */
    suspend fun send(bytes: ByteArray, canSend: () -> Boolean) {
        if (canSend()) send(bytes)
    }

    fun onMessage(handler: (ByteArray) -> Unit): AutoCloseable
    fun onClose(handler: (String) -> Unit): AutoCloseable
    suspend fun close()
}

/** 为单次 RPC 创建。请求原子撤销后记录本机证据，调用者仍收到原取消。 */
class RemoteRpcCancellationEvidence(
    private val connection: RemoteRpcConnectionScope,
    private val requestId: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RemoteRpcCancellationEvidence>

    var retiredBeforeSend = false
        private set

    internal fun recordRetirement(connection: RemoteRpcConnectionScope, requestId: String) {
        if (this.connection == connection && this.requestId == requestId) retiredBeforeSend = true
    }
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
    override val guardsTransportSend: Boolean get() = true
    override val activeTransport: StateFlow<RemoteTransportType?> = transport.activeTransport

    private val lock = Any()
    private val lifetime = SupervisorJob(parentScope.coroutineContext[Job])
    private val worker = CoroutineScope(parentScope.coroutineContext + lifetime)
    private val cleanupScope = parentScope
    private val outgoingEvents = AtomicLong(0)
    private class Pending(val result: CompletableDeferred<JsonValue>, var sent: Boolean = false)
    private val pending = mutableMapOf<String, Pending>()
    private val sendingIds = mutableSetOf<String>()
    private val subscriberIds = AtomicLong()
    private val subscribers = mutableMapOf<RpcReceiveQueue<RemoteRpcEvent>, RemoteStreamRoute?>()
    private val requests = mutableSetOf<String>()
    private var closedCode: String? = null
    private var lastEventSeq: Long? = null
    private val eventDemand = Channel<Unit>(Channel.CONFLATED)
    private val incoming = RpcReceiveQueue<ByteArray>(scope.generation, RpcReceiveQueue.Stage.INCOMING)
    private var messageSubscription: AutoCloseable? = null
    private var closeSubscription: AutoCloseable? = null
    override val events: Flow<RemoteRpcEvent> = RoutedRpcEvents(subscribe(null), ::subscribe)

    private fun subscribe(route: RemoteStreamRoute?): Flow<RemoteRpcEvent> = flow {
        val channel = RpcReceiveQueue<RemoteRpcEvent>(scope.generation, RpcReceiveQueue.Stage.SUBSCRIBER, subscriberIds.incrementAndGet())
        synchronized(lock) { closedCode?.let { throw channelFailure(it) }; subscribers[channel] = route }
        try { channel.consume { emit(it) } } finally { synchronized(lock) { subscribers -= channel }; channel.cancel() }
    }
    init {
        lifetime.invokeOnCompletion { terminate("CLIENT_CLOSED") }
        val receive = transport.onMessage { bytes ->
            if (incoming.offer(bytes.copyOf(), bytes.size) == RpcReceiveQueue.Admission.EXHAUSTED) terminate("TRANSPORT_CLOSED")
        }
        messageSubscription = receive
        val closed = transport.onClose(::terminate)
        closeSubscription = closed
        if (closedCode != null) { receive.close(); closed.close() }
        worker.launch {
            runCatching { incoming.consume(::handle) }.onFailure { failure ->
                if (failure !is Exception || failure is CancellationException) throw failure
                terminate("INVALID_MESSAGE", failure)
            }
        }
        if (host != null) worker.launch { observeHostEvents(host) }
    }

    private suspend fun observeHostEvents(handler: RemoteRpcHostHandler) {
        while (currentCoroutineContext().isActive) {
            runCatching { handler.events(scope).collect(::sendHostEvent) }.onFailure { failure ->
                failure.rethrowRemoteFatalOrCancellation()
                logger.warning("HOST_EVENT_SUBSCRIPTION_FAILED")
            }
            runCatching { handler.failEventStreams(scope, ::sendHostEvent) }.onFailure { failure ->
                failure.rethrowRemoteFatalOrCancellation()
                logger.warning("HOST_EVENT_CLEANUP_FAILED")
            }
            // 后续开流才恢复事件采集。真实认证连接和普通 RPC 始终独立。
            eventDemand.receive()
        }
    }

    private suspend fun sendHostEvent(event: RemoteRpcEvent) {
        val bytes = runCatching {
            envelope("event", obj("event" to event.event, "data" to event.data, "seq" to outgoingEvents.incrementAndGet()))
        }.getOrElse { failure ->
            failure.rethrowRemoteFatalOrCancellation()
            logger.warning("HOST_EVENT_ENCODING_FAILED")
            return
        }
        sendFrame(bytes)
    }

    override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
        require(method.isNotBlank() && requestId.isNotBlank() && timeoutMs > 0)
        val bytes = runCatching { envelope("rpc.request", obj("method" to method, "params" to params), requestId) }.getOrElse {
            it.rethrowRemoteFatalOrCancellation()
            throw RemoteRpcException("INVALID_MESSAGE", RemoteDeliveryOutcome.NOT_SENT)
        }
        val result = CompletableDeferred<JsonValue>()
        val call = Pending(result)
        synchronized(lock) {
            closedCode?.let { throw channelFailure(it, RemoteDeliveryOutcome.NOT_SENT) }
            if (pending.size >= 128 || sendingIds.size >= 128) throw RemoteRpcException("RATE_LIMITED", RemoteDeliveryOutcome.NOT_SENT)
            if (requestId in sendingIds || pending.putIfAbsent(requestId, call) != null) throw RemoteRpcException("RPC_REQUEST_CONFLICT")
            sendingIds += requestId
        }
        // 只把本次检查交给发送任务，发送任务仍由连接持有。
        val guard = currentCoroutineContext()[RemoteRpcSendGuard]
        val sending = worker.launch(start = CoroutineStart.LAZY) { sendRequest(bytes, requestId, call, guard) }
        sending.invokeOnCompletion { synchronized(lock) { sendingIds -= requestId } }
        sending.start()
        return awaitResponse(requestId, call, sending, timeoutMs)
    }

    private suspend fun sendRequest(bytes: ByteArray, requestId: String, call: Pending, guard: RemoteRpcSendGuard?) {
        if (guard == null) {
            if (claimSend(requestId, call)) sendFrame(bytes)
            return
        }
        var rejection: Throwable? = null
        withOpenTransport {
            transport.send(bytes) {
                // 发送锁内先取目标锁，再取 RPC 登记锁。登记锁内不调用守卫。
                guard.claimIfCurrent { claimSend(requestId, call) }.getOrElse {
                    rejection = it
                    false
                }
            }
        }
        // 解开发送锁后再唤醒调用方，拒绝仅结束当前 RPC。
        rejection?.let(call.result::completeExceptionally)
    }

    private fun claimSend(requestId: String, call: Pending): Boolean = synchronized(lock) {
        if (closedCode != null || pending[requestId] !== call) return false
        // 已交给传输的帧由连接负责写完，调用方超时只结束等待。
        call.sent = true
        true
    }

    private suspend fun awaitResponse(requestId: String, call: Pending, sending: Job, timeoutMs: Long): JsonValue {
        var wasCancelled = false
        val outcome: RemoteDeliveryOutcome
        val response = try {
            withTimeoutOrNull(timeoutMs) { call.result.await() }
        } catch (cancelled: CancellationException) {
            wasCancelled = true
            throw cancelled
        } finally {
            outcome = retireWaiter(requestId, call, sending)
            if (wasCancelled && outcome == RemoteDeliveryOutcome.NOT_SENT) {
                currentCoroutineContext()[RemoteRpcCancellationEvidence]?.recordRetirement(scope, requestId)
            }
        }
        return response ?: throw channelFailure("RPC_TIMEOUT", outcome)
    }

    private fun retireWaiter(requestId: String, call: Pending, sending: Job): RemoteDeliveryOutcome {
        // 先在登记锁内撤销。迟到的发送任务须仍持有原登记项才能开始发送。
        val sent = synchronized(lock) { pending.remove(requestId, call); call.sent }
        if (sent) return RemoteDeliveryOutcome.UNKNOWN
        sending.cancel()
        return RemoteDeliveryOutcome.NOT_SENT
    }
    private fun handle(bytes: ByteArray) {
        if (!transport.authorized) return
        val message = RemoteWireJson.decode(bytes).objectValue()
        if (message.longValue("v") != 1L || message.longValue("timestamp") <= 0) throw RemoteRpcException("INVALID_MESSAGE")
        val payload = message.value("payload").objectValue()
        when (message.requiredText("type")) {
            "rpc.response" -> synchronized(lock) { pending.remove(payload.requiredText("requestId")) }?.result?.complete(payload.value("result"))
            "rpc.error" -> receiveRpcError(payload)
            "event" -> fanOutEvent(payload, bytes.size)
            "rpc.request" -> acceptHostRequest(message.requiredText("id"), payload)
            else -> throw RemoteRpcException("INVALID_MESSAGE")
        }
    }
    private fun receiveRpcError(payload: JsonValue.JObject) {
        val wireCode = payload.requiredText("code")
        val code = wireCode.takeIf { errorCodePattern.matches(it) } ?: "RPC_FAILED"
        val result = synchronized(lock) { pending.remove(payload.requiredText("requestId")) }?.result ?: return
        val fields = JsonValue.JObject(payload.fields.filter { it.first != "requestId" })
        result.completeExceptionally(RemoteRpcException(
            code, RemoteDeliveryOutcome.REJECTED, RemoteRpcFailureOrigin.REMOTE,
            RemoteRpcDiagnostic(wireCode, fields),
        ))
    }

    private fun acceptHostRequest(id: String, payload: JsonValue.JObject) {
        synchronized(lock) {
            if (closedCode != null) return
            if (requests.size >= 128) throw RemoteRpcException("RATE_LIMITED")
            if (!requests.add(id)) throw RemoteRpcException("RPC_REQUEST_REPLAYED")
        }
        launchHostRequest(id, payload)
    }

    private fun fanOutEvent(payload: JsonValue.JObject, size: Int) {
        val seq = (payload.fields.firstOrNull { it.first == "seq" }?.second as? JsonValue.JNumber)?.raw?.toLongOrNull()
        val recipients = synchronized(lock) {
            if (closedCode != null) return
            if (seq != null) {
                if (seq < 0 || lastEventSeq?.let { seq <= it } == true) throw RemoteRpcException("EVENT_SEQUENCE_INVALID")
                lastEventSeq = seq
            }
            subscribers.toList()
        }
        val event = RemoteRpcEvent(payload.requiredText("event"), payload.value("data"))
        // 订阅者可能在投递线程直接运行并更新会话投影，不能持有 RPC 锁唤醒它。
        recipients.forEach { (recipient, route) ->
            // 无关会话的事件不消耗本流的条数和字节预算。
            if (route != null && !route.accepts(event)) return@forEach
            val result = recipient.offer(event, size)
            if (result == RpcReceiveQueue.Admission.EXHAUSTED) {
                // 仅终止已经发生缺口的订阅。收包协程继续接收其他流以及分片读取的响应。
                synchronized(lock) { subscribers.remove(recipient) }
                recipient.close(channelFailure("EVENT_DELIVERY_FAILED", RemoteDeliveryOutcome.UNKNOWN))
            }
        }
    }

    private fun launchHostRequest(id: String, payload: JsonValue.JObject) {
        val requestLifetime = SupervisorJob(lifetime)
        val request = CoroutineScope(worker.coroutineContext + requestLifetime).launch(start = CoroutineStart.LAZY) {
            val response = runCatching {
                if (!transport.authorized) return@launch
                val handler = host ?: throw RemoteRpcException("METHOD_NOT_ALLOWED")
                val method = payload.requiredText("method")
                val result = handler.invoke(scope, method, payload.value("params").objectValue())
                if (method == "harness.remote.stream.open") eventDemand.trySend(Unit)
                envelope("rpc.response", obj("requestId" to id, "result" to result))
            }.getOrElse { failure ->
                failure.rethrowRemoteFatalOrCancellation()
                val code = (failure as? RemoteRpcException)?.code?.takeIf(errorCodePattern::matches) ?: "RPC_FAILED"
                envelope("rpc.error", obj("requestId" to id, "code" to code, "message" to code))
            }
            sendFrame(response)
        }
        request.invokeOnCompletion {
            synchronized(lock) { requests -= id }
            requestLifetime.complete()
        }
        request.start()
    }

    private fun envelope(type: String, payload: JsonValue.JObject, id: String = UUID.randomUUID().toString()): ByteArray =
        Json.canonical(obj("v" to 1, "id" to id, "type" to type,
            "timestamp" to System.currentTimeMillis(), "payload" to payload)).encodeToByteArray()

    private suspend fun sendFrame(bytes: ByteArray) = withOpenTransport { transport.send(bytes) }

    private inline fun withOpenTransport(send: () -> Unit) {
        if (synchronized(lock) { closedCode != null }) return
        runCatching(send).onFailure { failure ->
            if (failure !is Exception) throw failure
            failure.rethrowRemoteFatalOrCancellation()
            runCatching { terminate("TRANSPORT_CLOSED") }.onFailure {
                it.rethrowRemoteFatalOrCancellation()
                logger.warning("CONNECTION_CLEANUP_FAILED")
            }
        }
    }
    private fun terminate(code: String, cause: Exception? = null) {
        val pendingCopy: List<Pending>
        val subscriberCopy: List<RpcReceiveQueue<RemoteRpcEvent>>
        synchronized(lock) {
            if (closedCode != null) return
            closedCode = code; pendingCopy = pending.values.toList(); pending.clear()
            subscriberCopy = subscribers.keys.toList(); subscribers.clear(); requests.clear()
        }
        GatewayLog.connectionEvent("RPC_END", scope.generation, rpcCloseReason(code, cause),
            result = "CLOSED", fields = mapOf("pending" to pendingCopy.size, "sent" to pendingCopy.count { it.sent },
                "subscribers" to subscriberCopy.size))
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

    private companion object {
        val errorCodePattern = Regex("[A-Z0-9_]{1,128}")
        val logger: Logger = Logger.getLogger("RemoteRpcSession")
    }
}
