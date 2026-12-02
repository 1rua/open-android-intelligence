package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 一个仓储的会话共用事件流，答复仍绑定收到请求时的客户端和所属会话。 */
internal class HarnessEventSubscriptions(
    private val scope: CoroutineScope,
    channel: RemoteRpcChannel,
    private val frames: () -> Flow<JsonValue>,
    private val sendResult: suspend (JsonValue.JObject, suspend () -> Unit) -> JsonValue,
) {
    private class Subscriber(val sessionId: String) {
        val frames = Channel<RemoteFollowFrame>(Channel.BUFFERED)
        var approvalSource: RemoteApprovalSource? = null
    }

    private class Pending(val sessionId: String, val event: String, var replay: JsonValue?)

    private val monitor = Any()
    private val connectionLock = synchronized(connectionLocks) { connectionLocks.getOrPut(channel, ::Mutex) }
    private val subscribers = mutableSetOf<Subscriber>()
    private val pending = mutableMapOf<String, Pending>()
    private var ready: JsonValue? = null
    private var pump: Job? = null

    fun forSession(sessionId: String): Flow<RemoteFollowFrame> = flow {
        val subscriber = Subscriber(sessionId)
        val (reader, replay) = synchronized(monitor) {
            subscribers += subscriber
            val replay = ready?.let { current ->
                subscriber.approvalSource = approvalSource(subscriber, current.requiredText("clientId"))
                buildList {
                    add(RemoteFollowFrame(current))
                    pending.values.filter { it.sessionId == sessionId }.forEach { request ->
                        request.replay?.let { add(RemoteFollowFrame(it, subscriber.approvalSource)) }
                    }
                }
            }.orEmpty()
            (pump ?: scope.launch(start = CoroutineStart.LAZY) { collectFrames() }.also { pump = it }) to replay
        }
        try {
            reader.start()
            for (frame in replay) emit(frame)
            for (frame in subscriber.frames) emit(frame)
        } finally {
            synchronized(monitor) {
                subscribers -= subscriber
                subscriber.approvalSource?.close()
                subscriber.frames.close()
            }
        }
    }

    suspend fun replyQuestion(sessionId: String, args: JsonValue.JObject, isCurrent: () -> Boolean): JsonValue =
        reply(sessionId, args, "user-questions/request", isCurrent)

    private fun approvalSource(subscriber: Subscriber, clientId: String): RemoteApprovalSource =
        RemoteApprovalSource { eventId, allow ->
            reply(subscriber.sessionId, obj("clientId" to clientId, "eventId" to eventId,
                "outcome" to obj("kind" to "result", "value" to if (allow) "allowed-once" else "rejected")),
                "approval/request") { subscriber in subscribers }
        }

    private suspend fun reply(
        sessionId: String,
        args: JsonValue.JObject,
        event: String,
        isCurrent: () -> Boolean,
    ): JsonValue {
        val eventId = args.requiredText("eventId")
        var request: Pending? = null
        val response = sendResult(args) {
            synchronized(monitor) {
                val current = pending[eventId]
                if (!scope.isActive || !isCurrent() || ready?.text("clientId") != args.text("clientId") ||
                    current?.sessionId != sessionId || current.event != event || current.replay == null
                ) throw RemoteRpcException("PERMISSION_NOT_PENDING")
                request = current
            }
        }
        // 成功回执不能证明是谁结算了事件。保留路由以接收 cancel，但不把它再显示给新监听者。
        if (acknowledged(response)) synchronized(monitor) { request?.replay = null }
        return response
    }

    private suspend fun collectFrames() {
        try {
            // 同一连接换工作区时，等待旧流完成关闭再打开。
            connectionLock.withLock { frames().collect(::accept) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            GatewayLog.protocolEvidence("harness.events", mapOf("code" to "HARNESS_EVENTS_UNAVAILABLE"))
        } finally {
            synchronized(monitor) {
                closeSource()
                pump = null
            }
        }
    }

    private suspend fun accept(value: JsonValue) {
        val deliveries = synchronized(monitor) {
            when (value.text("type")) {
                "ready" -> {
                    val id = value.text("clientId")?.takeIf(String::isNotBlank)
                    if (id == null) {
                        closeSource()
                        return
                    }
                    if (ready?.text("clientId") != id) {
                        pending.clear()
                        subscribers.forEach {
                            it.approvalSource?.close()
                            it.approvalSource = approvalSource(it, id)
                        }
                    }
                    ready = value
                    subscribers.map { it to RemoteFollowFrame(value) }
                }
                "waterfall" -> {
                    val event = value.text("event") ?: return
                    if (ready == null || event !in INTERACTIONS) return
                    val id = value.text("eventId")?.takeIf(String::isNotBlank) ?: return
                    val sessionId = value.text("agentId")?.takeIf(String::isNotBlank) ?: return
                    if (id in pending) return
                    pending[id] = Pending(sessionId, event, value)
                    deliveriesFor(sessionId, value)
                }
                "cancel" -> {
                    val id = value.text("eventId") ?: return
                    val request = pending[id] ?: return
                    if (value.at("agentId") != null && value.text("agentId") != request.sessionId) return
                    pending.remove(id)
                    deliveriesFor(request.sessionId, value)
                }
                "emit" -> {
                    val sessionId = value.array("args")?.firstOrNull()?.stringValue() ?: return
                    deliveriesFor(sessionId, value)
                }
                "remote-stream-closed" -> {
                    closeSource()
                    return
                }
                else -> approvalResolution(value)
            }
        }
        for ((subscriber, frame) in deliveries) {
            try {
                subscriber.frames.send(frame)
            } catch (_: ClosedSendChannelException) {
                // 该会话在分发过程中已结束。
            }
        }
    }

    private fun deliveriesFor(sessionId: String, value: JsonValue) = subscribers.filter { it.sessionId == sessionId }
        .map { it to RemoteFollowFrame(value, it.approvalSource) }

    private fun approvalResolution(value: JsonValue): List<Pair<Subscriber, RemoteFollowFrame>> {
        val event = value.at("event") ?: value
        if ((event.text("type") ?: value.text("event")) !in APPROVAL_RESOLUTIONS) return emptyList()
        val body = event.at("data") ?: value.at("payload") ?: event
        val id = body.text("approvalId") ?: body.text("requestHandle") ?: return emptyList()
        val request = pending[id]?.takeIf { it.event == "approval/request" } ?: return emptyList()
        if (APPROVAL_SCOPE_FIELDS.any { body.at(it) != null && body.text(it) != request.sessionId }) return emptyList()
        if (approvalOutcome(body.text("outcome") ?: body.text("decision")) == null) return emptyList()
        request.replay = null
        return deliveriesFor(request.sessionId, value)
    }

    private fun closeSource() {
        if (ready == null) return
        ready = null
        pending.clear()
        subscribers.forEach {
            it.approvalSource?.close()
            it.approvalSource = null
            // 关闭时不能等待下游。若队列已满，结束此本地监听也会使问题源失效。
            if (!it.frames.trySend(RemoteFollowFrame(obj("type" to "remote-stream-closed"))).isSuccess) it.frames.close()
        }
    }

    private fun acknowledged(response: JsonValue): Boolean {
        var value = response
        repeat(2) {
            if (value.at("error")?.let { it != JsonValue.JNull } == true ||
                value.flag("ok") == false || value.flag("success") == false
            ) return false
            if (value.flag("ok") == true && value.at("data") == null) {
                val wrapper = value as? JsonValue.JObject
                value = value.at("value") ?: if (wrapper?.fields?.size == 1) JsonValue.JNull else value
            }
        }
        if (value.at("error")?.let { it != JsonValue.JNull } == true ||
            value.flag("ok") == false || value.flag("success") == false
        ) return false
        val body = value.at("data") ?: value
        if (body.flag("accepted") == false) return false
        return body == JsonValue.JNull || (body as? JsonValue.JObject)?.fields?.isEmpty() == true ||
            body.flag("accepted") == true || body.flag("resolved") == true
    }

    private companion object {
        val connectionLocks = WeakHashMap<RemoteRpcChannel, Mutex>()
        val INTERACTIONS = setOf("approval/request", "user-questions/request")
        val APPROVAL_RESOLUTIONS = setOf("approval/resolved", "approval.resolved", "conversation.approval.resolved")
        val APPROVAL_SCOPE_FIELDS = listOf("agentId", "threadId", "sessionId", "conversationId")
    }
}
