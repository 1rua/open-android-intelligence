package com.openandroidintelligence.mobile.phone.transport

import android.os.SystemClock
import android.util.Log
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.mobile.runWorkspaceOperation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** 仅在已获准探测时运行，空闲时为五秒内的发现和回执各留出通信时间。 */
internal class PhoneProbeSchedule(
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) {
    private var activeUntil = 0L
    private var unavailable: String? = null

    suspend fun collect(probe: suspend () -> Boolean) {
        while (currentCoroutineContext().isActive) {
            val pause = runWorkspaceOperation(onFailure = ::probeFailed) {
                if (probe()) activeUntil = elapsed() + 30_000L
                unavailable = null
                interval()
            }
            delay(pause)
        }
    }

    private fun interval() = if (elapsed() < activeUntil) 1_000L else 2_000L

    private fun probeFailed(failure: Throwable): Long {
        val code = (failure as? RemoteRpcException)?.code
        if (code == "LOOPBACK_UNAVAILABLE") {
            unavailable = null
            return interval()
        }
        val denied = code == "LOOPBACK_PORT_DENIED" || code == "METHOD_NOT_FOUND" || code == "CAPABILITY_NOT_SUPPORTED"
        val reason = if (denied) "LOOPBACK_ACCESS_UNAVAILABLE" else "PHONE_PROBE_FAILED"
        if (unavailable != reason) Log.w(PHONE_LOG, reason)
        unavailable = reason
        return if (denied) 60_000L else interval()
    }
}
