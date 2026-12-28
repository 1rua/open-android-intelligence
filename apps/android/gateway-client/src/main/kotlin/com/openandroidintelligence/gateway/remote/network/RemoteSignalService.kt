package com.openandroidintelligence.gateway.remote.network

import android.content.Context
import android.util.Log
import com.openandroidintelligence.gateway.remote.crypto.*
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.protocol.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 一个角色独立拥有 Control WS；主动连接拥有自己的实例，避免依赖电脑全局工作区投影。
 * 只有双端协商并获得有效租约的 RTC 可独立保留。恢复信令不替换 Noise 或迁移请求。
 */
internal class RemoteSignalService(
    internal val context: Context,
    private val parentScope: CoroutineScope,
    internal val api: RemoteServerApi,
    internal val identityScope: RemoteIdentityScope,
    internal val credential: RemoteRoleCredential,
    internal val requireCurrent: () -> Unit,
    private val authorizePeer: suspend (String, RemoteRole) -> RemoteAuthorizedPeer,
    internal val hostHandler: RemoteRpcHostHandler? = null,
    internal val onAuthenticatedPeer: (AuthenticatedRemotePeer) -> Unit = {},
    internal val onPeerClosed: (RemoteRpcConnectionScope, String) -> Unit = { _, _ -> },
    private val onClosed: (String) -> Unit = {},
    private val onHeartbeat: () -> Unit = {},
    internal val iceServers: suspend (String) -> List<RemoteIceServer> = { id -> api.iceServers(credential.tokens.accessToken, id) },
    internal val rtcPeerFactory: ((RemoteConnectionBinding, Long, List<RemoteIceServer>, Boolean, (String, JsonValue.JObject) -> Unit) -> RemoteRtcPeerSession)? = null,
) {
    private val lifetime = SupervisorJob(parentScope.coroutineContext[Job])
    internal val worker = CoroutineScope(parentScope.coroutineContext + lifetime)
    internal val prefetchNetwork = worker.coroutineContext[RemotePrefetchRoute]?.network
    internal val trace = RemoteSignalTrace(identityScope.role, prefetchNetwork != null)
    val controlEpoch: Long get() = trace.epoch
    internal val tunnels = ConcurrentHashMap<String, RemoteSignalTunnel>()
    @Volatile private var target: RemoteAuthorizedPeer? = null
    @Volatile internal var clientResult = CompletableDeferred<RemoteRpcChannel>()
    private val clientSelection = Mutex()
    internal val hostPublication = Mutex()
    internal val clientPublication = Any()
    private val transportCreation = Any()
    @Volatile internal var transportCreationStopped = false
    @Volatile var closeCode: String? = null
        private set
    internal val closed: Boolean get() = closeCode != null
    private val cleanupDone = CompletableDeferred<Unit>()
    private var heartbeatObserved = false
    internal val control: RemoteControlLink = RemoteControlLink(
        worker, identityScope.role, credential, trace, prefetchNetwork == null,
        ::openControl, requireCurrent, ::frame, ::handleControlFrame, onHeartbeat, ::observeHeartbeat,
        ::retainAuthorizedTunnels, { tunnels.values.mapNotNull { it.recoveryTicket() } }, ::restoreLeases, ::fail,
    )
    internal val limits get() = control.limits
    internal val negotiated get() = control.negotiated
    private val ready = control.firstReady
    suspend fun startHost() { check(identityScope.role == RemoteRole.HOST); startControl() }
    suspend fun startClient() { check(identityScope.role == RemoteRole.CLIENT); startControl() }
    private suspend fun startControl() {
        control.start()
        if (withTimeoutOrNull(15_000) { ready.await() } == null) throw RemoteRpcException("HELLO_TIMEOUT")
    }
    val connected: Boolean get() = ready.isCompleted && !ready.isCancelled && !closed
    val controlReady get() = control.ready
    val controlAttempt get() = control.number
    /** 连接仍存在时，返回该隧道的实测路由流。 */
    internal fun activeTransport(connectionId: String): StateFlow<RemoteTransportType?>? = tunnels[connectionId]?.activeTransport
    internal fun negotiatedTransports() = transportPreference.filter { "transport.$it" in negotiated }
    fun cancelPendingSelection() {
        if (target != null && !clientResult.isCompleted) close()
    }
    suspend fun connect(peer: RemoteAuthorizedPeer, beforeRequest: (suspend () -> Unit)? = null): RemoteRpcChannel = clientSelection.withLock {
        check(identityScope.role == RemoteRole.CLIENT && peer.role == RemoteRole.HOST)
        if (controlAttempt == 0L && !closed) control.start()
        withTimeout(15_000) { ready.await() }
        if (!controlReady) throw RemoteRpcException("TRANSPORT_CLOSED", RemoteDeliveryOutcome.NOT_SENT)
        beforeRequest?.invoke()
        currentCoroutineContext().ensureActive()
        requireCurrent()
        tunnelSnapshot().forEach { it.fail("CONNECTION_REPLACED", source = TunnelEnd.SELECTION) }
        val result = synchronized(clientPublication) {
            if (closed) throw RemoteRpcException("CLIENT_CLOSED")
            target = peer
            CompletableDeferred<RemoteRpcChannel>().also { clientResult = it }
        }
        try {
            sendControl("connect.request", obj("hostDeviceId" to peer.device.deviceId, "preferredTransports" to negotiatedTransports()))
            withTimeout(60_000) { result.await() }
        }
        finally {
            // accepted 不含 Host 身份；取消未完成选择后必须换控制连接，拒绝迟到回包借用新目标。
            if (!result.isCompleted) close()
        }
    }
    private fun openControl(attempt: Long, failed: (String) -> Unit) = createTransport {
        RemoteSocket(api.http, websocketUrl(api.origin), controlEpoch = trace.epoch, attempt = attempt, onFailure = failed,
            pendingClientSelection = ::selectingClient,
            endTunnel = { id, code -> tunnels[id]?.takeIf { controlAttempt == attempt }?.fail(code, source = TunnelEnd.REMOTE_ERROR) != null })
    }
    /** 隧道会自行并发退出，不能先按集合大小判定单元素再直接取首项。 */
    private fun tunnelSnapshot(): List<RemoteSignalTunnel> = buildList {
        tunnels.values.forEach { add(it) }
    }

    private fun retainAuthorizedTunnels(reason: String): Boolean {
        val snapshot = synchronized(clientPublication) { tunnelSnapshot() }
        val retained = snapshot.filter { it.recoveryTicket() != null }
        if (retained.isEmpty()) return false
        snapshot.filterNot { it in retained }.forEach { it.fail(reason, source = TunnelEnd.CONTROL) }
        retained.forEach { trace.lease(it.connectionScope, controlAttempt, "WAITING") }
        return true
    }
    private fun restoreLeases(attempt: Long) {
        tunnels.values.forEach { it.lease.renew(attempt) }
        onHeartbeat()
    }
    private suspend fun handleControlFrame(frame: RemoteControlFrame, attempt: Long) {
        requireCurrent()
        dispatchControlFrame(frame, identityScope.role, { handle(it, attempt) }) { id, code -> if (control.owns(attempt)) tunnels[id]?.fail(code) }
    }
    private suspend fun handle(frame: RemoteControlFrame, attempt: Long) {
        val payload = frame.payload
        when (frame.type) {
            "connection.lease.ack" -> tunnels[payload.requiredText("connectionId")]?.lease?.acknowledge(payload, attempt)
            "connection.lease.close" -> tunnels[payload.requiredText("connectionId")]?.fail("AUTH_INVALID", source = TunnelEnd.REMOTE_ERROR)
            "connect.accepted" -> handleConnectAccepted(payload, attempt)
            "connect.incoming" -> handleConnectIncoming(payload, attempt)
            "connect.rejected", "error" -> handleConnectionError(frame)
            else -> handleTunnelControl(frame)
        }
    }
    private fun handleConnectAccepted(payload: JsonValue.JObject, attempt: Long) {
        if (identityScope.role != RemoteRole.CLIENT || !ready.isCompleted) throw RemoteRpcException("INVALID_MESSAGE")
        val peer = target ?: throw RemoteRpcException("CONNECTION_BINDING_MISMATCH")
        val tunnel = newTunnel(payload.requiredText("connectionId"), peer, payload, attempt)
        launchTunnelControl(tunnel, "CONNECTION_FAILED") {
            selectClientTransport()
            sendHandshake()
        }
    }
    private suspend fun handleConnectIncoming(payload: JsonValue.JObject, attempt: Long) {
        if (identityScope.role != RemoteRole.HOST || hostHandler == null) throw RemoteRpcException("METHOD_NOT_ALLOWED")
        acceptHostCandidate(payload, authorizePeer, { type, data -> control.send(frame(type, data), attempt) }) {
            id, peer -> newTunnel(id, peer, payload, attempt)
        }
    }
    private fun selectingClient() = identityScope.role == RemoteRole.CLIENT && !clientResult.isCompleted
    private fun handleConnectionError(frame: RemoteControlFrame) {
        val payload = frame.payload
        val code = payload.optionalText("code") ?: "CONNECTION_FAILED"
        val connectionId = payload.optionalText("connectionId")
        if (connectionId != null) {
            val tunnel = tunnels[connectionId]
            if (tunnel != null) tunnel.fail(code, source = TunnelEnd.REMOTE_ERROR)
            else if (selectingClient() && frame.type == "connect.rejected") clientResult.completeExceptionally(RemoteRpcException(code))
            return
        }
        if (!selectingClient() || code !in setOf("HOST_OFFLINE", "MEMBERSHIP_REQUIRED", "CAPABILITY_NOT_SUPPORTED")) {
            throw RemoteRpcException(code)
        }
        clientResult.completeExceptionally(RemoteRpcException(code))
    }
    private fun handleTunnelControl(frame: RemoteControlFrame) {
        val payload = frame.payload
        when (frame.type) {
            "secure.handshake" -> launchTunnelControl(requireTunnel(payload), "SECURE_CHANNEL_FAILED") { receiveHandshake(frame) }
            "transport.selected" -> {
                val tunnel = requireTunnel(payload)
                if (identityScope.role == RemoteRole.HOST) launchTunnelControl(tunnel, "CONNECTION_FAILED") {
                    selectHostTransport(payload.requiredText("transport"))
                }
            }
            "signal.offer", "signal.answer", "signal.ice" -> {
                val tunnel = requireTunnel(payload)
                worker.launch { tunnel.signal(frame.type, payload) }
            }
            "relay" -> requireTunnel(payload).receiveRelay(payload)
            else -> throw RemoteRpcException("INVALID_MESSAGE")
        }
    }
    private fun launchTunnelControl(tunnel: RemoteSignalTunnel, code: String, action: suspend RemoteSignalTunnel.() -> Unit) {
        worker.launch {
            runSignalOperation(onFailure = { failure ->
                logRtcFailure(code, failure)
                tunnel.fail(code)
            }) { tunnel.action() }
        }
    }
    private fun observeHeartbeat(ping: Boolean) {
        trace.inbound(ping)
        if (identityScope.role == RemoteRole.HOST && !heartbeatObserved && connected) {
            heartbeatObserved = true
            android.util.Log.d("OAI-Remote", "HEARTBEAT_OBSERVED")
        }
    }
    private fun requireTunnel(payload: JsonValue.JObject): RemoteSignalTunnel {
        if (payload.requiredText("targetDeviceId") != credential.identity.deviceId.value) throw RemoteRpcException("CONNECTION_BINDING_MISMATCH")
        return tunnels[payload.requiredText("connectionId")] ?: throw RemoteRpcException("CONNECTION_BINDING_MISMATCH")
    }
    private fun newTunnel(id: String, peer: RemoteAuthorizedPeer, assignment: JsonValue.JObject, attempt: Long): RemoteSignalTunnel {
        requireCurrent()
        return synchronized(clientPublication) {
            closeCode?.let { throw RemoteRpcException(it) }
            if (!control.owns(attempt)) throw RemoteRpcException("TRANSPORT_CLOSED")
            if (id in tunnels.keys) throw RemoteRpcException("CONNECTION_REPLACED")
            val selectionResult = if (identityScope.role == RemoteRole.CLIENT) clientResult else null
            if (selectionResult == null) {
                val pending = tunnels.values.count { it.pending && it.binding.clientDeviceId == peer.device.deviceId }
                if (pending >= MAX_HOST_CANDIDATES_PER_CLIENT || tunnels.size >= MAX_HOST_LINKS) throw RemoteRpcException("RATE_LIMITED")
            }
            createTransport { RemoteSignalTunnel(this, id, peer, assignment, selectionResult).also { tunnels[id] = it } }
        }
    }
    internal fun sendControl(type: String, payload: JsonValue.JObject) = control.send(frame(type, payload))
    private fun frame(type: String, payload: JsonValue.JObject) = RemoteControlCodec.create(type, payload, UUID.randomUUID().toString(), System.currentTimeMillis())
    fun close() = fail("CLIENT_CLOSED")
    /** 换代时先封住传输创建入口；关闭原因仍沿用 WebSocket 最先确认的终态。 */
    fun stopTransportCreation() {
        synchronized(transportCreation) { transportCreationStopped = true }
    }
    internal inline fun <T> createTransport(create: () -> T): T = synchronized(transportCreation) {
        if (transportCreationStopped) throw RemoteRpcException("CLIENT_CLOSED")
        create()
    }
    suspend fun closeAndAwaitCleanup() {
        // 如果关闭已由收包线程发起，仍须等它完成旧 WS 和隧道的清理。
        try { close() } finally { cleanupDone.await() }
    }
    fun credentialRejected(code: String) = fail(code)
    private fun fail(reason: String) {
        val code = synchronized(clientPublication) {
            if (closed) return
            val firstReason = control.stop(reason)
            closeCode = firstReason
            ready.completeExceptionally(RemoteRpcException(firstReason))
            clientResult.completeExceptionally(RemoteRpcException(firstReason))
            firstReason
        }
        try {
            val closing = tunnelSnapshot()
            trace.closed(code, closing.size)
            tunnels.clear()
            closeRemoteConnectionResources(
                *closing.map { tunnel -> { tunnel.fail(code, source = TunnelEnd.CONTROL) } }.toTypedArray(),
                { control.close() }, { lifetime.cancel() }, { onClosed(code) },
            )
        } finally {
            cleanupDone.complete(Unit)
        }
    }
    companion object {
        private fun websocketUrl(origin: String) = origin.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/ws/v1/connect"
    }
}
