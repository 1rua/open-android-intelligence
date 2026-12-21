package com.openandroidintelligence.gateway.remote.network

import android.content.Context
import com.openandroidintelligence.gateway.remote.protocol.RemoteConnectionBinding
import com.openandroidintelligence.gateway.remote.rpc.EmptyActiveTransport
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.remote.transport.*
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import org.webrtc.*

/** 隧道持有的单条 WebRTC 协商会话契约；生产实现由 [RemoteRtcPeer] 提供。 */
internal interface RemoteRtcPeerSession : AutoCloseable {
    /** 实时观测到的 WebRTC 传输路由变化（LAN / P2P / TURN）。 */
    val observedTransport: StateFlow<RemoteTransportType?> get() = EmptyActiveTransport

    suspend fun initiate(): RtcDataChannelTransport
    suspend fun acceptOffer(sdp: String)
    suspend fun acceptAnswer(sdp: String)
    fun acceptIce(value: JsonValue.JObject)
    suspend fun selectedTransport(): String
    suspend fun verifyPrefetchRoute(network: RemotePrefetchNetwork): () -> Boolean =
        throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
    suspend fun sendPrefetchCiphertext(carrier: RtcDataChannelTransport, bytes: ByteArray): Unit =
        throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
    suspend fun awaitOpen(): RtcDataChannelTransport
}

