package com.openandroidintelligence.gateway.remote.network

import android.os.SystemClock
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlFrame
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import com.openandroidintelligence.gateway.remote.runtime.value
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

internal val transportPreference = listOf("lan", "p2p", "turn", "relay")

internal fun readSignalCapabilities(payload: JsonValue.JObject, offered: Set<String>): Set<String> {
    val capabilities = payload.fields.firstOrNull { it.first == "capabilities" }?.second as? JsonValue.JArray
    val negotiated = capabilities?.items?.map {
        (it as? JsonValue.JString)?.value ?: throw RemoteRpcException("INVALID_MESSAGE")
    }?.toSet() ?: setOf("transport.relay")
    if (!offered.containsAll(negotiated) || transportPreference.none { "transport.$it" in negotiated }) {
        throw RemoteRpcException("UNSUPPORTED_VERSION")
    }
    return negotiated
}

internal suspend fun runSignalHeartbeat(
    interval: Long,
    lastReceived: () -> Long,
    isOpen: () -> Boolean,
    fail: (String) -> Unit,
    ping: () -> Unit,
) = runSignalOperation(onFailure = { failure ->
    logRtcFailure("CONTROL_HEARTBEAT_FAILED", failure)
    fail((failure as? RemoteRpcException)?.code ?: "TRANSPORT_CLOSED")
}) {
    while (currentCoroutineContext().isActive && isOpen()) {
        delay(interval)
        if (SystemClock.elapsedRealtime() - lastReceived() >= maxOf(15_000L, interval * 3)) {
            fail("HEARTBEAT_TIMEOUT")
            break
        }
        ping()
    }
}

internal suspend inline fun runSignalOperation(onFailure: (Exception) -> Unit, operation: () -> Unit) {
    try {
        operation()
    } catch (failure: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        onFailure(failure)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        onFailure(failure)
    } catch (failure: IllegalArgumentException) {
        onFailure(failure)
    } catch (failure: IOException) {
        onFailure(failure)
    } catch (failure: GeneralSecurityException) {
        onFailure(failure)
    }
}

/** Relay 数据面沿用已选信令来源的传输安全边界。 */
internal fun validateRelayEndpoint(endpoint: String, origin: String) {
    val uri = java.net.URI(endpoint)
    if (uri.scheme !in setOf("wss", "ws") || uri.host == null || uri.userInfo != null || uri.fragment != null || uri.query != null ||
        origin.startsWith("https:") && uri.scheme != "wss") throw RemoteRpcException("RELAY_ENDPOINT_INVALID")
}

internal fun validateRelayReady(frame: RemoteControlFrame, id: String, assignment: JsonValue.JObject) {
    if (frame.type != "relay.ready" || frame.payload.requiredText("connectionId") != id ||
        assignment.fields.firstOrNull { it.first == "relayEpoch" }?.second?.let { frame.payload.value("epoch") != it } == true) {
        throw RemoteRpcException("RELAY_BINDING_MISMATCH")
    }
}
