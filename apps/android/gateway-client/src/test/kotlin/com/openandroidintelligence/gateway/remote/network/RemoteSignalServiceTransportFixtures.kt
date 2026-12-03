package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.identity.RemoteTokenPair
import com.openandroidintelligence.gateway.remote.protocol.RemoteConnectionBinding
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlCodec
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlFrame
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.remote.transport.RtcChannelIdentity
import com.openandroidintelligence.gateway.remote.transport.RtcChannelState
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelPort
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelTransport
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals

internal object RemoteSignalTestFrames {
    fun token() = RemoteTokenPair(
        "a".repeat(16), System.currentTimeMillis() + 60_000,
        "r".repeat(16), System.currentTimeMillis() + 600_000,
    )
    fun control(type: String, payload: JsonValue.JObject) =
        RemoteControlCodec.create(type, payload, UUID.randomUUID().toString(), System.currentTimeMillis())
    fun text(frame: RemoteControlFrame) = RemoteControlCodec.encode(frame).toString(Charsets.UTF_8)
    fun ack(capabilities: List<String> = listOf("transport.relay"), webRtcEnabled: Boolean = false) =
        control("hello.ack", obj(
            "protocol" to 1,
            "serverVersion" to "fixture",
            "connectionSessionId" to "session",
            "heartbeatIntervalMs" to 25_000,
            "maxControlFrameBytes" to 65_536,
            "maxRelayFrameBytes" to 1_048_576,
            "capabilities" to capabilities,
            "webrtcEnabled" to webRtcEnabled,
        ))
}

internal suspend fun awaitTransport(
    activeTransport: StateFlow<*>,
    expected: RemoteTransportType,
) {
    assertEquals(expected, withTimeout(5_000) { activeTransport.first { it == expected } })
}

internal fun tunnelActiveTransport(
    service: RemoteSignalService,
    connectionId: String,
): StateFlow<*> {
    val tunnels = RemoteSignalService::class.java.getDeclaredField("tunnels").apply { isAccessible = true }
    val tunnel = requireNotNull((tunnels.get(service) as Map<*, *>)[connectionId]) { "测试隧道尚未创建" }
    val getter = requireNotNull(tunnel.javaClass.methods.firstOrNull {
        it.name == "getActiveTransport" && it.parameterCount == 0
    }) { "测试隧道未暴露 activeTransport" }
    return getter.invoke(tunnel) as StateFlow<*>
}

internal fun testRtcCarrier(
    binding: RemoteConnectionBinding,
    generation: Long,
    parent: CoroutineScope,
): RtcDataChannelTransport {
    val identity = RtcChannelIdentity(binding, generation)
    val port = ControllableRtcPort(identity)
    val carrier = RtcDataChannelTransport(identity, port, parent)
    port.open()
    return carrier
}

internal enum class TestRtcSelectionFailure { NONE, ERROR, TIMEOUT }

internal class ControllableRtcPeer(
    private val carrier: RtcDataChannelTransport,
    private val selectedPath: String?,
    private val selectionFailure: TestRtcSelectionFailure,
    observedInitial: RemoteTransportType?,
) : RemoteRtcPeerSession {
    private val mutableObserved = MutableStateFlow(observedInitial)
    override val observedTransport: StateFlow<RemoteTransportType?> = mutableObserved.asStateFlow()

    override suspend fun initiate(): RtcDataChannelTransport = carrier
    override suspend fun acceptOffer(sdp: String) = Unit
    override suspend fun acceptAnswer(sdp: String) = Unit
    override fun acceptIce(value: JsonValue.JObject) = Unit

    override suspend fun selectedTransport(): String = when (selectionFailure) {
        TestRtcSelectionFailure.NONE -> checkNotNull(selectedPath) { "测试夹具缺少选路结果" }
        TestRtcSelectionFailure.ERROR -> throw RemoteRpcException("RTC_SELECTED_PAIR_UNAVAILABLE")
        TestRtcSelectionFailure.TIMEOUT -> withTimeout(1) { awaitCancellation() }
    }

    override suspend fun awaitOpen(): RtcDataChannelTransport = carrier
    override fun close() { carrier.close() }
    fun emit(transport: RemoteTransportType?) { mutableObserved.value = transport }
}

internal class ControllableRtcPort(override val identity: RtcChannelIdentity) : RtcDataChannelPort {
    override val label = "dsh"
    override var state = RtcChannelState.CONNECTING
        private set
    override val bufferedAmount = 0L
    private var observer: RtcDataChannelPort.Observer? = null
    override fun observe(observer: RtcDataChannelPort.Observer?) { this.observer = observer }
    override fun sendBinary(bytes: ByteArray) = error("本用例仅读写控制信令")
    override fun close() { state = RtcChannelState.CLOSED }
    fun open() {
        state = RtcChannelState.OPEN
        observer?.onStateChanged(identity, state)
    }
}