/** 一条隧道拥有一个 PeerConnection；只传输 Noise 密文，不将 SDP 就绪当作认证。 */
internal class RemoteRtcPeer(
    context: Context,
    private val binding: RemoteConnectionBinding,
    private val generation: Long,
    private val scope: CoroutineScope,
    iceServers: List<RemoteIceServer>,
    turnOnly: Boolean,
    private val signal: (String, JsonValue.JObject) -> Unit,
    requireCurrent: () -> Unit,
) : RemoteRtcPeerSession {
    private val prefetchNetwork = scope.coroutineContext[RemotePrefetchRoute]?.network?.rtcNetwork()
    private val opened = CompletableDeferred<RtcDataChannelTransport>()
    private val pendingIce = mutableListOf<IceCandidate>()
    private var remoteDescriptionSet = false
    private val channelLock = Any()
    // 每个 Peer 有独立的接收和清理顺序，慢释放只影响本连接。
    private val channelTasks = Dispatchers.IO.limitedParallelism(1).asExecutor()
    private var ownedPort: NativeDataChannelPort? = null
    private var transport: RtcDataChannelTransport? = null
    private val nativeReady = java.util.concurrent.CountDownLatch(1)
    private val diagnostics = RemoteRtcDiagnostics(generation)
    private val boundary = RemoteRtcCallbackBoundary(
        cleanup = ::cleanupNative, onClosing = ::onClosing, executor = channelTasks,
    )
    private val sharedPrefetchRoute = SharedPrefetchRtcRoute()
    private val transportObserver = RtcTransportObserver(scope, boundary, channelTasks, ::readSelectedTransport)
    override val observedTransport: StateFlow<RemoteTransportType?> = transportObserver.observedTransport
    private lateinit var factory: PeerConnectionFactory
    private lateinit var peer: PeerConnection
    private val prefetchRoute = prefetchNetwork?.let { network ->
        RemotePrefetchRtcRoute(network, requireCurrent = {
            scope.coroutineContext.ensureActive()
            requireCurrent()
            scope.coroutineContext.ensureActive()
        }, closePeer = ::close)
    }
    init {
        var initializedPeer = false
        try {
            initializeFactory(context)
            factory = createPeerFactory(prefetchNetwork)
            peer = factory.createPeerConnection(rtcConfig(iceServers, turnOnly), nativeObserver())
                ?: throw RemoteRpcException("RTC_UNAVAILABLE")
            initializedPeer = true
        } finally {
            try {
                if (!initializedPeer) boundary.close()
            } finally {
                nativeReady.countDown()
            }
        }
    }

    private fun initializeFactory(context: Context) {
        synchronized(factoryLock) {
            if (!initialized) {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
                initialized = true
            }
        }
    }

    private fun rtcConfig(iceServers: List<RemoteIceServer>, turnOnly: Boolean): PeerConnection.RTCConfiguration =
        PeerConnection.RTCConfiguration(iceServers.map { row ->
            PeerConnection.IceServer.builder(row.urls).apply { row.username?.let(::setUsername); row.credential?.let(::setPassword) }.createIceServer()
        }).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            iceTransportsType = if (turnOnly) PeerConnection.IceTransportsType.RELAY else PeerConnection.IceTransportsType.ALL
        }

    private fun nativeObserver(): PeerConnection.Observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            diagnostics.observeIce(state)
            when (state) {
                PeerConnection.IceConnectionState.FAILED, PeerConnection.IceConnectionState.CLOSED -> close()
                PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED ->
                    transportObserver.requestRefresh()
                else -> Unit
            }
        }
        override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent) {
            sharedPrefetchRoute.changed()
            prefetchRoute?.invalidate()
            transportObserver.requestRefresh()
            diagnostics.observeSelectedPairChange()
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
        override fun onIceCandidate(candidate: IceCandidate) { boundary.callback {
            signal("signal.ice", obj("candidate" to obj("candidate" to candidate.sdp,
                "sdpMid" to candidate.sdpMid, "sdpMLineIndex" to candidate.sdpMLineIndex)))
        } }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) {
            // 回调只移交句柄，在应用线程注册观察者以避免重入 SDK。
            if (!boundary.dispatchCallback(channelTasks) { adopt(channel) }) disposeChannel(channel)
        }
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
    }
    override suspend fun initiate(): RtcDataChannelTransport {
        boundary.native {
            adopt(peer.createDataChannel(RtcDataChannelTransport.CHANNEL_LABEL, DataChannel.Init())
                ?: throw RemoteRpcException("RTC_CHANNEL_CREATE_FAILED"))
        }
        val offer = createSdp(offer = true); setSdp(offer, local = true)
        signal("signal.offer", obj("sdp" to offer.description))
        return awaitOpen()
    }
    override suspend fun acceptOffer(sdp: String) {
        setSdp(SessionDescription(SessionDescription.Type.OFFER, sdp), local = false)
        flushIce(); val answer = createSdp(offer = false); setSdp(answer, local = true)
        signal("signal.answer", obj("sdp" to answer.description))
    }
    override suspend fun acceptAnswer(sdp: String) { setSdp(SessionDescription(SessionDescription.Type.ANSWER, sdp), local = false); flushIce() }
    override fun acceptIce(value: JsonValue.JObject) {
        val candidate = IceCandidate(value.optionalText("sdpMid"), (value.fields.firstOrNull { it.first == "sdpMLineIndex" }?.second as? JsonValue.JNumber)?.raw?.toIntOrNull() ?: 0,
            value.optionalText("candidate") ?: "")
        synchronized(pendingIce) {
            if (!remoteDescriptionSet) {
                pendingIce += candidate
                return
            }
        }
        boundary.native { peer.addIceCandidate(candidate) }
    }
    override suspend fun verifyPrefetchRoute(network: RemotePrefetchNetwork): () -> Boolean {
        val route = sharedPrefetchRoute.verify(network.rtcNetwork(), ::readStats)
        return { !boundary.isClosed && route() }
    }

    override suspend fun selectedTransport(): String = transportObserver.selectedTransport()

    override suspend fun sendPrefetchCiphertext(carrier: RtcDataChannelTransport, bytes: ByteArray) =
        prefetchRoute?.sendCiphertext(carrier, bytes, transportObserver::requestRefresh)
            ?: super.sendPrefetchCiphertext(carrier, bytes)

    private suspend fun readSelectedTransport(): String =
        (prefetchRoute?.measure(::readStats) ?: readSelectedIceTransport(readStats())).also {
            if (!boundary.isClosed) diagnostics.observeRoute(it)
        }

    private suspend fun readStats(): RTCStatsReport = suspendCancellableCoroutine { continuation ->
        boundary.native(closeOnFailure = false) {
            peer.getStats { stats ->
                if (continuation.isActive) {
                    if (boundary.isClosed) continuation.resumeWithException(RemoteRpcException("RTC_CLOSED"))
                    else continuation.resume(stats)
                }
            }
        }
    }

    override suspend fun awaitOpen(): RtcDataChannelTransport = withTimeout(15_000) {
        val carrier = opened.await()
        if (boundary.isClosed) throw RemoteRpcException("RTC_CLOSED")
        carrier
    }

    private fun flushIce() {
        val buffered = synchronized(pendingIce) {
            remoteDescriptionSet = true
            pendingIce.toList().also { pendingIce.clear() }
        }
        boundary.native { buffered.forEach(peer::addIceCandidate) }
    }

    private fun adopt(channel: DataChannel) {
        if (boundary.isClosed) {
            disposeChannel(channel)
            return
        }
        val native = openNativePort(channel)
        if (!claimPort(native)) {
            native.closeAndAwaitRelease()
            return
        }
        val carrier = createCarrier(native)
        if (!publishCarrier(carrier)) {
            carrier.close()
            return
        }
        scope.launch { completeOpened(carrier) }
    }

    private fun openNativePort(channel: DataChannel): NativeDataChannelPort {
        var openedPort = false
        try {
            return NativeDataChannelPort(channel, RtcChannelIdentity(binding, generation)).also { openedPort = true }
        } finally {
            if (!openedPort) disposeChannel(channel)
        }
    }

    private fun claimPort(native: NativeDataChannelPort): Boolean = synchronized(channelLock) {
        if (boundary.isClosed || ownedPort != null || native.label != RtcDataChannelTransport.CHANNEL_LABEL) {
            return@synchronized false
        }
        ownedPort = native
        true
    }

    private fun createCarrier(native: NativeDataChannelPort): RtcDataChannelTransport {
        val port = prefetchRoute?.guard(native) ?: native
        var created = false
        try {
            return RtcDataChannelTransport(native.identity, port, scope).also { created = true }
        } finally {
            if (!created) native.close()
        }
    }

    private fun publishCarrier(carrier: RtcDataChannelTransport): Boolean = synchronized(channelLock) {
        if (boundary.isClosed) return@synchronized false
        transport = carrier
        true
    }

    private suspend fun completeOpened(carrier: RtcDataChannelTransport) {
        try {
            carrier.awaitOpen()
            if (!boundary.isClosed) opened.complete(carrier)
        } catch (cancelled: CancellationException) {
            close()
            throw cancelled
        } catch (failure: RtcTransportException) {
            logRtcFailure("RTC_DATA_CHANNEL_OPEN_FAILED", failure)
            opened.completeExceptionally(RemoteRpcException("RTC_UNAVAILABLE"))
        }
    }

    private suspend fun createSdp(offer: Boolean): SessionDescription = suspendCancellableCoroutine { continuation ->
        val observer = object : SdpObserver {
            override fun onCreateSuccess(value: SessionDescription) {
                if (continuation.isActive) {
                    if (boundary.isClosed) continuation.resumeWithException(RemoteRpcException("RTC_CLOSED")) else continuation.resume(value)
                }
            }
            override fun onCreateFailure(error: String) { if (continuation.isActive) continuation.resumeWithException(RemoteRpcException("RTC_SDP_FAILED")) }
            override fun onSetSuccess() = Unit
            override fun onSetFailure(error: String) = Unit
        }
        boundary.native { if (offer) peer.createOffer(observer, MediaConstraints()) else peer.createAnswer(observer, MediaConstraints()) }
    }
    private suspend fun setSdp(value: SessionDescription, local: Boolean): Unit = suspendCancellableCoroutine { continuation ->
        val observer = object : SdpObserver {
            override fun onSetSuccess() {
                if (continuation.isActive) {
                    if (boundary.isClosed) continuation.resumeWithException(RemoteRpcException("RTC_CLOSED")) else continuation.resume(Unit)
                }
            }
            override fun onSetFailure(error: String) { if (continuation.isActive) continuation.resumeWithException(RemoteRpcException("RTC_SDP_FAILED")) }
            override fun onCreateSuccess(value: SessionDescription) = Unit
            override fun onCreateFailure(error: String) = Unit
        }
        boundary.native { if (local) peer.setLocalDescription(observer, value) else peer.setRemoteDescription(observer, value) }
    }
    override fun close() {
        boundary.close()
    }

    private fun onClosing() {
        diagnostics.onClosing()
        prefetchRoute?.close()
        transportObserver.close()
        opened.completeExceptionally(RemoteRpcException("RTC_CLOSED"))
        val owned = synchronized(channelLock) { transport }
        owned?.close()
    }

    private fun disposeChannel(channel: DataChannel) {
        channelTasks.execute { try { channel.close() } finally { channel.dispose() } }
    }

    private fun cleanupNative() {
        nativeReady.await()
        try {
            val port = synchronized(channelLock) { ownedPort }
            port?.closeAndAwaitRelease()
        } finally {
            try { if (::peer.isInitialized) peer.close() } finally {
                // Peer.close 停止原生观察者。在同一队列的尾部释放工厂，以等待已经移交的迟到通道。
                channelTasks.execute {
                    try { if (::peer.isInitialized) peer.dispose() } finally { if (::factory.isInitialized) factory.dispose() }
                }
            }
        }
    }

    companion object {
        private val factoryLock = Any()
        private var initialized = false
    }
}

