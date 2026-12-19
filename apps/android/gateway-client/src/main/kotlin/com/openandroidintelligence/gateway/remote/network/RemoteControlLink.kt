package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlFrame
import com.openandroidintelligence.gateway.remote.protocol.RemoteFrameLimits
import com.openandroidintelligence.gateway.remote.protocol.RemoteProtocol
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.longValue
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/** 一个角色的物理控制连接。每次恢复独占自己的收包循环和心跳，清理旧回调时不触碰新句柄。 */
internal class RemoteControlLink(
    private val scope: CoroutineScope,
    private val role: RemoteRole,
    private val credential: RemoteRoleCredential,
    private val trace: RemoteSignalTrace,
    enableResume: Boolean,
    private val open: (Long, (String) -> Unit) -> RemoteSocket,
    private val requireCurrent: () -> Unit,
    private val sendFrame: (String, JsonValue.JObject) -> RemoteControlFrame,
    private val handle: suspend (RemoteControlFrame, Long) -> Unit,
    private val onHeartbeat: () -> Unit,
    private val onInbound: (Boolean) -> Unit,
    private val retain: (String) -> Boolean,
    private val tickets: () -> List<String>,
    private val restored: (Long) -> Unit,
    private val terminate: (String) -> Unit,
) {
    private val lock = Any()
    private val offered = buildSet {
        addAll(transportPreference.map { "transport.$it" })
        add("transport.relay.attach")
        if (enableResume) add(RTC_RESUME)
    }
    val firstReady = CompletableDeferred<Unit>()
    @Volatile private var current: Attempt? = null
    @Volatile private var stopped = false
    @Volatile var number = 0L
        private set
    @Volatile var negotiated = emptySet<String>()
        private set
    @Volatile var limits = RemoteFrameLimits()
        private set
    val ready get() = current?.authenticated == true && !stopped

    private inner class Attempt(val id: Long) {
        @Volatile var authenticated = false
        lateinit var socket: RemoteSocket
        var reader: Job? = null
        var beats: Job? = null
        var watchdog: Job? = null
        val heartbeat = RemoteSignalHeartbeat(trace, { socket.lastArrivalMs }, { current === this && ready },
            { nonce -> socket.send(sendFrame("ping", obj("nonce" to nonce))) },
            { if (current === this) onHeartbeat() }, { code -> failed(this, code) })

        fun close() {
            reader?.cancel()
            watchdog?.cancel()
            beats?.cancel()
            socket.close()
        }
    }

    fun start() {
        requireCurrent()
        val target = synchronized(lock) {
            if (stopped || current != null) throw RemoteRpcException("CLIENT_CLOSED")
            val next = Attempt(++number)
            next.socket = open(next.id) { code -> failed(next, code) }
            current = next
            next
        }
        if (target.id > 1) target.watchdog = scope.launch {
            delay(15_000)
            if (!target.authenticated) failed(target, "HELLO_TIMEOUT")
        }
        target.reader = scope.launch { read(target) }
    }

    private suspend fun read(target: Attempt) {
        try {
            runSignalOperation({ error ->
                val code = (error as? RemoteRpcException)?.code ?: "INVALID_MESSAGE"
                failed(target, code)
            }) {
                target.socket.awaitOpen()
                requireCurrent()
                if (current !== target) return@runSignalOperation
                target.socket.send(sendFrame("hello", hello(target.id)))
                for (frame in target.socket.frames) {
                    if (current !== target) break
                    receive(target, frame)
                }
            }
        } catch (cancelled: CancellationException) {
            if (current === target) terminate("CLIENT_CLOSED")
            throw cancelled
        }
    }

    private fun hello(id: Long): JsonValue.JObject {
        val extra = mutableListOf<Pair<String, Any?>>()
        if (role == RemoteRole.HOST) {
            extra += "harnessVersion" to RemoteProtocol.HARNESS_COMPATIBILITY_VERSION
            if (id > 1) extra += "recoveryTickets" to tickets().take(64)
        }
        return obj("role" to role.wireValue, "deviceId" to credential.identity.deviceId.value,
            "accessToken" to credential.tokens.accessToken, "protocols" to listOf(1), "capabilities" to offered.toList(),
            "clientVersion" to RemoteProtocol.REMOTE_COMPATIBILITY_VERSION, *extra.toTypedArray())
    }

    private suspend fun receive(target: Attempt, frame: RemoteControlFrame) {
        requireCurrent()
        target.heartbeat.frameProcessed()
        if (frame.type == "hello.ack") return authenticated(target, frame.payload)
        if (!target.authenticated && frame.type != "error") throw RemoteRpcException("INVALID_MESSAGE")
        when (frame.type) {
            "ping" -> {
                target.socket.send(sendFrame("pong", frame.payload))
                onInbound(true)
            }
            "pong" -> {
                target.heartbeat.pong(frame.payload.requiredText("nonce"))
                onInbound(false)
            }
            else -> handle(frame, target.id)
        }
    }

    private fun authenticated(target: Attempt, payload: JsonValue.JObject) {
        val capabilities = readSignalCapabilities(payload, offered)
        val interval = payload.longValue("heartbeatIntervalMs")
        synchronized(lock) {
            if (current !== target) return
            if (target.authenticated) throw RemoteRpcException("INVALID_MESSAGE")
            if (target.id > 1 && RTC_RESUME !in capabilities) throw RemoteRpcException("UNSUPPORTED_VERSION")
            negotiated = capabilities
            limits = RemoteFrameLimits(payload.longValue("maxControlFrameBytes").toInt(), payload.longValue("maxRelayFrameBytes").toInt())
            target.socket.limits = limits
            target.authenticated = true
        }
        target.watchdog?.cancel()
        trace.ready(interval, capabilities, target.id)
        if (target.id > 1) restored(target.id) else firstReady.complete(Unit)
        target.beats = scope.launch(start = CoroutineStart.UNDISPATCHED) { target.heartbeat.run(interval) }
    }

    fun activeSocket() = current?.takeIf { it.authenticated && !stopped }?.socket

    fun owns(attempt: Long) = current?.let { it.id == attempt && it.authenticated && !stopped } == true

    fun send(frame: RemoteControlFrame, attempt: Long? = null) {
        requireCurrent()
        val target = current?.takeIf { it.authenticated && (attempt == null || it.id == attempt) && !stopped }
            ?: throw RemoteRpcException("TRANSPORT_CLOSED")
        target.socket.send(frame)
    }

    private fun failed(target: Attempt, reason: String) {
        val recoverable = synchronized(lock) {
            if (current !== target || stopped) return
            val canRecover = target.socket.canRecover(reason)
            if (canRecover) current = null else stopped = true
            canRecover
        }
        if (!recoverable) return terminate(reason)
        target.close()
        if (!retain(reason)) return terminate(reason)
        scope.launch {
            delay(Random.nextLong(1, 15_001))
            if (!isActive || stopped) return@launch
            if (tickets().isEmpty()) return@launch terminate("TRANSPORT_CLOSED")
            runSignalOperation({ terminate((it as? RemoteRpcException)?.code ?: "TRANSPORT_CLOSED") }) { start() }
        }
    }

    fun stop(code: String): String = synchronized(lock) {
        stopped = true
        current?.socket?.claimCloseReason(code) ?: code
    }

    fun close() {
        synchronized(lock) { current.also { current = null } }?.close()
    }
}
