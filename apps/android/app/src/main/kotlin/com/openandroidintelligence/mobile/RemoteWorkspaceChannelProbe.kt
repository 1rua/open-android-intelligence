package com.openandroidintelligence.mobile

import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun isReusableChannel(existing: RemoteRpcChannel): Boolean = try {
    // 只读验证超时即使已发出也不能证明通道可用。与网络回调使用同一有界确认。
    existing.confirmReachable()
} catch (failure: TimeoutCancellationException) {
    recordChannelProbeFailure(failure)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IllegalStateException) {
    recordChannelProbeFailure(failure)
} catch (failure: IllegalArgumentException) {
    recordChannelProbeFailure(failure)
}

internal fun RemoteRpcException.canReplaceProbedChannel(): Boolean =
    deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT && code != "RATE_LIMITED"

private suspend fun recordChannelProbeFailure(failure: Exception): Boolean {
    currentCoroutineContext().ensureActive()
    logRemoteRuntimeFailure("WORKSPACE_CHANNEL_PROBE_FAILED", failure)
    return false
}
