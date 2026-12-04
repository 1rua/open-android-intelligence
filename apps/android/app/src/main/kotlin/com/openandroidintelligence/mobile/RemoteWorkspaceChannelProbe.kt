package com.openandroidintelligence.mobile

import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun isReusableChannel(existing: RemoteRpcChannel): Boolean = try {
    existing.invoke("harness.transport.describe", JsonValue.JObject(emptyList()))
    true
} catch (failure: RemoteRpcException) {
    if (!failure.canReplaceProbedChannel()) true else recordChannelProbeFailure(failure)
} catch (failure: TimeoutCancellationException) {
    recordChannelProbeFailure(failure)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: java.io.IOException) {
    recordChannelProbeFailure(failure)
} catch (failure: IllegalStateException) {
    recordChannelProbeFailure(failure)
} catch (failure: IllegalArgumentException) {
    recordChannelProbeFailure(failure)
}

internal fun RemoteRpcException.canReplaceProbedChannel(): Boolean =
    deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT && code != "RATE_LIMITED"

private suspend fun recordChannelProbeFailure(failure: Exception): Boolean {
    currentCoroutineContext().ensureActive()
    android.util.Log.w("RemoteRuntime", "WORKSPACE_CHANNEL_PROBE_FAILED", failure)
    return false
}
