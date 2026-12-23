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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 系统的默认网络与 RTC 选中的路径可以不同。只对当前在线的工作台或待命通道延迟确认。 */
internal class RemoteNetworkContinuity(
    private val scope: CoroutineScope,
    private val wait: suspend (Long) -> Unit,
    private val channel: () -> RemoteRpcChannel?,
    private val controller: () -> WorkbenchController?,
    private val lost: (checked: RemoteRpcChannel?, defaultLost: Boolean) -> Unit,
    private val available: (Boolean) -> Unit,
    private val elapsed: () -> Long,
) {
    private class Pending(val connection: RemoteRpcChannel, val workbench: WorkbenchController?, val since: Long) {
        var job: Job? = null
        var checking = false
    }
    @Volatile private var pending: Pending? = null

    /** 同一通道上的连续网络回调和实际关闭共用首次中断的时刻。 */
    fun checkingSince(connection: RemoteRpcChannel?): Long? =
        pending?.takeIf { it.connection === connection }?.since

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
        val current = channel() ?: run {
            pending = null
            return lost(null, true)
        }
        val target = Pending(current, controller(), checkingSince(current) ?: elapsed())
        pending = target
        target.workbench?.setRemoteConversationOnline(false, SEND_RECOVERY_MS)
        trace(current, "LOST", "WAITING")
        schedule(target) {
            wait(LOSS_CONFIRM_MS)
            // 默认网络消失时，已在使用的局域网路径仍可能可以收发。
            finish(target, responding = current.confirmReachable(), online = false)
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
        val target = Pending(current, controller(), checkingSince(current) ?: elapsed())
        pending = target
        target.checking = true
        if (previous?.connection !== current) target.workbench?.setRemoteConversationOnline(false, SEND_RECOVERY_MS)
        trace(current, "NETWORK_ROUTE_CHANGED", "PROBE")
        schedule(target) {
            finish(target, responding = current.confirmReachable(), online = true)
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
        val reason = if (online) "NETWORK_ROUTE_CHANGED" else "LOST"
        // 通道由新工作区接管后仍须处理真实失联，成功结果则只能恢复原控制器。
        if (!responding) {
            trace(target.connection, reason, "FAILED")
            lost(target.connection, !online)
        } else if (target.connection === channel() && controller() === target.workbench) {
            trace(target.connection, reason, "RESTORED")
            target.workbench?.setRemoteConversationOnline(true)
        }
        if (pending === target) pending = null
        if (online) available(true)
    }

    private fun trace(current: RemoteRpcChannel, reason: String, result: String) =
        GatewayLog.connectionEvent("NETWORK_CONFIRMATION", current.scope.generation, reason, result = result)

    private companion object {
        const val LOSS_CONFIRM_MS = 1_000L
    }
}

/** 网络回调、主动刷新和手机待命共用已认证的只读请求。单次迟到允许再确认一次。 */
internal suspend fun RemoteRpcChannel.confirmReachable(): Boolean {
    repeat(2) {
        val response = withTimeoutOrNull(PROBE_MS) { probeOnce() }
        if (response != null) return response
        GatewayLog.connectionEvent("NETWORK_CONFIRMATION", scope.generation, "PROBE", result = "TIMEOUT")
    }
    return false
}

// 业务拒绝已证明对端可达，本地限流也不构成拆线依据。只有超时需要二次确认。
private suspend fun RemoteRpcChannel.probeOnce(): Boolean? = try {
    invoke("harness.transport.describe", JsonValue.JObject(emptyList()), timeoutMs = PROBE_MS)
    true
} catch (failure: RemoteRpcException) {
    when {
        failure.origin == RemoteRpcFailureOrigin.REMOTE || failure.code == "RATE_LIMITED" -> true
        failure.code == "RPC_TIMEOUT" -> null
        else -> false
    }
} catch (failure: IOException) {
    logRemoteRuntimeFailure("CHANNEL_PROBE_FAILED", failure)
    false
}

private const val PROBE_MS = 750L
