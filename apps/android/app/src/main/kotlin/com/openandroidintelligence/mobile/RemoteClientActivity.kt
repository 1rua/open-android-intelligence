package com.openandroidintelligence.mobile

import android.os.SystemClock
import android.util.Log
import com.openandroidintelligence.conversation.ports.SEND_RECOVERY_MS
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import kotlinx.coroutines.Job

/** 进入后台后只保留用户工作和已授权待命需要的 Client。自动重连自身不计入。 */
internal class RemoteClientActivity(
    private val account: RemoteAccountConnection,
    private val hasWork: () -> Boolean,
    private val pending: () -> List<Job>,
) {
    private var background = false
    private val observed = mutableSetOf<Job>()
    private data class StandbyTakeover(val account: RemoteActiveAccount, val deadline: Long, val exempt: () -> Boolean)
    private var takeover: StandbyTakeover? = null

    /** 已受理的启动请求可以短时保留已有连接，手机控制仍须等待服务接管。 */
    @Synchronized
    fun standbyRequested(exempt: () -> Boolean) {
        val owner = account.account.value ?: return
        if (takeover != null || account.state.value != RemoteAccountConnectionState.CONNECTED ||
            !account.clientWorkEnabled || !account.hostStandbyEnabled.value || !exempt()
        ) return
        takeover = StandbyTakeover(owner, SystemClock.elapsedRealtime() + STANDBY_TAKEOVER_TIMEOUT_MS, exempt)
        Log.i(STANDBY_LOG, "STANDBY_CLIENT_RETAINED")
        refresh()
    }

    @Synchronized
    fun standbyRequestFinished() {
        if (takeover != null) Log.i(STANDBY_LOG, "STANDBY_CLIENT_RELEASED")
        takeover = null
        refresh()
    }

    private fun retainingStandbyConnection(): Boolean {
        val pending = takeover ?: return false
        return account.account.value == pending.account && account.hostStandbyEnabled.value &&
            account.clientFailureSnapshot.value == null && account.clientWorkEnabled &&
            SystemClock.elapsedRealtime() < pending.deadline && pending.exempt()
    }

    @Synchronized
    fun visible(): Boolean {
        val resumed = background
        background = false
        account.setClientWorkEnabled(true)
        return resumed
    }

    @Synchronized
    fun idle() {
        background = true
        refresh()
    }

    @Synchronized
    fun refresh() {
        if (!background) return
        val jobs = pending().filter { it.isActive }
        account.setClientWorkEnabled(account.standbyActive.value || retainingStandbyConnection() || hasWork() || jobs.isNotEmpty())
        jobs.filter { observed.add(it) }.forEach { job ->
            job.invokeOnCompletion {
                synchronized(this) { observed.remove(job) }
                refresh()
            }
        }
    }
}

internal fun AgentConnectionState.shouldRecoverAfterNetworkChange(
    pendingLoss: Boolean, online: Boolean, connecting: Boolean,
): Boolean = when (phase) {
    AgentConnectionPhase.CONNECTING -> !connecting && (pendingLoss || !online)
    AgentConnectionPhase.CONNECTED -> pendingLoss || !online
    AgentConnectionPhase.OFFLINE -> true
    AgentConnectionPhase.RECONNECTING -> pendingLoss || !reconnectingInPlace
    AgentConnectionPhase.AUTH_REVOKED, AgentConnectionPhase.DISCONNECTED -> false
}

/** 发布已挂载的工作区时清除旧失联记录，即使交接前后的阶段都为已连接。 */
internal fun AgentConnectionState.withConnectedWorkspace(busy: Boolean = this.busy) = copy(
    phase = AgentConnectionPhase.CONNECTED, offlineConfirmed = false,
    reconnectingInPlace = false, busy = busy, errorCode = null,
    dataLossStartedAtMs = null, dataLossReason = null,
)

/** 本地暂存发送与横幅共用五秒预算，探测与重试消耗的时间不能重复计入。 */
internal fun RemoteRuntime.recoveryWindow(code: String): Long {
    if (!foreground || code !in recoverableTransportFailures) return 0L
    val since = agentConnection.value.dataLossStartedAtMs ?: return SEND_RECOVERY_MS
    return (SEND_RECOVERY_MS - (workbenchElapsedRealtime() - since)).coerceIn(0L, SEND_RECOVERY_MS)
}

private val recoverableTransportFailures = setOf(
    "NETWORK_LOST", "TRANSPORT_CLOSED", "HEARTBEAT_TIMEOUT", "CONNECTION_FAILED",
    "CONNECTION_REPLACED", "SERVER_SHUTDOWN", "RTC_CLOSED", "RTC_FAILED", "WS_CLOSED",
)
