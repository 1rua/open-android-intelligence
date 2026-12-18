package com.openandroidintelligence.gateway.remote.facade

import com.openandroidintelligence.control.remote.ControlAccessBinding
import com.openandroidintelligence.control.remote.ControlRequestException
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 固定上游 Harness carrier；观察属于真实连接，关闭由执行总线按执行栅栏处理在途请求。 */
class PhoneRemoteRpcHostHandler(
    private val coroutineScope: CoroutineScope,
    private val router: PhoneVirtualHostRouter,
    private val authenticatedAccess: (RemoteRpcConnectionScope) -> ControlAccessBinding,
) : RemoteRpcHostHandler, AutoCloseable {
    private data class PendingEvent(
        val streamId: String,
        val source: Observation,
        val event: RemoteRpcEvent,
        val epoch: Long,
        val metadataOnly: Boolean,
        val sanitizeContent: ((JsonValue) -> JsonValue)? = null,
    )
    private class Observation {
        lateinit var job: Job
        val delivery = Mutex()
        val ending = AtomicBoolean()
    }

    private class Connection(val scope: RemoteRpcConnectionScope, parent: CoroutineScope) {
        val lifetime = SupervisorJob(parent.coroutineContext[Job])
        val worker = CoroutineScope(parent.coroutineContext + lifetime)
        val events = MutableSharedFlow<PendingEvent>(extraBufferCapacity = 128)
        val streams = ConcurrentHashMap<String, Observation>()
        val closed = MutableStateFlow(false)
    }
    private val connectionLock = Any()
    private var closed = false
    private val connections = mutableMapOf<RemoteRpcConnectionScope, Connection>()
    private fun connection(scope: RemoteRpcConnectionScope): Connection {
        authenticatedAccess(scope)
        return synchronized(connectionLock) {
            check(!closed) { "REMOTE_CONNECTION_CLOSED" }
            // 断开先撤销认证身份；再次核对封闭首次观察登记与关闭交错的窗口。
            authenticatedAccess(scope)
            connections.getOrPut(scope) { Connection(scope, coroutineScope) }
        }
    }
    override fun events(scope: RemoteRpcConnectionScope): Flow<RemoteRpcEvent> {
        val connection = connection(scope)
        val access = authenticatedAccess(scope)
        return channelFlow {
            val collector = launch { connection.events.collect { send(it) } }
            connection.closed.first { it }
            collector.cancel()
        }.buffer(Channel.RENDEZVOUS).transform { pending ->
            val stream = pending.source
            stream.delivery.withLock {
                if (connection.streams[pending.streamId] !== stream) return@withLock
                if (authenticatedAccess(scope) != access) throw ControlRequestException("REMOTE_AUTHORIZATION_CHANGED")
                val sanitize = pending.sanitizeContent
                var terminal = sanitize == null
                val output = if (sanitize == null) {
                    router.outputEpoch(access)
                    pending.event
                } else runCatching {
                    // 最终出队时核对授权，等待发送的旧正文不能绕过撤权。
                    router.requireOutput(access, pending.epoch, pending.metadataOnly)
                    val fields = pending.event.data as JsonValue.JObject
                    pending.event.copy(data = JsonValue.JObject(fields.fields.map { (key, value) ->
                        key to if (key == "value") sanitize(value) else value
                    }))
                }.getOrElse { failure ->
                    failure.rethrowRemoteFatalOrCancellation()
                    stream.ending.set(true)
                    terminal = true
                    stream.job.cancel()
                    router.outputEpoch(access)
                    streamUnavailable(pending.streamId)
                }
                try { emit(output) }
                finally { if (terminal) connection.streams.remove(pending.streamId, stream) }
            }
        }
    }

    override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject): JsonValue {
        val connection = connection(scope)
        val access = authenticatedAccess(scope)
        val fields = params.fields.toMap()
        return when (method) {
            "harness.transport.describe" -> { exact(fields, emptySet()); router.route(access, method, params) }
            "harness.remote.call" -> {
                exact(fields, setOf("endpoint", "payload"))
                val endpoint = text(fields, "endpoint")
                business(endpoint) { router.route(access, endpoint, fields.getValue("payload")) }
            }
            "harness.remote.stream.open" -> openStream(connection, access, fields)
            "harness.remote.stream.close" -> {
                exact(fields, setOf("streamId"))
                val streamId = text(fields, "streamId")
                connection.streams[streamId]?.let { stream ->
                    val removed = stream.delivery.withLock { connection.streams.remove(streamId, stream) }
                    if (removed) stream.job.cancelAndJoin()
                }
                Json.of(emptyMap<String, Any>())
            }
            else -> throw ControlRequestException("METHOD_NOT_FOUND")
        }
    }

    private fun openStream(connection: Connection, access: ControlAccessBinding, fields: Map<String, JsonValue>): JsonValue {
        val scope = connection.scope
        if (!fields.keys.all { it in setOf("streamId", "endpoint", "payload", "transferFrames") } ||
            !fields.keys.containsAll(setOf("streamId", "endpoint", "payload")) || fields["transferFrames"] == JsonValue.JBool(true))
            throw ControlRequestException("CONTROL_PARAMETERS_INVALID")
        val streamId = text(fields, "streamId")
        val endpoint = text(fields, "endpoint")
        val input = fields.getValue("payload")
        val epoch = router.outputEpoch(access)
        val metadataOnly = router.metadataStream(endpoint, input)
        val stream = Observation()
        stream.job = connection.worker.launch(start = CoroutineStart.LAZY) {
            runCatching {
                // SharedFlow 无重放，等事件消费者就绪后再生成首帧。
                connection.events.subscriptionCount.first { it > 0 }
                authenticatedAccess(scope)
                router.requireOutput(access, epoch, metadataOnly)
                router.stream(access, endpoint, input).collect { value ->
                    authenticatedAccess(scope)
                    val frame = RemoteRpcEvent("harness.remote.frame", Json.of(mapOf(
                        "streamId" to streamId, "hasValue" to true, "value" to value,
                    )))
                    connection.events.emit(PendingEvent(streamId, stream, frame, epoch, metadataOnly) { output ->
                        router.sanitizeStreamContent(access, endpoint, input, output)
                    })
                }
            }.onFailure { failure ->
                failure.rethrowRemoteFatalOrCancellation()
                stream.ending.set(true)
                connection.events.emit(PendingEvent(streamId, stream, streamUnavailable(streamId), epoch, true))
            }
        }
        observeStream(connection, streamId, stream)
        return Json.of(emptyMap<String, Any>())
    }

    private fun observeStream(connection: Connection, streamId: String, stream: Observation) {
        stream.job.invokeOnCompletion {
            // 错误帧出队前保留流 ID，后续同 ID 的订阅不会收到旧流的终态。
            if (!stream.ending.get()) connection.streams.remove(streamId, stream)
        }
        synchronized(connection) {
            if (connection.closed.value) { stream.job.cancel(); throw ControlRequestException("REMOTE_CONNECTION_CLOSED") }
            if (connection.streams.putIfAbsent(streamId, stream) != null) {
                stream.job.cancel()
                throw ControlRequestException("CONTROL_STREAM_CONFLICT")
            }
            stream.job.start()
        }
    }

    override suspend fun failEventStreams(scope: RemoteRpcConnectionScope, emitFailure: suspend (RemoteRpcEvent) -> Unit) {
        val connection = synchronized(connectionLock) { connections[scope] } ?: return
        for ((id, stream) in connection.streams.toList()) {
            stream.delivery.withLock {
                if (connection.streams[id] !== stream) return@withLock
                stream.ending.set(true)
                stream.job.cancel()
                try { emitFailure(streamUnavailable(id)) }
                finally { connection.streams.remove(id, stream) }
            }
        }
    }

    override fun connectionClosed(scope: RemoteRpcConnectionScope) = disconnect(scope)
    fun disconnect(scope: RemoteRpcConnectionScope) {
        val connection = synchronized(connectionLock) { connections.remove(scope) } ?: return
        retire(connection)
    }
    private fun retire(connection: Connection) {
        synchronized(connection) { connection.closed.value = true }
        connection.lifetime.cancel()
        connection.streams.clear()
    }
    override fun close() {
        val retired = synchronized(connectionLock) {
            closed = true
            connections.values.toList().also { connections.clear() }
        }
        retired.forEach(::retire)
    }
    private suspend fun business(endpoint: String, call: suspend () -> JsonValue): JsonValue =
        runCatching { Json.of(mapOf("ok" to true, "value" to call())) }.getOrElse { failure ->
            failure.rethrowRemoteFatalOrCancellation()
            val code = (failure as? ControlRequestException)?.code
                ?: if (endpoint == "session/create") "CONTROL_SESSION_CREATE_FAILED" else "CONTROL_REQUEST_FAILED"
            Json.of(mapOf("ok" to false, "error" to mapOf(
                "code" to code, "message" to router.strings.requestRejected, "details" to emptyMap<String, Any>(),
            )))
        }

    private fun streamUnavailable(streamId: String) = RemoteRpcEvent("harness.remote.stream.closed", Json.of(mapOf(
        "streamId" to streamId, "reason" to "failed", "failure" to mapOf(
            "code" to "CONTROL_STREAM_UNAVAILABLE", "message" to router.strings.streamUnavailable, "details" to emptyMap<String, Any>(),
        ),
    )))
    private fun exact(fields: Map<String, JsonValue>, keys: Set<String>) { if (fields.keys != keys) throw ControlRequestException("CONTROL_PARAMETERS_INVALID") }
    private fun text(fields: Map<String, JsonValue>, name: String) = (fields[name] as? JsonValue.JString)?.value?.takeIf { it.isNotEmpty() }
        ?: throw ControlRequestException("CONTROL_PARAMETERS_INVALID")
}
