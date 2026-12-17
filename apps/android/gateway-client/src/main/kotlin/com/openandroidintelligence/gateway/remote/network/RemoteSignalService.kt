package com.openandroidintelligence.gateway.remote.network

import android.content.Context
import android.util.Log
import com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode
import com.openandroidintelligence.gateway.remote.crypto.*
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.protocol.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelTransport
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
/**
 * 一个角色独立拥有 Control WS；主动连接拥有自己的实例，避免依赖电脑全局工作区投影。
 * 只有双端协商并获得有效租约的 RTC 可独立保留。恢复信令不替换 Noise 或迁移请求。
 */
internal class RemoteSignalService(
    private val context: Context,
    private val parentScope: CoroutineScope,
    private val api: RemoteServerApi,
    private val identityScope: RemoteIdentityScope,
    private val credential: RemoteRoleCredential,
    private val requireCurrent: () -> Unit,
    private val authorizePeer: suspend (String, RemoteRole) -> RemoteAuthorizedPeer,
    private val hostHandler: RemoteRpcHostHandler? = null,
    private val onAuthenticatedPeer: (AuthenticatedRemotePeer) -> Unit = {},
    private val onPeerClosed: (RemoteRpcConnectionScope, String) -> Unit = { _, _ -> },
    private val onClosed: (String) -> Unit = {},
    private val onHeartbeat: () -> Unit = {},
    private val iceServers: suspend (String) -> List<RemoteIceServer> = { id -> api.iceServers(credential.tokens.accessToken, id) },
    push: Boolean = false,
    private val rtcPeerFactory: ((RemoteConnectionBinding, Long, List<RemoteIceServer>, Boolean, (String, JsonValue.JObject) -> Unit) -> RemoteRtcPeerSession)? = null,
) {
    private val lifetime = SupervisorJob(parentScope.coroutineContext[Job])
    private val worker = CoroutineScope(parentScope.coroutineContext + lifetime)
    private val prefetchNetwork = worker.coroutineContext[RemotePrefetchRoute]?.network
    private val trace = RemoteSignalTrace(identityScope.role, push, prefetchNetwork != null)
    val controlEpoch: Long get() = trace.epoch
    private val tunnels = ConcurrentHashMap<String, Tunnel>()
    @Volatile private var target: RemoteAuthorizedPeer? = null
    @Volatile private var clientResult = CompletableDeferred<RemoteRpcChannel>()
    private val clientSelection = Mutex()
    private val hostPublication = Mutex()
    private val clientPublication = Any()
    private val transportCreation = Any()
    @Volatile private var transportCreationStopped = false
    @Volatile var closeCode: String? = null
        private set
    private val closed: Boolean get() = closeCode != null
    private val cleanupDone = CompletableDeferred<Unit>()
    private var heartbeatObserved = false
    private val control: RemoteControlLink = RemoteControlLink(
        worker, identityScope.role, credential, trace, !push && prefetchNetwork == null,
        ::openControl, requireCurrent, ::frame, ::handleControlFrame, onHeartbeat, ::observeHeartbeat,
        ::retainAuthorizedTunnels, { tunnels.values.mapNotNull { it.recoveryTicket() } }, ::restoreLeases, ::fail,
    )
    private val limits get() = control.limits
    private val negotiated get() = control.negotiated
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
    private fun negotiatedTransports() = transportPreference.filter { "transport.$it" in negotiated }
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
        tunnels.values.toList().forEach { it.fail("CONNECTION_REPLACED", source = TunnelEnd.SELECTION) }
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
    private fun retainAuthorizedTunnels(reason: String): Boolean {
        val snapshot = synchronized(clientPublication) { tunnels.values.toList() }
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
    private fun launchTunnelControl(tunnel: Tunnel, code: String, action: suspend Tunnel.() -> Unit) {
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
            android.util.Log.d(RemoteHostControl.TAG, "HEARTBEAT_OBSERVED")
        }
    }
    private fun requireTunnel(payload: JsonValue.JObject): Tunnel {
        if (payload.requiredText("targetDeviceId") != credential.identity.deviceId.value) throw RemoteRpcException("CONNECTION_BINDING_MISMATCH")
        return tunnels[payload.requiredText("connectionId")] ?: throw RemoteRpcException("CONNECTION_BINDING_MISMATCH")
    }
    private fun newTunnel(id: String, peer: RemoteAuthorizedPeer, assignment: JsonValue.JObject, attempt: Long): Tunnel {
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
            createTransport { Tunnel(id, peer, assignment, selectionResult).also { tunnels[id] = it } }
        }
    }
    private fun sendControl(type: String, payload: JsonValue.JObject) = control.send(frame(type, payload))
    private fun frame(type: String, payload: JsonValue.JObject) = RemoteControlCodec.create(type, payload, UUID.randomUUID().toString(), System.currentTimeMillis())
    fun close() = fail("CLIENT_CLOSED")
    /** 换代时先封住传输创建入口；关闭原因仍沿用 WebSocket 最先确认的终态。 */
    fun stopTransportCreation() {
        synchronized(transportCreation) { transportCreationStopped = true }
    }
    private inline fun <T> createTransport(create: () -> T): T = synchronized(transportCreation) {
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
            val closing = tunnels.values.toList()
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
    private inner class Tunnel(val id: String, val peer: RemoteAuthorizedPeer, val assignment: JsonValue.JObject,
        private val selectionResult: CompletableDeferred<RemoteRpcChannel>?,
    ) : RemoteMessageTransport {
        val binding = RemoteConnectionBinding(id, if (identityScope.role == RemoteRole.HOST) credential.identity.deviceId.value else peer.device.deviceId,
            if (identityScope.role == RemoteRole.CLIENT) credential.identity.deviceId.value else peer.device.deviceId)
        val connectionScope = RemoteRpcConnectionScope(api.origin, identityScope.accountId, binding.hostDeviceId, binding.clientDeviceId, id, generations.incrementAndGet())
        private val localPrivate = credential.identity.privateKeyCopy()
        private val secure = try { RemoteSecureChannel(NoiseIkChannel.create(if (identityScope.role == RemoteRole.CLIENT) NoiseRole.CLIENT_INITIATOR else NoiseRole.HOST_RESPONDER,
            binding, localPrivate, peer.publicKey)) } finally { localPrivate.fill(0) }
        private val sent = Mutex(); private val handshake = Mutex(); private val rtcSignals = Mutex(); private val transportSelection = Mutex(); private val callbacksLock = Any()
        private val rtcStateLock = Any()
        private val messages = linkedSetOf<(ByteArray) -> Unit>(); private val closures = linkedSetOf<(String) -> Unit>()
        private val carrierReady = CompletableDeferred<Unit>()
        private val hostRtcReady = CompletableDeferred<HostRtcOpen>()
        private val hostRtcNotice = Mutex()
        private var hostRtcAnnounced = false
        @Volatile private var rtcDisabled: Boolean = false
        private var rtc: RtcDataChannelTransport? = null
        @Volatile private var relaySocket: RemoteSocket? = null
        private var outgoingCounter = 0L; private var incomingCounter = 0L
        @Volatile private var terminal: String? = null
        @Volatile private var selectedOnWire: String? = null
        private val mutableActiveTransport = MutableStateFlow<RemoteTransportType?>(null)
        override val activeTransport: StateFlow<RemoteTransportType?> = mutableActiveTransport.asStateFlow()
        @Volatile private var rpc: RemoteRpcSession? = null
        val pending get() = rpc == null
        private val candidateTimeout = if (selectionResult != null) null else worker.startHostCandidateTimeout {
            hostPublication.withLock { if (pending) fail("CONNECTION_FAILED") }
        }
        private val rtcState = RemoteTunnelRtc(
            worker = worker,
            stateLock = rtcStateLock,
            canUseRtc = { terminal == null && selectedOnWire != "relay" },
            isRtcDisabled = { rtcDisabled },
            disableRtc = { rtcDisabled = true },
            createPeer = ::createRtc,
            onAdopted = ::onRtcAdopted,
        )
        private fun onRtcAdopted(epoch: Long, peerRtc: RemoteRtcPeerSession) {
            if (identityScope.role == RemoteRole.HOST) worker.launch { announceHostRtcOpen(epoch, peerRtc) }
        }
        private fun invalidateRtc(): InvalidatedRtc = synchronized(rtcStateLock) {
            rtc = null
            // 调用方可能仍持有状态锁，取消任务与关闭 Peer 由调用方在锁外执行。
            rtcState.invalidate()
        }
        private fun observeRtcTransport(generation: Long, peerRtc: RemoteRtcPeerSession) {
            rtcState.observeTransport(generation, peerRtc, hasCarrier = { rtc != null }) { updated ->
                mutableActiveTransport.value = updated
            }
        }
        suspend fun selectClientTransport() {
            val rtcChoices = negotiatedTransports().filterNot { it == "relay" }
            val rtcSelection = if (rtcChoices.isNotEmpty()) selectClientRtc(rtcChoices) else null
            val activeRtc = synchronized(rtcStateLock) { rtc }
            if (activeRtc == null) selectRelay()
            activeRtc?.let { carrier -> carrier.onMessage(::receiveCiphertext); carrier.onClose { fail(it, source = TunnelEnd.RTC) } }
            carrierReady.complete(Unit)
            sendControl("transport.selected", obj("connectionId" to id, "targetDeviceId" to peer.device.deviceId, "transport" to selectedOnWire))
            // 首次选路帧发出后才接收动态观测，避免把 ICE 切换当作初始协商结果。
            rtcSelection?.let { (generation, peerRtc) -> observeRtcTransport(generation, peerRtc) }
        }
        private suspend fun selectClientRtc(choices: List<String>): Pair<Long, RemoteRtcPeerSession>? = try {
            val owner = rtcState.ensurePeer() ?: throw RemoteRpcException("RTC_UNAVAILABLE")
            val (generation, peerRtc) = owner
            val carrier = peerRtc.initiate()
            val measured = peerRtc.readInitialRtcTransport().also { prefetchNetwork?.requireMeasuredRtc(it) }
            // 统计未就绪时，控制帧仍需要一个已协商的 RTC 值。
            val wire = if (measured == null) choices.first()
                else negotiatedRtcWireValue(measured, choices) ?: throw RemoteRpcException("TRANSPORT_NOT_NEGOTIATED")
            adoptRtc(generation, peerRtc, carrier, wire, measured)
            owner
        } catch (failure: TimeoutCancellationException) {
            rtcFallback(failure)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            rtcFallback(failure)
        } catch (failure: IllegalArgumentException) {
            rtcFallback(failure)
        } catch (failure: IOException) {
            rtcFallback(failure)
        }
        private fun adoptRtc(
            generation: Long,
            owner: RemoteRtcPeerSession,
            carrier: RtcDataChannelTransport,
            wire: String,
            measured: RemoteTransportType?,
        ) = synchronized(rtcStateLock) {
            requireCurrentSelection()
            if (!rtcState.owns(generation, owner) || !carrier.stats().connected) throw RemoteRpcException("RTC_CLOSED")
            rtc = carrier
            selectedOnWire = wire
            mutableActiveTransport.value = measured
        }
        private suspend fun selectRelay() {
            if ("transport.relay" !in negotiated) throw RemoteRpcException("TRANSPORT_NOT_NEGOTIATED")
            hostRtcNotice.withLock {
                synchronized(rtcStateLock) {
                    requireCurrentSelection()
                    selectedOnWire = "relay"
                    mutableActiveTransport.value = RemoteTransportType.RELAY
                }
            }
            // 先让旧协商失效。即使 TURN 或原生构造仍未结束，中继也可以独立就绪。
            val (closingRtc, cancellingInit, cancellingObserver) = invalidateRtc()
            cancellingObserver?.cancel()
            hostRtcReady.completeExceptionally(RemoteRpcException("RTC_UNAVAILABLE"))
            try {
                attachRelay()
                carrierReady.complete(Unit)
            } finally {
                worker.cleanupRtcAsync(closingRtc, cancellingInit)
            }
        }
        suspend fun selectHostTransport(transport: String) = transportSelection.withLock {
            if (selectedOnWire != null) {
                // 固定 v0.6.11 Host 在已认证隧道上忽略迟到重复 transport.selected，不切换数据面也不撕毁连接。
                if (secure.complete) return@withLock
                throw RemoteRpcException("CONNECTION_REPLACED")
            }
            if (transport !in assignment.preferredTransports() || "transport.$transport" !in negotiated) {
                throw RemoteRpcException("TRANSPORT_NOT_NEGOTIATED")
            }
            if (transport == "relay") {
                selectRelay()
                return@withLock
            }
            val generation = synchronized(rtcStateLock) {
                requireCurrentSelection()
                // 对端选路用于完成协议协商，本地路由由接管通道时的实测值或后续 ICE 观测发布。
                selectedOnWire = transport
                rtcState.generation
            }
            val (peerRtc, opened, measuredTransport) = withTimeout(15_000) { hostRtcReady.await() }
            adoptRtc(generation, peerRtc, opened, transport, measuredTransport)
            opened.onMessage(::receiveCiphertext); opened.onClose { fail(it, source = TunnelEnd.RTC) }
            hostRtcNotice.withLock {
                requireCurrentSelection()
                if (!hostRtcAnnounced) announceHostTransport(transport)
            }
            observeRtcTransport(generation, peerRtc)
            carrierReady.complete(Unit)
        }
        private suspend fun announceHostRtcOpen(epoch: Long, peerRtc: RemoteRtcPeerSession) {
            try {
                val carrier = peerRtc.awaitOpen()
                if (!rtcState.isActive(epoch)) return
                val measuredTransport = peerRtc.readInitialRtcTransport()
                val announced = negotiatedRtcWireValue(measuredTransport, negotiatedTransports())
                hostRtcNotice.withLock {
                    if (!rtcState.isActive(epoch)) return
                    requireCurrentSelection()
                    if (!carrier.stats().connected) throw RemoteRpcException("RTC_CLOSED")
                    // 优先上报本机统计确认的路径。统计缺失时由接入方确认发起方的选择。
                    if (announced != null) announceHostTransport(announced)
                    // 初次统计随通道交接，在开始收集动态路径前发布。
                    hostRtcReady.complete(HostRtcOpen(peerRtc, carrier, measuredTransport))
                }
            } catch (cancelled: CancellationException) {
                hostRtcReady.completeExceptionally(cancelled)
                throw cancelled
            } catch (failure: IllegalStateException) {
                hostRtcReady.completeExceptionally(failure)
            } catch (failure: IllegalArgumentException) {
                hostRtcReady.completeExceptionally(failure)
            } catch (failure: IOException) {
                hostRtcReady.completeExceptionally(failure)
            }
        }

        private fun announceHostTransport(transport: String) {
            sendControl("transport.selected", obj("connectionId" to id, "targetDeviceId" to peer.device.deviceId,
                "transport" to transport))
            hostRtcAnnounced = true
        }

        private suspend fun createRtc(expectedGeneration: Long): RemoteRtcPeerSession? {
            if (!rtcState.isActive(expectedGeneration)) return null
            val servers = readRtcIceServers { iceServers(id) }
            // TURN 凭据返回后再次核对代次，已切到 Relay 或失效时不再构造原生 PeerConnection。
            if (!rtcState.isActive(expectedGeneration)) return null
            currentCoroutineContext().ensureActive()
            requireCurrentSelection()
            val signalCallback: (String, JsonValue.JObject) -> Unit = { type, fields ->
                if (rtcState.isActive(expectedGeneration) && (controlReady || pending)) {
                    sendControl(type, obj("connectionId" to id, "targetDeviceId" to peer.device.deviceId,
                        *fields.fields.map { it.first to it.second }.toTypedArray()))
                }
            }
            fun buildPeer(): RemoteRtcPeerSession =
                rtcPeerFactory?.invoke(binding, connectionScope.generation, servers, false, signalCallback)
                    ?: RemoteRtcPeer(context, binding, connectionScope.generation, worker, servers, false, signalCallback, requireCurrent)
            return try {
                if (identityScope.role == RemoteRole.CLIENT) createTransport(::buildPeer) else buildPeer()
            } catch (failure: LinkageError) {
                // 原生库加载失败时允许回退到已协商的 Relay。
                logRtcFailure("RTC_NATIVE_LINK_FAILED", failure)
                throw RemoteRpcException("RTC_UNAVAILABLE")
            }
        }
        suspend fun signal(type: String, payload: JsonValue.JObject) {
            val initialGeneration = rtcState.activeGeneration() ?: return
            try {
                val (epoch, current) = rtcState.peerForSignal(type) ?: return
                rtcSignals.withLock { if (rtcState.isActive(epoch)) current.acceptRtcSignal(type, payload) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IllegalStateException) {
                onRtcSignalFailure(initialGeneration, failure)
            } catch (failure: IllegalArgumentException) {
                onRtcSignalFailure(initialGeneration, failure)
            } catch (failure: IOException) {
                onRtcSignalFailure(initialGeneration, failure)
            }
        }
        private fun onRtcSignalFailure(epoch: Long, failure: Exception) {
            logRtcFailure("RTC_NEGOTIATION_FAILED", failure)
            if (identityScope.role == RemoteRole.HOST && failure is RemoteRpcException &&
                failure.code in setOf("RTC_UNAVAILABLE", "RTC_SDP_FAILED", "RTC_CLOSED")) {
                val discarded = synchronized(rtcStateLock) {
                    if (rtcState.isActive(epoch) && selectedOnWire == null) invalidateRtc() else null
                }
                if (discarded != null) {
                    // Host 本地候选不可用时等待桌面选择 Relay。
                    discarded.observerJob?.cancel()
                    hostRtcReady.completeExceptionally(RemoteRpcException("RTC_UNAVAILABLE"))
                    worker.cleanupRtcAsync(discarded.peer, discarded.initTask)
                    return
                }
            }
            fail("RTC_NEGOTIATION_FAILED", epoch)
        }
        private suspend fun attachRelay() {
            val endpoint = assignment.optionalText("relayEndpoint") ?: return
            val ticket = assignment.requiredText("relayTicket")
            validateRelayEndpoint(endpoint, api.origin)
            currentCoroutineContext().ensureActive()
            val data = synchronized(callbacksLock) {
                requireCurrentSelection()
                createTransport {
                    RemoteSocket(api.http, endpoint, relayData = true, controlEpoch = trace.epoch,
                        generation = connectionScope.generation, onFailure = { fail(it, source = TunnelEnd.RELAY) }).also {
                        it.limits = limits
                        relaySocket = it
                    }
                }
            }
            data.awaitOpen()
            requireCurrentSelection()
            // relay.attach/ready 是独立 Relay 线格式，不把控制帧 parser 限定的类型伪装成 control。
            data.send(limits.relayFrame("relay.attach", obj("connectionId" to id, "deviceId" to credential.identity.deviceId.value,
                "peerDeviceId" to peer.device.deviceId, "ticket" to ticket)))
            withTimeout(15_000) { validateRelayReady(data.frames.receive(), id, assignment) }
            worker.launch {
                runCatching { for (incoming in data.frames) handleRelayFrame(data, incoming) }.onFailure { failure ->
                    if (failure !is Exception) throw failure
                    fail("TRANSPORT_CLOSED", source = TunnelEnd.RELAY)
                    if (failure is CancellationException) throw failure
                }
            }
        }
        private suspend fun handleRelayFrame(data: RemoteSocket, incoming: RemoteControlFrame) {
            when (incoming.type) {
                "relay" -> receiveRelay(incoming.payload)
                "secure.handshake" -> receiveHandshake(incoming)
                "ping" -> data.send(limits.relayFrame("pong", incoming.payload))
                "relay.detach" -> fail("TRANSPORT_CLOSED", source = TunnelEnd.RELAY)
                else -> throw RemoteRpcException("INVALID_MESSAGE")
            }
        }
        fun sendHandshake() { sendControlFrame(secure.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis())) }
        private fun sendControlFrame(frame: RemoteControlFrame) = control.send(frame)
        suspend fun receiveHandshake(frame: RemoteControlFrame) = handshake.withLock {
            withTimeout(20_000) { carrierReady.await() }; requireCurrent()
            if (terminal != null) throw RemoteRpcException("SECURE_CHANNEL_FAILED")
            if (secure.complete) {
                // 固定 v0.6.11 Host 只忽略同隧道的重复首帧，不重跑 Noise 或认证。
                if (identityScope.role == RemoteRole.HOST &&
                    frame.payload.requiredText("connectionId") == id &&
                    frame.payload.requiredText("targetDeviceId") == credential.identity.deviceId.value &&
                    frame.payload.longValue("step") == 1L) return@withLock
                throw RemoteRpcException("SECURE_CHANNEL_FAILED")
            }
            secure.readHandshakeFrame(frame)
            if (identityScope.role == RemoteRole.HOST) {
                val reply = secure.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis())
                publishHost(reply)
            } else { lease.start(assignment, selectedOnWire != "relay"); publishRpc() }
        }
        private suspend fun publishHost(reply: RemoteControlFrame) = hostPublication.withLock {
            // 先登记以便承接首条请求，第二帧成功入队后才替换同设备的旧会话。
            publishRpc()
            requireCurrentSelection()
            sendControlFrame(reply)
            lease.start(assignment, selectedOnWire != "relay")
            candidateTimeout?.cancel()
            tunnels.values.filter { it !== this && !it.pending && it.binding.clientDeviceId == binding.clientDeviceId }
                .forEach { old ->
                    runSignalOperation({ logRtcFailure("CONNECTION_CLEANUP_FAILED", it) }) { old.fail("CONNECTION_REPLACED", source = TunnelEnd.SELECTION) }
                }
        }
        private fun publishRpc() {
            runCatching {
                synchronized(clientPublication) { requireCurrentSelection() }
                onAuthenticatedPeer(authenticated)
                if (identityScope.role == RemoteRole.HOST) Log.d(RemoteHostControl.TAG, "PEER_AUTHENTICATED")
                val session = RemoteRpcSession(connectionScope, emptySet(), this, worker, hostHandler) { fail(it, source = TunnelEnd.RPC) }
                // 选择替换与发布共用锁；对外认证回调留在锁外，回调返回后再次核对归属。
                synchronized(clientPublication) {
                    synchronized(callbacksLock) {
                        requireCurrentSelection()
                        trace.tunnelReady(connectionScope, activeTransport.value)
                        rpc = session
                        selectionResult?.complete(session)
                    }
                }
            }.onFailure { failure ->
                if (failure !is Exception) throw failure
                onPeerClosed(connectionScope, (failure as? RemoteRpcException)?.code ?: "CONNECTION_FAILED")
                throw failure
            }
        }
        private val authenticated = AuthenticatedRemotePeer(connectionScope, fingerprint(credential.identity.publicKey), fingerprint(peer.publicKey), identityScope.role)
        val lease = RemoteTunnelLease(connectionScope, authenticated.authority, control, trace, worker, ::sendControl) {
            fail(it, source = TunnelEnd.CONTROL)
        }
        fun recoveryTicket(): String? {
            if (terminal != null || pending || synchronized(rtcStateLock) { rtc }?.stats()?.connected != true) return null
            return lease.ticket()
        }
        override val authorized get() = terminal == null && lease.authorize()
        private fun requireCurrentSelection() {
            terminal?.let { throw RemoteRpcException(it) }
            if (transportCreationStopped) throw RemoteRpcException("CLIENT_CLOSED")
            if (closed || selectionResult != null && selectionResult !== clientResult)
                throw RemoteRpcException("CONNECTION_REPLACED")
            // 强刷先撤下当前控制代际，旧服务即使尚未关闭也不能新建传输。
            requireCurrent()
        }
        fun receiveRelay(payload: JsonValue.JObject) {
            if (payload.requiredText("connectionId") != id || payload.requiredText("targetDeviceId") != credential.identity.deviceId.value || selectedOnWire != "relay") {
                throw RemoteRpcException("RELAY_BINDING_MISMATCH")
            }
            if (payload.longValue("counter") != incomingCounter++) throw RemoteRpcException("RELAY_COUNTER_INVALID")
            receiveCiphertext(RemoteBase64Url.decode(payload.requiredText("ciphertext")))
        }
        private fun receiveCiphertext(bytes: ByteArray) {
            if (!authorized) return
            requireCurrent(); if (terminal != null || !secure.complete) { fail("SECURE_CHANNEL_FAILED", source = TunnelEnd.DECRYPT); return }
            val plain = runCatching { secure.decryptMessage(bytes) }.getOrElse { failure ->
                if (failure !is Exception || failure is CancellationException) throw failure
                fail("SECURE_CHANNEL_FAILED", source = TunnelEnd.DECRYPT)
                return
            } ?: return
            val targets = synchronized(callbacksLock) { messages.toList() }
            targets.forEach { if (terminal == null) it(plain.copyOf()) }
        }
        override suspend fun send(bytes: ByteArray) = send(bytes) { true }
        override suspend fun send(bytes: ByteArray, canSend: () -> Boolean) = sent.withLock {
            if (!authorized) throw RemoteRpcException("TRANSPORT_CLOSED")
            requireCurrent(); terminal?.let { throw RemoteRpcException(it) }
            if (!canSend()) return@withLock
            runCatching { for (cipher in secure.encryptMessage(bytes)) {
                if (!authorized) throw RemoteRpcException("TRANSPORT_CLOSED")
                val carrier = synchronized(rtcStateLock) { rtc }
                if (carrier != null) rtcState.sendCiphertext(carrier, cipher, prefetchNetwork != null)
                else {
                    val payload = obj("connectionId" to id, "targetDeviceId" to peer.device.deviceId,
                        "counter" to outgoingCounter++, "ciphertext" to RemoteBase64Url.encode(cipher))
                    val data = relaySocket
                    if (data != null) data.send(limits.relayFrame("relay", payload)) else sendControl("relay", payload)
                }
            } }.onFailure { if (it is Exception) fail("TRANSPORT_CLOSED", source = TunnelEnd.SEND) }.getOrThrow()
        }
        override fun onMessage(handler: (ByteArray) -> Unit): AutoCloseable {
            synchronized(callbacksLock) { terminal?.let { throw RemoteRpcException(it) }; messages += handler }
            return AutoCloseable { synchronized(callbacksLock) { messages -= handler } }
        }
        override fun onClose(handler: (String) -> Unit): AutoCloseable {
            synchronized(callbacksLock) { terminal?.let { handler(it); return AutoCloseable {} }; closures += handler }
            return AutoCloseable { synchronized(callbacksLock) { closures -= handler } }
        }
        override suspend fun close() { fail("CLIENT_CLOSED", source = TunnelEnd.LOCAL) }
        fun fail(code: String, rtcEpoch: Long? = null, source: TunnelEnd = TunnelEnd.NEGOTIATION) {
            val closingRelay: RemoteSocket?
            val callbacks = synchronized(callbacksLock) {
                synchronized(rtcStateLock) {
                    if (terminal != null || rtcEpoch != null && !rtcState.isActive(rtcEpoch)) return
                    // 与 Relay 选路使用同一把锁，迟到的协商错误无法关闭已接管的中继。
                    terminal = code
                }
                closingRelay = relaySocket
                messages.clear()
                closures.toList().also { closures.clear() }
            }
            lease.stop(source == TunnelEnd.LOCAL || source == TunnelEnd.SELECTION || source == TunnelEnd.RPC)
            trace.ended(connectionScope, activeTransport.value, source, code)
            val (closingRtc, cancellingInit, cancellingObserver) = invalidateRtc()
            tunnels.remove(id, this)
            candidateTimeout?.cancel()
            if (identityScope.role == RemoteRole.HOST && code != "CLIENT_CLOSED") {
                Log.d(RemoteHostControl.TAG, "PEER_DISCONNECTED ${safeRoleErrorCode(code, "PEER_CONNECTION_CLOSED")}")
            }
            closeRemoteConnectionResources(
                { cancellingObserver?.cancel(); Unit },
                { onPeerClosed(connectionScope, code) },
                { cancellingInit?.cancel(); Unit },
                { hostRtcReady.completeExceptionally(RemoteRpcException(code)); Unit },
                { carrierReady.completeExceptionally(RemoteRpcException(code)); Unit },
                { secure.close() }, { closingRtc?.close(); Unit }, { closingRelay?.close(); Unit },
                *callbacks.map { callback -> { callback(code) } }.toTypedArray(),
                // 清理只完成创建本隧道时绑定的结果，不能读取已经换代的外层选择。
                { selectionResult?.completeExceptionally(RemoteRpcException(code)); Unit },
            )
        }
    }
    companion object {
        private val generations = AtomicLong(0)
        private fun websocketUrl(origin: String) = origin.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/ws/v1/connect"
        private fun fingerprint(key: ByteArray) = "sha256:" + java.security.MessageDigest.getInstance("SHA-256").digest(key).joinToString("") { "%02x".format(it) }
    }
}
