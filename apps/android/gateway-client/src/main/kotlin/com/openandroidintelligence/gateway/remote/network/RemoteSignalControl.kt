package com.openandroidintelligence.gateway.remote.network

import android.os.SystemClock
import android.util.Log
import com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.protocol.RemoteBase64Url
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlFrame
import com.openandroidintelligence.gateway.remote.runtime.RemoteHostControl
import com.openandroidintelligence.gateway.remote.runtime.optionalText
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import com.openandroidintelligence.gateway.remote.runtime.value
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal val transportPreference = listOf("lan", "p2p", "turn", "relay")

// 与上游 v0.6.11 gateway.ts 的设备对候选数和链接总数保持一致。
internal const val MAX_HOST_CANDIDATES_PER_CLIENT = 3
internal const val MAX_HOST_LINKS = 256

// 尚未收到选路或握手帧时，隧道内的局部超时尚未启动。按上游建链期限回收。
internal fun CoroutineScope.startHostCandidateTimeout(expire: suspend () -> Unit) = launch {
    delay(30_000)
    runSignalOperation(onFailure = { logRtcFailure("CONNECTION_CLEANUP_FAILED", it) }) { expire() }
}

internal suspend fun acceptHostCandidate(
    payload: JsonValue.JObject,
    authorizePeer: suspend (String, RemoteRole) -> RemoteAuthorizedPeer,
    sendControl: (String, JsonValue.JObject) -> Unit,
    create: (String, RemoteAuthorizedPeer) -> Unit,
) {
    val connectionId = payload.requiredText("connectionId")
    runSignalOperation(onFailure = {
        sendControl("connect.rejected", obj("connectionId" to connectionId, "code" to rejectionCode(it)))
    }) {
        val peer = authorizePeer(payload.requiredText("clientDeviceId"), RemoteRole.CLIENT)
        val key = payload.requiredText("clientIdentityKey")
        if (payload.requiredText("authorization") != "account" || !peer.publicKey.contentEquals(RemoteBase64Url.decode(key))) {
            throw RemoteRpcException("PEER_IDENTITY_MISMATCH")
        }
        create(connectionId, peer)
        sendControl("connect.accepted", obj("connectionId" to connectionId))
    }
}

private fun rejectionCode(failure: Exception): String {
    val code = (failure as? RemoteRpcException)?.let { safeRoleErrorCode(it.code, "PEER_AUTHORIZATION_FAILED") }
        ?: "PEER_AUTHORIZATION_FAILED"
    Log.w(RemoteHostControl.TAG, "PEER_AUTHORIZATION $code")
    // 对端只接收可采取行动的固定分类，手机的凭据错误不离开本机。
    return when (code) {
        "PEER_IDENTITY_MISMATCH", "MEMBERSHIP_REQUIRED" -> code
        "DEVICE_NOT_FOUND", "PERMISSION_DENIED", "DEVICE_OWNERSHIP_REQUIRED" -> "MEMBERSHIP_REQUIRED"
        else -> "CONNECTION_FAILED"
    }
}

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
    observe: (Boolean) -> Unit,
    ping: () -> Unit,
) = runSignalOperation(onFailure = { failure ->
    logRtcFailure("CONTROL_HEARTBEAT_FAILED", failure)
    fail((failure as? RemoteRpcException)?.code ?: "TRANSPORT_CLOSED")
}) {
    while (currentCoroutineContext().isActive && isOpen()) {
        delay(interval)
        val timedOut = SystemClock.elapsedRealtime() - lastReceived() >= maxOf(15_000L, interval * 3)
        observe(timedOut)
        if (timedOut) {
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

internal fun JsonValue.JObject.preferredTransports(): List<String> =
    (fields.firstOrNull { it.first == "preferredTransports" }?.second as? JsonValue.JArray)
        ?.items?.mapNotNull { (it as? JsonValue.JString)?.value } ?: transportPreference

internal suspend fun dispatchControlFrame(
    frame: RemoteControlFrame,
    role: RemoteRole,
    handle: suspend (RemoteControlFrame) -> Unit,
    closeTunnel: (String, String) -> Unit,
) {
    runCatching { handle(frame) }.onFailure { failure ->
        if (failure !is Exception) throw failure
        currentCoroutineContext().ensureActive()
        val id = frame.payload.optionalText("connectionId")
        if (role != RemoteRole.HOST || id == null) throw failure
        // 已认证客户端的坏隧道不能终止其他客户端，迟到旧连接也只丢弃自身。
        runCatching { closeTunnel(id, (failure as? RemoteRpcException)?.code ?: "INVALID_MESSAGE") }
            .onFailure { error ->
                if (error !is Exception) throw error
                currentCoroutineContext().ensureActive()
                Log.e("RemoteSignalService", "CONNECTION_CLEANUP_FAILED")
            }
    }
}
