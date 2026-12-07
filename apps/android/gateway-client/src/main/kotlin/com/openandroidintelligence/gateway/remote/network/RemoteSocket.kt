package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlFrame
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlCodec
import com.openandroidintelligence.gateway.remote.protocol.RemoteFrameLimits
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import okio.ByteString

/** WebSocket 回调只投递复制后的帧；解析和状态变更由单个协程顺序消费。 */
internal class RemoteSocket(
    http: OkHttpClient,
    url: String,
    private val relayData: Boolean = false,
    private val onFailure: (String) -> Unit,
) {
    val frames = Channel<RemoteControlFrame>(128)
    private val opened = CompletableDeferred<Unit>()
    private val terminal = AtomicReference<String?>(null)
    @Volatile var limits = RemoteFrameLimits()
    private val socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { if (terminal.get() != null) webSocket.cancel() else opened.complete(Unit) }
        override fun onMessage(webSocket: WebSocket, text: String) {
            try {
                val bytes = text.encodeToByteArray()
                val frame = if (relayData) RemoteControlCodec.decodeRelayData(bytes, limits) else RemoteControlCodec.decode(bytes, limits)
                if (terminal.get() == null && !frames.trySend(frame).isSuccess) fail("TRANSPORT_CLOSED", webSocket::cancel)
            } catch (_: Exception) { fail("INVALID_MESSAGE", webSocket::cancel) }
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) { fail("INVALID_MESSAGE", webSocket::cancel) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { fail("TRANSPORT_CLOSED", webSocket::cancel) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            // 先公布服务端的原因。确认关闭后并发心跳可能立即发送失败，必须沿用同一终态。
            fail(remoteSocketCloseCode(code, reason)) { webSocket.close(code, null) }
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { fail(remoteSocketCloseCode(code, reason), webSocket::cancel) }
    })
    suspend fun awaitOpen() = opened.await()
    fun send(frame: RemoteControlFrame) {
        terminal.get()?.let { throw RemoteRpcException(it) }
        val bytes = if (relayData) RemoteControlCodec.encodeRelayData(frame, limits) else RemoteControlCodec.encode(frame, limits)
        if (!socket.send(bytes.toString(Charsets.UTF_8))) {
            fail("TRANSPORT_CLOSED", socket::cancel)
            throw RemoteRpcException(requireNotNull(terminal.get()))
        }
    }
    /** 主动关闭与网络回调争用同一个原子终态，并沿用先确定的原因。 */
    fun claimCloseReason(code: String): String {
        terminal.compareAndSet(null, code)
        return checkNotNull(terminal.get())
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
    private fun fail(code: String, closeTransport: () -> Unit) {
        if (!terminal.compareAndSet(null, code)) return
        val failure = RemoteRpcException(code)
        opened.completeExceptionally(failure)
        frames.close(failure)
        try { closeTransport() } finally { onFailure(code) }
    }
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
    code == 4009 && reason.trim() == "heartbeat timeout" || code == 4001 && reason.trim() == "CONNECTION_FAILED" -> "HEARTBEAT_TIMEOUT"
    code == 4001 -> com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode(reason.trim(), "TRANSPORT_CLOSED")
    else -> "TRANSPORT_CLOSED"
}
