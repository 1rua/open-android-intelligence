package com.openandroidintelligence.gateway.remote.network

import android.os.SystemClock
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.webrtc.PeerConnection.IceConnectionState

/** 只记录原生状态和已确认的路由类别，候选地址与标识留在 WebRTC 内部。 */
internal class RemoteRtcDiagnostics(private val generation: Long) {
    private val iceState = AtomicReference<IceConnectionState?>()
    private val route = AtomicReference<RemoteTransportType?>()
    private val lastPairLogMs = AtomicLong(Long.MIN_VALUE)

    fun observeIce(state: IceConnectionState) {
        if (iceState.getAndSet(state) != state) {
            GatewayLog.connectionEvent("RTC_ICE_STATE", generation, state.name, result = "observed")
        }
    }

    fun observeSelectedPairChange() {
        if (GatewayLog.sink == null) return
        val now = SystemClock.elapsedRealtime()
        val previous = lastPairLogMs.get()
        if (previous != Long.MIN_VALUE && now - previous < 5_000) return
        if (lastPairLogMs.compareAndSet(previous, now)) {
            GatewayLog.connectionEvent("RTC_SELECTED_PAIR_CHANGED", generation, "NATIVE_CALLBACK", result = "observed")
        }
    }

    fun observeRoute(value: String) {
        val selected = RemoteTransportType.fromWireValue(value) ?: return
        if (selected != RemoteTransportType.RELAY && route.getAndSet(selected) != selected) {
            GatewayLog.connectionEvent("RTC_ROUTE_OBSERVED", generation, selected.name, result = "observed")
        }
    }

    fun onClosing() {
        val reason = when (iceState.get()) {
            IceConnectionState.FAILED -> "ICE_FAILED"
            IceConnectionState.CLOSED -> "ICE_CLOSED"
            else -> "PEER_CLOSE"
        }
        GatewayLog.connectionEvent("RTC_CLOSED", generation, reason, result = "closed")
    }
}
