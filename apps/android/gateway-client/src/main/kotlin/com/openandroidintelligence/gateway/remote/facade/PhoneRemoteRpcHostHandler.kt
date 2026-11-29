package com.openandroidintelligence.gateway.remote.facade

import com.openandroidintelligence.control.remote.ControlAccessBinding
import com.openandroidintelligence.control.remote.ControlRequestException
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.*
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

/** 固定上游 Harness carrier；观察属于真实连接，关闭由执行总线按执行栅栏处理在途请求。 */
class PhoneRemoteRpcHostHandler(
    private val coroutineScope: CoroutineScope,
    private val router: PhoneVirtualHostRouter,
    private val authenticatedAccess: (RemoteRpcConnectionScope) -> ControlAccessBinding,
) : RemoteRpcHostHandler, AutoCloseable {
    private data class PendingEvent(
        val streamId: String,
        val source: Job,
        val event: RemoteRpcEvent,
        val epoch: Long,
        val metadataOnly: Boolean,
        val sanitizeContent: ((JsonValue) -> JsonValue)? = null,
    )
    private class Connection(val scope: RemoteRpcConnectionScope, parent: CoroutineScope) {
        val lifetime = SupervisorJob(parent.coroutineContext[Job])
        val worker = CoroutineScope(parent.coroutineContext + lifetime)
        val events = MutableSharedFlow<PendingEvent>(extraBufferCapacity = 128)
        val streams = ConcurrentHashMap<String, Job>()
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
            // 交付绑定本次订阅和授权。窗口内若重新使用流 ID，旧流排队的事件直接丢弃。
            val registered = connection.streams[pending.streamId]
            if (registered !== pending.source && (registered != null || pending.source.isCancelled)) return@transform
            if (authenticatedAccess(scope) != access) throw ControlRequestException("REMOTE_AUTHORIZATION_CHANGED")
            val sanitize = pending.sanitizeContent
            val output = if (sanitize == null) {
                router.outputEpoch(access)
                pending.event
            } else runCatching {
                router.requireOutput(access, pending.epoch, pending.metadataOnly)
                val fields = pending.event.data as JsonValue.JObject
                pending.event.copy(data = JsonValue.JObject(fields.fields.map { (key, value) ->
                    key to if (key == "value") sanitize(value) else value
                }))
            }.getOrElse { failure ->
                failure.rethrowRemoteFatalOrCancellation()
                if (!connection.streams.remove(pending.streamId, pending.source)) return@transform
                pending.source.cancel()
                router.outputEpoch(access)
                streamUnavailable(pending.streamId)
            }
            emit(output)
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
            "harness.remote.stream.open" -> {
                if (!fields.keys.all { it in setOf("streamId", "endpoint", "payload", "transferFrames") } ||
                    !fields.keys.containsAll(setOf("streamId", "endpoint", "payload")) || fields["transferFrames"] == JsonValue.JBool(true))
                    throw ControlRequestException("CONTROL_PARAMETERS_INVALID")
                val streamId = text(fields, "streamId")
                val endpoint = text(fields, "endpoint")
                val input = fields.getValue("payload")
                val epoch = router.outputEpoch(access)
                val metadataOnly = router.metadataStream(endpoint, input)
                lateinit var job: Job
                job = connection.worker.launch(start = CoroutineStart.LAZY) {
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
                            connection.events.emit(PendingEvent(streamId, job, frame, epoch, metadataOnly) { output ->
                                router.sanitizeStreamContent(access, endpoint, input, output)
                            })
                        }
                    }.onFailure { failure ->
                        failure.rethrowRemoteFatalOrCancellation()
                        connection.events.emit(PendingEvent(streamId, job, streamUnavailable(streamId), epoch, true))
                    }
                }
                job.invokeOnCompletion { connection.streams.remove(streamId, job) }
                synchronized(connection) {
                    if (connection.closed.value) { job.cancel(); throw ControlRequestException("REMOTE_CONNECTION_CLOSED") }
                    if (connection.streams.putIfAbsent(streamId, job) != null) { job.cancel(); throw ControlRequestException("CONTROL_STREAM_CONFLICT") }
                    job.start()
                }
                Json.of(emptyMap<String, Any>())
            }
            "harness.remote.stream.close" -> {
                exact(fields, setOf("streamId")); connection.streams.remove(text(fields, "streamId"))?.cancelAndJoin()
                Json.of(emptyMap<String, Any>())
            }
            else -> throw ControlRequestException("METHOD_NOT_FOUND")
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