/** 从统计快照读取已选候选对，无法确认实际路由时沿用选路未就绪的错误码。 */
internal fun readSelectedIceTransport(
    report: RTCStatsReport,
    requireSelectedPair: Boolean = false,
    validateLocal: (RTCStats?) -> Unit = {},
): String {
    val statsById = report.statsMap
    val stats = statsById.values
    val selectedId = stats.firstOrNull { it.type == "transport" }?.members?.get("selectedCandidatePairId") as? String
    val pair = selectedId?.let(statsById::get)
        ?: (if (requireSelectedPair) null else stats.firstOrNull(RTCStats::isNominatedPair))
        ?: throw RemoteRpcException("RTC_SELECTED_PAIR_UNAVAILABLE")
    fun candidate(idField: String): RTCStats? = (pair.members[idField] as? String)?.let(statsById::get)
    val local = candidate("localCandidateId")
    validateLocal(local)
    return classifyIceCandidatePairTransport(local?.members?.get("candidateType"), candidate("remoteCandidateId")?.members?.get("candidateType"))
        ?: throw RemoteRpcException("RTC_SELECTED_PAIR_UNAVAILABLE")
}

private fun RTCStats.isNominatedPair(): Boolean =
    type == "candidate-pair" && members["state"] == "succeeded" && members["nominated"] == true

private val DIRECT_ICE_CANDIDATE_TYPES = setOf("host", "srflx", "prflx")

/** 单侧中继即可确认 TURN。确认直连需要两侧均为已知的直连候选类型。 */
internal fun classifyIceCandidatePairTransport(localCandidateType: Any?, remoteCandidateType: Any?): String? {
    fun normalize(raw: Any?): String? = (raw as? String)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val local = normalize(localCandidateType)
    val remote = normalize(remoteCandidateType)
    return when {
        local == "relay" || remote == "relay" -> "turn"
        local == "host" && remote == "host" -> "lan"
        local in DIRECT_ICE_CANDIDATE_TYPES && remote in DIRECT_ICE_CANDIDATE_TYPES -> "p2p"
        else -> null
    }
}
