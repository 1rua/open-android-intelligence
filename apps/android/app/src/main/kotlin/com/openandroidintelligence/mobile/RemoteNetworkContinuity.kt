package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.ports.SEND_RECOVERY_MS
import android.content.Context
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch

/** 系统的默认网络与 RTC 选中的路径可以不同。只对当前在线的工作台或待命通道延迟确认。 */
internal class RemoteNetworkContinuity(
    private val scope: CoroutineScope,
    private val wait: suspend (Long) -> Unit,
    private val channel: () -> RemoteRpcChannel?,
    private val controller: () -> WorkbenchController?,
    private val lost: () -> Unit,
    private val available: (Boolean) -> Unit,
) {
    private class Pending(val connection: RemoteRpcChannel, val workbench: WorkbenchController?) {
        var job: Job? = null
        var checking = false
    }
    private var pending: Pending? = null

    fun monitor(context: Context) = GatewayNetworkMonitor(
        context = context,
        onAvailable = { available(false) },
        onLost = ::onLoss,
        onRouteChanged = { onRoute(false) },
        onDefaultChanged = { onRoute(true) },
    )

    @Synchronized
    private fun onLoss() {
        pending?.job?.cancel()
        pending = null
        val current = channel() ?: return lost()
        val target = Pending(current, controller())
        pending = target
        target.workbench?.setRemoteConversationOnline(false, SEND_RECOVERY_MS)
        trace(current, "LOST", "WAITING")
        schedule(target) {
            wait(LOSS_CONFIRM_MS)
            finish(target, responding = false, online = false)
        }
    }

    @Synchronized
    private fun onRoute(changedDefault: Boolean) {
        val current = channel()
        val previous = pending
        if (previous?.checking == true && previous.connection === current && !changedDefault) return
        if (current == null || previous == null && !changedDefault) {
            previous?.job?.cancel()
            pending = null
            return available(true)
        }
        previous?.job?.cancel()
        val target = Pending(current, controller())
        pending = target
        target.checking = true
        if (previous?.connection !== current) target.workbench?.setRemoteConversationOnline(false, SEND_RECOVERY_MS)
        trace(current, "NETWORK_ROUTE_CHANGED", "PROBE")
        schedule(target) {
            finish(target, responding = responds(current), online = true)
        }
    }

    private fun schedule(target: Pending, block: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        target.job = job
        job.start()
    }

    @Synchronized
    private fun finish(target: Pending, responding: Boolean, online: Boolean) {
        if (pending !== target) return
        pending = null
        val current = channel()
        if (target.connection === current && controller() === target.workbench) {
            if (responding) {
                trace(current, "NETWORK_ROUTE_CHANGED", "RESTORED")
                target.workbench?.setRemoteConversationOnline(true)
            } else {
                trace(current, if (online) "NETWORK_ROUTE_CHANGED" else "LOST", "FAILED")
                lost()
            }
        }
        if (online) available(true)
    }

    private suspend fun responds(current: RemoteRpcChannel): Boolean = try {
        current.invoke("harness.transport.describe", JsonValue.JObject(emptyList()), timeoutMs = PROBE_MS)
        true
    } catch (failure: RemoteRpcException) {
        // 认证后的业务拒绝也说明链路可达。队列限流不能当成物理断线。
        failure.origin == RemoteRpcFailureOrigin.REMOTE || failure.code == "RATE_LIMITED"
    } catch (failure: TimeoutCancellationException) {
        failedProbe(current, failure)
    } catch (failure: IOException) {
        failedProbe(current, failure)
    }

    private fun failedProbe(current: RemoteRpcChannel, failure: Exception): Boolean {
        trace(current, "NETWORK_ROUTE_CHANGED", if (failure is TimeoutCancellationException) "TIMEOUT" else "FAILED")
        return false
    }

    private fun trace(current: RemoteRpcChannel, reason: String, result: String) =
        GatewayLog.connectionEvent("NETWORK_CONFIRMATION", current.scope.generation, reason, result = result)

    private companion object {
        const val LOSS_CONFIRM_MS = 1_000L
        const val PROBE_MS = 500L
    }
}
