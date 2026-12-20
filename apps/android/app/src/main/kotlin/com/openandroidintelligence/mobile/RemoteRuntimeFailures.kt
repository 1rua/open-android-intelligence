package com.openandroidintelligence.mobile

import android.database.sqlite.SQLiteException
import android.util.Log
import com.openandroidintelligence.conversation.data.remote.RemoteSessionException
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectReason
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectResult
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

internal fun networkReconnectReason(routeChanged: Boolean): ReconnectReason =
    if (routeChanged) ReconnectReason.NETWORK_ROUTE_CHANGED else ReconnectReason.NETWORK_AVAILABLE

/** 保留诊断所需的固定分类，业务错误与界面文案由原调用链处理。 */
internal fun reconnectFailure(failure: Exception): ReconnectResult = when (failure) {
    is TimeoutCancellationException -> ReconnectResult.TIMEOUT
    is CancellationException -> ReconnectResult.CANCELLED
    is RemoteRpcException -> if (failure.localTransportTimedOut) ReconnectResult.TIMEOUT else reconnectCode(failure.code)
    is RemoteSessionException -> reconnectCode(failure.code)
    else -> ReconnectResult.FAILED
}

private fun reconnectCode(code: String): ReconnectResult = when (code) {
    "TIMEOUT", "CONNECT_TIMEOUT", "HELLO_TIMEOUT", "DATA_CHANNEL_TIMEOUT", "REQUEST_TIMEOUT",
    "RPC_TIMEOUT", "HEARTBEAT_TIMEOUT", "RTC_CONNECT_TIMEOUT", "NOISE_HANDSHAKE_TIMEOUT" -> ReconnectResult.TIMEOUT
    "TRANSPORT_CLOSED", "RTC_CLOSED", "WS_CLOSED", "CONNECTION_REPLACED" -> ReconnectResult.TRANSPORT_CLOSED
    "NETWORK_UNREACHABLE", "HOST_UNAVAILABLE", "HOST_OFFLINE", "DEVICE_NOT_ONLINE", "PEER_OFFLINE" ->
        ReconnectResult.UNAVAILABLE
    else -> ReconnectResult.FAILED
}

/** 将已知的远程调用与工作区存储失败交由调用方更新状态。 */
internal inline fun <T> runWorkspaceOperation(onFailure: (Throwable) -> T, block: () -> T): T =
    captureWorkspaceStorageFailure { captureWorkspaceRequestFailure(block) }.getOrElse(onFailure)

private inline fun <T> captureWorkspaceRequestFailure(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (failure: TimeoutCancellationException) {
    Result.failure(failure)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IllegalStateException) {
    // RPC 和会话异常均继承此类型，原始对象保留协议错误码。
    Result.failure(failure)
} catch (failure: IllegalArgumentException) {
    Result.failure(failure)
} catch (failure: ArithmeticException) {
    Result.failure(failure)
} catch (failure: NoSuchElementException) {
    // Harness 的工作区流可能在基线到达前正常结束。
    Result.failure(failure)
} catch (failure: IOException) {
    Result.failure(failure)
}

private inline fun <T> captureWorkspaceStorageFailure(block: () -> Result<T>): Result<T> = try {
    block()
} catch (failure: GeneralSecurityException) {
    Result.failure(failure)
} catch (failure: ProviderException) {
    // Android Keystore 生成密钥时可报告提供方故障。
    Result.failure(failure)
} catch (failure: SecurityException) {
    Result.failure(failure)
} catch (failure: SQLiteException) {
    Result.failure(failure)
} catch (failure: ClassCastException) {
    // 偏好设置中旧值的类型可能与当前读取类型不匹配。
    Result.failure(failure)
}

/** 所有句柄都尝试释放后，优先传播协程取消，并附上其他已知失败。 */
internal class RemoteWorkspaceCleanup {
    private var firstFailure: Throwable? = null

    inline fun close(action: () -> Unit) {
        try {
            runWorkspaceOperation(onFailure = { remember(it) }, block = action)
        } catch (cancelled: CancellationException) {
            remember(cancelled)
        }
    }

    fun remember(failure: Throwable) {
        val first = firstFailure
        when {
            first == null -> firstFailure = failure
            first === failure -> Unit
            failure is CancellationException && first !is CancellationException -> {
                failure.addSuppressed(first)
                firstFailure = failure
            }
            else -> first.addSuppressed(failure)
        }
    }

    fun throwIfFailed() {
        firstFailure?.let { throw it }
    }

    fun logFailureOrThrowCancellation(code: String) {
        val failure = firstFailure ?: return
        logRecoverableWorkspaceCleanupFailure(code, failure)
    }
}

internal inline fun logWorkspaceCleanupFailure(code: String, action: () -> Unit) {
    runWorkspaceOperation(onFailure = { logRecoverableWorkspaceCleanupFailure(code, it) }, block = action)
}

internal fun logRecoverableWorkspaceCleanupFailure(code: String, failure: Throwable) {
    if (failure is CancellationException) throw failure
    logRemoteRuntimeFailure(code, failure)
}

/** 远端异常和存储异常可能携带会话正文或文件位置，只记录固定事件和异常类型。 */
internal fun logRemoteRuntimeFailure(code: String, failure: Throwable) {
    Log.w("RemoteRuntime", code + ":" + failure.javaClass.simpleName)
}

internal inline fun logManualReconnectCleanupFailure(code: String, action: () -> Unit) {
    runWorkspaceOperation(onFailure = {
        if (it is CancellationException) throw it
        Log.w("RemoteRuntime", code)
        Unit
    }, block = action)
}

/** 目录不可达时仍可直连已选主机。只保留固定阶段，不输出请求或异常正文。 */
internal inline fun refreshRecoveryDirectory(generation: Long, refresh: () -> Unit) {
    runWorkspaceOperation(onFailure = {
        GatewayLog.connectionEvent("WORKBENCH_DIRECTORY_REFRESH", generation, "DIRECTORY",
            result = if (it is TimeoutCancellationException) "TIMEOUT" else "FAILED")
    }, block = refresh)
}
