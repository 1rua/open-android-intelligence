package com.openandroidintelligence.gateway.remote.network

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
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class RemoteSignalTunnel(
    private val link: RemoteSignalService,
    val id: String,
    val peer: RemoteAuthorizedPeer,
    val assignment: JsonValue.JObject,
    private val selectionResult: CompletableDeferred<RemoteRpcChannel>?,
) : RemoteMessageTransport {
    val binding = RemoteConnectionBinding(id, if (link.identityScope.role == RemoteRole.HOST) link.credential.identity.deviceId.value else peer.device.deviceId,
        if (link.identityScope.role == RemoteRole.CLIENT) link.credential.identity.deviceId.value else peer.device.deviceId)
    val connectionScope = RemoteRpcConnectionScope(link.api.origin, link.identityScope.accountId, binding.hostDeviceId, binding.clientDeviceId, id, generations.incrementAndGet())
    private val localPrivate = link.credential.identity.privateKeyCopy()
    private val secure = try { RemoteSecureChannel(NoiseIkChannel.create(if (link.identityScope.role == RemoteRole.CLIENT) NoiseRole.CLIENT_INITIATOR else NoiseRole.HOST_RESPONDER,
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
    private val candidateTimeout = if (selectionResult != null) null else link.worker.startHostCandidateTimeout {
        link.hostPublication.withLock { if (pending) fail("CONNECTION_FAILED") }
    }
    private val rtcState = RemoteTunnelRtc(
        worker = link.worker,
        stateLock = rtcStateLock,
        canUseRtc = { terminal == null && selectedOnWire != "relay" },
        isRtcDisabled = { rtcDisabled },
        disableRtc = { rtcDisabled = true },
        createPeer = ::createRtc,
        onAdopted = ::onRtcAdopted,
    )
    private fun onRtcAdopted(epoch: Long, peerRtc: RemoteRtcPeerSession) {
        if (link.identityScope.role == RemoteRole.HOST) link.worker.launch { announceHostRtcOpen(epoch, peerRtc) }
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
        val rtcChoices = link.negotiatedTransports().filterNot { it == "relay" }
        val rtcSelection = if (rtcChoices.isNotEmpty()) selectClientRtc(rtcChoices) else null
        val activeRtc = synchronized(rtcStateLock) { rtc }
        if (activeRtc == null) selectRelay()
        activeRtc?.let { carrier -> carrier.onMessage(::receiveCiphertext); carrier.onClose { fail(it, source = TunnelEnd.RTC) } }
        carrierReady.complete(Unit)
        link.sendControl("transport.selected", obj("connectionId" to id, "targetDeviceId" to peer.device.deviceId, "transport" to selectedOnWire))
        // 首次选路帧发出后才接收动态观测，避免把 ICE 切换当作初始协商结果。
        rtcSelection?.let { (generation, peerRtc) -> observeRtcTransport(generation, peerRtc) }
    }
    private suspend fun selectClientRtc(choices: List<String>): Pair<Long, RemoteRtcPeerSession>? = try {
        val owner = rtcState.ensurePeer() ?: throw RemoteRpcException("RTC_UNAVAILABLE")
        val (generation, peerRtc) = owner
        val carrier = peerRtc.initiate()
        val measured = peerRtc.readInitialRtcTransport().also { link.prefetchNetwork?.requireMeasuredRtc(it) }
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
        if ("transport.relay" !in link.negotiated) throw RemoteRpcException("TRANSPORT_NOT_NEGOTIATED")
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
            link.worker.cleanupRtcAsync(closingRtc, cancellingInit)
        }
    }
    suspend fun selectHostTransport(transport: String) = transportSelection.withLock {
        if (selectedOnWire != null) {
            // 固定 v0.6.11 Host 在已认证隧道上忽略迟到重复 transport.selected，不切换数据面也不撕毁连接。
            if (secure.complete) return@withLock
            throw RemoteRpcException("CONNECTION_REPLACED")
        }
        if (transport !in assignment.preferredTransports() || "transport.$transport" !in link.negotiated) {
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
            val announced = negotiatedRtcWireValue(measuredTransport, link.negotiatedTransports())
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
        link.sendControl("transport.selected", obj("connectionId" to id, "targetDeviceId" to peer.device.deviceId,
            "transport" to transport))
        hostRtcAnnounced = true
    }

    private suspend fun createRtc(expectedGeneration: Long): RemoteRtcPeerSession? {
        if (!rtcState.isActive(expectedGeneration)) return null
        val servers = readRtcIceServers { link.iceServers(id) }
        // TURN 凭据返回后再次核对代次，已切到 Relay 或失效时不再构造原生 PeerConnection。
        if (!rtcState.isActive(expectedGeneration)) return null
        currentCoroutineContext().ensureActive()
        requireCurrentSelection()
        val signalCallback: (String, JsonValue.JObject) -> Unit = { type, fields ->
            if (rtcState.isActive(expectedGeneration) && (link.controlReady || pending)) {
                link.sendControl(type, obj("connectionId" to id, "targetDeviceId" to peer.device.deviceId,
                    *fields.fields.map { it.first to it.second }.toTypedArray()))
            }
        }
        fun buildPeer(): RemoteRtcPeerSession =
            link.rtcPeerFactory?.invoke(binding, connectionScope.generation, servers, false, signalCallback)
                ?: RemoteRtcPeer(link.context, binding, connectionScope.generation, link.worker, servers, false, signalCallback, link.requireCurrent)
        return try {
            if (link.identityScope.role == RemoteRole.CLIENT) link.createTransport(::buildPeer) else buildPeer()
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
        if (link.identityScope.role == RemoteRole.HOST && failure is RemoteRpcException &&
            failure.code in setOf("RTC_UNAVAILABLE", "RTC_SDP_FAILED", "RTC_CLOSED")) {
            val discarded = synchronized(rtcStateLock) {
                if (rtcState.isActive(epoch) && selectedOnWire == null) invalidateRtc() else null
            }
            if (discarded != null) {
                // Host 本地候选不可用时等待桌面选择 Relay。
                discarded.observerJob?.cancel()
                hostRtcReady.completeExceptionally(RemoteRpcException("RTC_UNAVAILABLE"))
                link.worker.cleanupRtcAsync(discarded.peer, discarded.initTask)
                return
            }
        }
        fail("RTC_NEGOTIATION_FAILED", epoch)
    }
    private suspend fun attachRelay() {
        val endpoint = assignment.optionalText("relayEndpoint") ?: return
        val ticket = assignment.requiredText("relayTicket")
        validateRelayEndpoint(endpoint, link.api.origin)
        currentCoroutineContext().ensureActive()
        val data = synchronized(callbacksLock) {
            requireCurrentSelection()
            link.createTransport {
                RemoteSocket(link.api.http, endpoint, relayData = true, controlEpoch = link.trace.epoch,
                    generation = connectionScope.generation, onFailure = { fail(it, source = TunnelEnd.RELAY) }).also {
                    it.limits = link.limits
                    relaySocket = it
                }
            }
        }
        data.awaitOpen()
        requireCurrentSelection()
        // relay.attach/ready 是独立 Relay 线格式，不把控制帧 parser 限定的类型伪装成 control。
        data.send(link.limits.relayFrame("relay.attach", obj("connectionId" to id, "deviceId" to link.credential.identity.deviceId.value,
            "peerDeviceId" to peer.device.deviceId, "ticket" to ticket)))
        withTimeout(15_000) { validateRelayReady(data.frames.receive(), id, assignment) }
        link.worker.launch {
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
            "ping" -> data.send(link.limits.relayFrame("pong", incoming.payload))
            "relay.detach" -> fail("TRANSPORT_CLOSED", source = TunnelEnd.RELAY)
            else -> throw RemoteRpcException("INVALID_MESSAGE")
        }
    }
    fun sendHandshake() { sendControlFrame(secure.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis())) }
    private fun sendControlFrame(frame: RemoteControlFrame) = link.control.send(frame)
    suspend fun receiveHandshake(frame: RemoteControlFrame) = handshake.withLock {
        withTimeout(20_000) { carrierReady.await() }; link.requireCurrent()
        if (terminal != null) throw RemoteRpcException("SECURE_CHANNEL_FAILED")
        if (secure.complete) {
            // 固定 v0.6.11 Host 只忽略同隧道的重复首帧，不重跑 Noise 或认证。
            if (link.identityScope.role == RemoteRole.HOST &&
                frame.payload.requiredText("connectionId") == id &&
                frame.payload.requiredText("targetDeviceId") == link.credential.identity.deviceId.value &&
                frame.payload.longValue("step") == 1L) return@withLock
            throw RemoteRpcException("SECURE_CHANNEL_FAILED")
        }
        secure.readHandshakeFrame(frame)
        if (link.identityScope.role == RemoteRole.HOST) {
            val reply = secure.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis())
            publishHost(reply)
        } else { lease.start(assignment, selectedOnWire != "relay"); publishRpc() }
    }
    private suspend fun publishHost(reply: RemoteControlFrame) = link.hostPublication.withLock {
        // 先登记以便承接首条请求，第二帧成功入队后才替换同设备的旧会话。
        publishRpc()
        requireCurrentSelection()
        sendControlFrame(reply)
        lease.start(assignment, selectedOnWire != "relay")
        candidateTimeout?.cancel()
        link.tunnels.values.filter { it !== this && !it.pending && it.binding.clientDeviceId == binding.clientDeviceId }
            .forEach { old ->
                runSignalOperation({ logRtcFailure("CONNECTION_CLEANUP_FAILED", it) }) { old.fail("CONNECTION_REPLACED", source = TunnelEnd.SELECTION) }
            }
    }
    private fun publishRpc() {
        runCatching {
            synchronized(link.clientPublication) { requireCurrentSelection() }
            link.onAuthenticatedPeer(authenticated)
            if (link.identityScope.role == RemoteRole.HOST) Log.d("OAI-Remote", "PEER_AUTHENTICATED")
            val session = RemoteRpcSession(connectionScope, emptySet(), this, link.worker, link.hostHandler) { fail(it, source = TunnelEnd.RPC) }
            // 选择替换与发布共用锁；对外认证回调留在锁外，回调返回后再次核对归属。
            synchronized(link.clientPublication) {
                synchronized(callbacksLock) {
                    requireCurrentSelection()
                    link.trace.tunnelReady(connectionScope, activeTransport.value)
                    rpc = session
                    selectionResult?.complete(session)
                }
            }
        }.onFailure { failure ->
            if (failure !is Exception) throw failure
            link.onPeerClosed(connectionScope, (failure as? RemoteRpcException)?.code ?: "CONNECTION_FAILED")
            throw failure
        }
    }
    private val authenticated = AuthenticatedRemotePeer(connectionScope, fingerprint(link.credential.identity.publicKey), fingerprint(peer.publicKey), link.identityScope.role)
    val lease = RemoteTunnelLease(connectionScope, authenticated.authority, link.control, link.trace, link.worker, link::sendControl) {
        fail(it, source = TunnelEnd.CONTROL)
    }
    fun recoveryTicket(): String? {
        if (terminal != null || pending || synchronized(rtcStateLock) { rtc }?.stats()?.connected != true) return null
        return lease.ticket()
    }
    override val authorized get() = terminal == null && lease.authorize()
    suspend fun verifyPrefetchRoute(network: RemotePrefetchNetwork): () -> Boolean {
        requireCurrentSelection()
        if (selectedOnWire != "relay") return rtcState.verifyPrefetchRoute(network)
        val socket = relaySocket ?: link.control.activeSocket() ?: throw RemoteRpcException("TRANSPORT_CLOSED")
        return { (relaySocket ?: link.control.activeSocket()) === socket && network.acceptsRelay(socket.localAddress()) }
    }

    private fun requireCurrentSelection() {
        terminal?.let { throw RemoteRpcException(it) }
        if (link.transportCreationStopped) throw RemoteRpcException("CLIENT_CLOSED")
        if (link.closed || selectionResult != null && selectionResult !== link.clientResult)
            throw RemoteRpcException("CONNECTION_REPLACED")
        // 强刷先撤下当前控制代际，旧服务即使尚未关闭也不能新建传输。
        link.requireCurrent()
    }
    fun receiveRelay(payload: JsonValue.JObject) {
        if (payload.requiredText("connectionId") != id || payload.requiredText("targetDeviceId") != link.credential.identity.deviceId.value || selectedOnWire != "relay") {
            throw RemoteRpcException("RELAY_BINDING_MISMATCH")
        }
        if (payload.longValue("counter") != incomingCounter++) throw RemoteRpcException("RELAY_COUNTER_INVALID")
        receiveCiphertext(RemoteBase64Url.decode(payload.requiredText("ciphertext")))
    }
    private fun receiveCiphertext(bytes: ByteArray) {
        if (!authorized) return
        link.requireCurrent(); if (terminal != null || !secure.complete) { fail("SECURE_CHANNEL_FAILED", source = TunnelEnd.DECRYPT); return }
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
        link.requireCurrent(); terminal?.let { throw RemoteRpcException(it) }
        if (!canSend()) return@withLock
        runCatching { for (cipher in secure.encryptMessage(bytes)) {
            if (!authorized) throw RemoteRpcException("TRANSPORT_CLOSED")
            val carrier = synchronized(rtcStateLock) { rtc }
            if (carrier != null) rtcState.sendCiphertext(carrier, cipher, link.prefetchNetwork != null)
            else {
                val payload = obj("connectionId" to id, "targetDeviceId" to peer.device.deviceId,
                    "counter" to outgoingCounter++, "ciphertext" to RemoteBase64Url.encode(cipher))
                val data = relaySocket
                if (data != null) data.send(link.limits.relayFrame("relay", payload)) else link.sendControl("relay", payload)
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
        link.trace.ended(connectionScope, activeTransport.value, source, code)
        val (closingRtc, cancellingInit, cancellingObserver) = invalidateRtc()
        link.tunnels.remove(id, this)
        candidateTimeout?.cancel()
        if (link.identityScope.role == RemoteRole.HOST && code != "CLIENT_CLOSED") {
            Log.d("OAI-Remote", "PEER_DISCONNECTED ${safeRoleErrorCode(code, "PEER_CONNECTION_CLOSED")}")
        }
        closeRemoteConnectionResources(
            { cancellingObserver?.cancel(); Unit },
            { link.onPeerClosed(connectionScope, code) },
            { cancellingInit?.cancel(); Unit },
            { hostRtcReady.completeExceptionally(RemoteRpcException(code)); Unit },
            { carrierReady.completeExceptionally(RemoteRpcException(code)); Unit },
            { secure.close() }, { closingRtc?.close(); Unit }, { closingRelay?.close(); Unit },
            *callbacks.map { callback -> { callback(code) } }.toTypedArray(),
            // 清理只完成创建本隧道时绑定的结果，不能读取已经换代的外层选择。
            { selectionResult?.completeExceptionally(RemoteRpcException(code)); Unit },
        )
    }

    private companion object {
        private val generations = AtomicLong(0)
        private fun fingerprint(key: ByteArray) = "sha256:" + java.security.MessageDigest.getInstance("SHA-256").digest(key).joinToString("") { "%02x".format(it) }
    }
}
