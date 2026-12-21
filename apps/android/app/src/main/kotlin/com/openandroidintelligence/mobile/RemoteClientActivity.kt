package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.ports.SEND_RECOVERY_MS
import kotlinx.coroutines.Job

/** 首次进入后台后，只有当前用户工作能延长 Client 使用期。自动重连自身不计入。 */
internal class RemoteClientActivity(
    private val account: RemoteAccountConnection,
    private val hasWork: () -> Boolean,
    private val pending: () -> List<Job>,
) {
    private var background = false
    private val observed = mutableSetOf<Job>()

    @Synchronized
    fun visible() {
        background = false
        account.setClientWorkEnabled(true)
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
        account.setClientWorkEnabled(account.standbyActive.value || hasWork() || jobs.isNotEmpty())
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

internal fun AgentConnectionState.withConnectedWorkspace(busy: Boolean = this.busy) = copy(
    phase = AgentConnectionPhase.CONNECTED, offlineConfirmed = false,
    reconnectingInPlace = false, busy = busy, errorCode = null,
)

internal fun recoveryWindow(code: String, enabled: Boolean): Long =
    if (enabled && code in recoverableTransportFailures) SEND_RECOVERY_MS else 0L

private val recoverableTransportFailures = setOf(
    "NETWORK_LOST", "TRANSPORT_CLOSED", "HEARTBEAT_TIMEOUT", "CONNECTION_FAILED",
    "CONNECTION_REPLACED", "SERVER_SHUTDOWN", "RTC_CLOSED", "RTC_FAILED", "WS_CLOSED",
)
