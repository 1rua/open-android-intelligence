package com.openandroidintelligence.gateway.remote.network

import android.os.SystemClock
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlCodec
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlFrame
import com.openandroidintelligence.gateway.remote.protocol.RemoteFrameLimits
import com.openandroidintelligence.gateway.remote.protocol.RemoteProtocolException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.remote.runtime.optionalText
import com.openandroidintelligence.gateway.remote.runtime.remoteTerminalControlCodes
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import okhttp3.*
import okio.ByteString

/** WebSocket 回调校验线格式后入队，业务状态由单个协程顺序处理。 */
internal class RemoteSocket(
    http: OkHttpClient,
    url: String,
    private val relayData: Boolean = false,
    private val controlEpoch: Long = 0L,
    private val generation: Long = 0L,
    private val attempt: Long = 0L,
    private val pendingClientSelection: () -> Boolean = { false },
    private val endTunnel: (String, String) -> Boolean = { _, _ -> false },
    private val onFailure: (String) -> Unit,
) {
    val frames = RemoteSocketFrames(::recordReceiveDelay)
    private val opened = CompletableDeferred<Unit>()
    private val terminal = AtomicReference<String?>(null)
    @Volatile private var transient = false
    fun canRecover(reason: String) = synchronized(terminal) {
        if (terminal.get() == null) reason == "HEARTBEAT_TIMEOUT" || reason == "HELLO_TIMEOUT"
        else transient && terminal.get() == reason
    }
    private val terminalSendLogged = AtomicBoolean()
    private val lastReceiveDelayLoggedMs = AtomicLong(Long.MIN_VALUE)
    @Volatile private var latestArrivalMs = 0L
    val lastArrivalMs: Long get() = latestArrivalMs
    @Volatile var limits = RemoteFrameLimits()
    private val route = RemoteSocketRoute(http.socketFactory)
    internal fun localAddress() = route.localAddress()
    private val socket = http.newBuilder().socketFactory(route).build().newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { if (terminal.get() != null) webSocket.cancel() else opened.complete(Unit) }
        override fun onMessage(webSocket: WebSocket, text: String) {
            receiveText(webSocket, text)
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            latestArrivalMs = SystemClock.elapsedRealtime()
            failInvalid(webSocket, "UNEXPECTED_BINARY")
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            fail("TRANSPORT_CLOSED", webSocket::cancel) {
                transient = t is IOException && t !is SSLException && t !is ProtocolException && response?.code !in setOf(401, 403)
                val fields = response?.let { mapOf("httpStatus" to it.code) }.orEmpty()
                connectionEvent("WS_FAILURE", webSocketFailureKind(t), "failed", fields)
            }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            // 先公布服务端的原因。确认关闭后并发心跳可能立即发送失败，必须沿用同一终态。
            onPeerClose(code, reason) { webSocket.close(code, null) }
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            onPeerClose(code, reason, webSocket::cancel)
        }
    })
    suspend fun awaitOpen() = opened.await()

    fun send(frame: RemoteControlFrame) {
        terminal.get()?.let { code ->
            if (terminalSendLogged.compareAndSet(false, true)) {
                connectionEvent("WS_SEND_REJECTED", "SOCKET_TERMINAL", "rejected")
            }
            throw RemoteRpcException(code)
        }
        val bytes = if (relayData) RemoteControlCodec.encodeRelayData(frame, limits) else RemoteControlCodec.encode(frame, limits)
        if (!socket.send(bytes.toString(Charsets.UTF_8))) {
            fail("TRANSPORT_CLOSED", socket::cancel) {
                connectionEvent("WS_SEND_REJECTED", "SOCKET_REFUSED", "rejected")
            }
            throw RemoteRpcException(requireNotNull(terminal.get()))
        }
    }

    private fun receiveText(webSocket: WebSocket, text: String) {
        val arrivalMs = SystemClock.elapsedRealtime()
        latestArrivalMs = arrivalMs
        val frame = try {
            val bytes = text.encodeToByteArray()
            if (relayData) RemoteControlCodec.decodeRelayData(bytes, limits) else RemoteControlCodec.decode(bytes, limits)
        } catch (failure: RemoteProtocolException) {
            val reason = if (failure.code == "FRAME_TOO_LARGE") "FRAME_TOO_LARGE" else "INVALID_MESSAGE"
            failInvalid(webSocket, reason)
            return
        }
        if (terminal.get() != null) return
        if (!relayData && applyTerminalFrame(frame, webSocket)) return
        val offered = frames.trySend(frame, arrivalMs)
        if (!offered.isSuccess) {
            val reason = if (offered.isClosed) "QUEUE_CLOSED" else "QUEUE_FULL"
            fail("TRANSPORT_CLOSED", webSocket::cancel) {
                connectionEvent("WS_RECEIVE_QUEUE", reason, "closed", mapOf("capacity" to RemoteSocketFrames.CAPACITY))
            }
        }
    }

    /** 已收撤权先于同一连接后续的 EOF 生效，不依赖正在等待目录授权的控制协程。 */
    private fun applyTerminalFrame(frame: RemoteControlFrame, webSocket: WebSocket): Boolean {
        val code = when (frame.type) {
            "connection.lease.close" -> "AUTH_INVALID"
            "error" -> frame.payload.optionalText("code")?.takeIf { it in remoteTerminalControlCodes } ?: return false
            else -> return false
        }
        val id = frame.payload.optionalText("connectionId")
        if (id != null) return revokeTunnel(id, code)
        // 选站期间的成员资格拒绝属于当前选择。其余角色终态与常规控制帧处理共用同一清单。
        if (code == "MEMBERSHIP_REQUIRED" && pendingClientSelection()) return false
        fail(code, webSocket::cancel) { connectionEvent("WS_ROLE_CLOSED", code, "closed") }
        return true
    }

    /** 此处是共享 WS 的同步回调。单个候选已撤权，不能让它的注销异常终止其他隧道。 */
    private fun revokeTunnel(id: String, code: String): Boolean {
        try {
            return endTunnel(id, code)
        } catch (failure: IllegalStateException) {
            val result = when {
                failure is CancellationException -> "CANCELLED"
                failure is RemoteRpcException && failure.code == "CONNECTION_CLEANUP_FAILED" -> "FAILED"
                else -> throw failure
            }
            connectionEvent("WS_TUNNEL_CLEANUP", code, result)
        }
        return true
    }

    private fun failInvalid(webSocket: WebSocket, reason: String) {
        fail("INVALID_MESSAGE", webSocket::cancel) {
            connectionEvent("WS_FAILURE", reason, "failed")
        }
    }

    private fun recordReceiveDelay(arrivalMs: Long) {
        if (GatewayLog.sink == null) return
        val now = SystemClock.elapsedRealtime()
        val waitMs = now - arrivalMs
        if (waitMs < RECEIVE_DELAY_THRESHOLD_MS) return
        val previous = lastReceiveDelayLoggedMs.get()
        if (previous != Long.MIN_VALUE && now - previous < RECEIVE_DELAY_LOG_INTERVAL_MS) return
        if (lastReceiveDelayLoggedMs.compareAndSet(previous, now)) {
            connectionEvent("WS_RECEIVE_QUEUE", "CONSUMER_DELAY", "observed", mapOf("waitMs" to waitMs))
        }
    }

    /** 主动关闭与网络回调争用同一个原子终态，并沿用先确定的原因。 */
    fun claimCloseReason(code: String): String = synchronized(terminal) {
        terminal.compareAndSet(null, code)
        checkNotNull(terminal.get())
    }
    fun close() {
        val code = claimCloseReason("CLIENT_CLOSED")
        try {
            opened.completeExceptionally(RemoteRpcException(code))
            frames.close()
        } finally {
            socket.cancel()
        }
    }
    private fun onPeerClose(code: Int, reason: String, closeTransport: () -> Unit) {
        val closeReason = remoteSocketCloseCode(code, reason)
        fail(closeReason, closeTransport) {
            transient = retryableControlClose(code, reason)
            connectionEvent("WS_CLOSED", closeReason, "closed", mapOf("closeCode" to code))
        }
    }

    private fun connectionEvent(type: String, reason: String, result: String, fields: Map<String, Any?> = emptyMap()) {
        val channel = if (relayData) "relay" else "control"
        GatewayLog.connectionEvent(type, generation, reason, attempt, result = result,
            fields = fields + mapOf("channel" to channel, "controlEpoch" to controlEpoch))
    }

    private fun fail(code: String, closeTransport: () -> Unit, record: () -> Unit = {}) {
        synchronized(terminal) {
            if (!terminal.compareAndSet(null, code)) return
            // 仅将首次事件的序号分配与终态认领放在同一边界，通知和资源回收均在锁外。
            record()
        }
        val failure = RemoteRpcException(code)
        opened.completeExceptionally(failure)
        frames.close(failure)
        try { closeTransport() } finally { onFailure(code) }
    }

    private companion object {
        const val RECEIVE_DELAY_THRESHOLD_MS = 250L
        const val RECEIVE_DELAY_LOG_INTERVAL_MS = 5_000L
    }
}

