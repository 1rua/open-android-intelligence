package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    private class Ready(val frame: JsonValue, val clientId: String, val approvalIdentity: Any)

    private val monitor = Any()
    private val connectionLock = synchronized(connectionLocks) { connectionLocks.getOrPut(channel, ::Mutex) }
    private val subscribers = mutableSetOf<Subscriber>()
    private val pending = mutableMapOf<String, Pending>()
    private var approvalIdentity = Any()
    private var ready: Ready? = null
    private var pump: Job? = null
    private var closingDelivery: Job? = null

    fun forSession(sessionId: String): Flow<RemoteFollowFrame> = flow {
        val subscriber = Subscriber(sessionId)
        val (reader, replay) = synchronized(monitor) {
            subscribers += subscriber
            val replay = ready?.let { current ->
                subscriber.approvalSource = approvalSource(subscriber, current)
                buildList {
                    add(RemoteFollowFrame(current.frame, sharedEventsStatus = RemoteSharedEventsStatus.Ready))
                    pending.values.filter { it.sessionId == sessionId }.forEach { request ->
                        request.replay?.let { add(RemoteFollowFrame(it, subscriber.approvalSource)) }
                    }
                }
            }.orEmpty()
            readerLocked() to replay
        }
        try {
            reader.start()
            for (frame in replay) emit(frame)
            for (frame in subscriber.frames) emit(frame)
        } finally {
            synchronized(monitor) {
                subscribers -= subscriber
                subscriber.approvalSource?.close()
                // 监听者已退出，取消缓冲区也会释放挂起的发送者。
                subscriber.frames.cancel()
            }
        }
    }

    /** 已打开的会话也可重开事件流。正文与控制流继续使用原订阅。 */
    fun restore() {
        val reader = synchronized(monitor) { if (subscribers.isEmpty()) null else readerLocked() }
        reader?.start()
    }

    private fun readerLocked(): Job {
        pump?.let { return it }
        val closing = closingDelivery
        return scope.launch(start = CoroutineStart.LAZY) {
            // 让旧关闭通知排在新客户端的就绪帧之前。
            closing?.join()
            collectFrames()
        }.also { pump = it }
    }

    suspend fun replyQuestion(sessionId: String, args: JsonValue.JObject, isCurrent: () -> Boolean): JsonValue =
        reply(sessionId, args, "user-questions/request", isCurrent)

    private fun approvalSource(subscriber: Subscriber, binding: Ready): RemoteApprovalSource =
        RemoteApprovalSource(binding.approvalIdentity) { eventId, allow ->
            reply(subscriber.sessionId, obj("clientId" to binding.clientId, "eventId" to eventId,
                "outcome" to obj("kind" to "result", "value" to if (allow) "allowed-once" else "rejected")),
                "approval/request") { subscriber in subscribers && ready === binding }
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
                if (!scope.isActive || !isCurrent() || ready?.clientId != args.text("clientId") ||
                    current?.sessionId != sessionId || current.event != event || current.replay == null
                ) throw RemoteRpcException("PERMISSION_NOT_PENDING", RemoteDeliveryOutcome.NOT_SENT)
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
            remoteOperation { connectionLock.withLock { frames().collect(::accept) } }.onFailure {
                GatewayLog.protocolEvidence("harness.events", mapOf("code" to "HARNESS_EVENTS_UNAVAILABLE"))
            }
        } finally {
            val notification = synchronized(monitor) {
                val deliveries = closeSourceLocked()
                scope.launch(start = CoroutineStart.LAZY) { deliver(deliveries) }.also {
                    closingDelivery = it
                    pump = null
                }
            }
            notification.start()
        }
    }

    private suspend fun accept(value: JsonValue) {
        val deliveries = synchronized(monitor) {
            when (value.text("type")) {
                "ready" -> {
                    onReady(value)
                }
                "waterfall" -> {
                    onInteraction(value) ?: return
                }
                "cancel" -> {
                    onCancellation(value) ?: return
                }
                "emit" -> {
                    val sessionId = value.array("args")?.firstOrNull()?.stringValue() ?: return
                    deliveriesFor(sessionId, value)
                }
                "remote-stream-closed" -> return
                else -> approvalResolution(value)
            }
        }
        deliver(deliveries)
    }

    private fun onReady(value: JsonValue): List<Pair<Subscriber, RemoteFollowFrame>> {
        val id = value.text("clientId")?.takeIf(String::isNotBlank)
            ?: throw RemoteSessionException("HARNESS_EVENTS_UNAVAILABLE")
        if (ready?.clientId != id) {
            // 新开流会换答复客户端，Host 重放的待处理事件仍使用原 eventId。
            // 若在同一条流内直接替换身份，则不复用旧答复权限。
            if (ready != null) approvalIdentity = Any()
            val binding = Ready(value, id, approvalIdentity)
            ready = binding
            pending.clear()
            subscribers.forEach {
                it.approvalSource?.close()
                it.approvalSource = approvalSource(it, binding)
            }
        }
        return subscribers.map { it to RemoteFollowFrame(value, sharedEventsStatus = RemoteSharedEventsStatus.Ready) }
    }

    private fun onInteraction(value: JsonValue): List<Pair<Subscriber, RemoteFollowFrame>>? {
        val event = value.text("event") ?: return null
        if (ready == null || event !in INTERACTIONS) return null
        val id = value.text("eventId")?.takeIf(String::isNotBlank) ?: return null
        val sessionId = value.text("agentId")?.takeIf(String::isNotBlank) ?: return null
        if (id in pending) return null
        pending[id] = Pending(sessionId, event, value)
        return deliveriesFor(sessionId, value)
    }

    private fun onCancellation(value: JsonValue): List<Pair<Subscriber, RemoteFollowFrame>>? {
        val id = value.text("eventId") ?: return null
        val request = pending[id] ?: return null
        if (value.at("agentId") != null && value.text("agentId") != request.sessionId) return null
        pending.remove(id)
        return deliveriesFor(request.sessionId, value)
    }

    private suspend fun deliver(deliveries: List<Pair<Subscriber, RemoteFollowFrame>>) {
        for ((subscriber, frame) in deliveries) {
            runCatching { subscriber.frames.send(frame) }.onFailure { failure ->
                if (failure !is CancellationException) throw failure
                // 单个监听退出时继续分发，仓储关闭则停止。
                currentCoroutineContext().ensureActive()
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
        if (!matchesResolution(body, request)) return emptyList()
        request.replay = null
        return deliveriesFor(request.sessionId, value)
    }

    private fun matchesResolution(body: JsonValue, request: Pending): Boolean {
        if (APPROVAL_SCOPE_FIELDS.any { body.at(it) != null && body.text(it) != request.sessionId }) return false
        return approvalOutcome(body.text("outcome") ?: body.text("decision")) != null
    }

    private fun closeSourceLocked(): List<Pair<Subscriber, RemoteFollowFrame>> {
        ready = null
        pending.clear()
        val failure = ConversationFailure(ConversationFailureOrigin.UNKNOWN, "HARNESS_EVENTS_UNAVAILABLE")
        val lost = RemoteFollowFrame(obj("type" to "remote-stream-closed"), sharedEventsStatus = RemoteSharedEventsStatus.Failed(failure))
        // 作废旧答复权限。状态通知由分发协程排队，缓冲区已满也能继续收正文。
        return subscribers.map { subscriber ->
            subscriber.approvalSource?.close()
            subscriber.approvalSource = null
            subscriber to lost
        }
    }

    private fun acknowledged(response: JsonValue): Boolean {
        var value = response
        repeat(2) {
            if (rejected(value)) return false
            if (value.flag("ok") == true && value.at("data") == null) {
                val wrapper = value as? JsonValue.JObject
                value = value.at("value") ?: if (wrapper?.fields?.size == 1) JsonValue.JNull else value
            }
        }
        if (rejected(value)) return false
        return isReceipt(value.at("data") ?: value)
    }

    private fun rejected(value: JsonValue) = value.at("error")?.let { it != JsonValue.JNull } == true ||
        value.flag("ok") == false || value.flag("success") == false

    private fun isReceipt(body: JsonValue): Boolean {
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