/** 将网络异常归到固定类别，避免异常类型、消息和请求内容随日志输出。 */
private fun webSocketFailureKind(failure: Throwable): String = when (failure) {
    is UnknownHostException -> "DNS"
    is ConnectException -> "CONNECT"
    is SocketTimeoutException -> "TIMEOUT"
    is SSLException -> "TLS"
    is ProtocolException -> "PROTOCOL"
    is EOFException -> "EOF"
    is SocketException -> "SOCKET"
    is IOException -> "IO"
    else -> "OTHER"
}

/** 按独立 Relay 数据通道的线格式和大小限制编码。 */
internal fun RemoteFrameLimits.relayFrame(type: String, payload: JsonValue.JObject): RemoteControlFrame =
    RemoteControlCodec.decodeRelayData(
        Json.canonical(obj("v" to 1, "id" to UUID.randomUUID().toString(), "type" to type,
            "timestamp" to System.currentTimeMillis(), "payload" to payload)).encodeToByteArray(), this,
    )

/** 固定上游 close-semantics.ts 同时检查关闭码和原因，未知原因文本不进入日志。 */
internal fun remoteSocketCloseCode(code: Int, reason: String): String = when {
    code == 4003 -> "CONNECTION_REPLACED"
    code == 4004 -> "DEVICE_REVOKED"
    code == 4002 -> "AUTH_INVALID"
    code in setOf(4009, 4001, 1013) && reason.trim() == "server shutdown" -> "SERVER_SHUTDOWN"
    isHeartbeatTimeout(code, reason.trim()) -> "HEARTBEAT_TIMEOUT"
    code == 4001 -> com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode(reason.trim(), "TRANSPORT_CLOSED")
    else -> "TRANSPORT_CLOSED"
}

private fun isHeartbeatTimeout(code: Int, reason: String) =
    code == 4009 && reason == "heartbeat timeout" || code == 4001 && reason == "CONNECTION_FAILED"

/** 限于固定上游明确允许恢复的关闭原因，网关重定向不继承凭据。 */
internal fun retryableControlClose(code: Int, reason: String): Boolean {
    if (code == 1013 && reason.trim() == "rediscover gateway") return false
    if (code in setOf(1000, 1001, 1006, 1011, 1012, 1013)) return true
    return when (code) {
        4001 -> reason.trim() in setOf("server shutdown", "CONNECTION_FAILED")
        4009 -> reason.trim() in setOf("server shutdown", "heartbeat timeout")
        else -> false
    }
}
