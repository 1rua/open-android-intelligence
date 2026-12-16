package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.runtime.RemoteReconnectPolicy
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectReason
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 单次重连失败由独立的协程组隔离，避免取消其他应用工作。 */
internal class RemoteRuntimeReconnectWorker(
    private val owner: CoroutineScope,
    recoveryPolicy: ConnectionRecoveryPolicy,
    private val random: () -> Double,
    private val wait: suspend (Long) -> Unit,
) {
    private val ownership = Any()
    @Volatile private var supervisor: CompletableJob? = null
    @Volatile private var worker: CoroutineScope? = null
    @Volatile private var backgroundConnection: BackgroundConnectionKey? = null
    var loop: Job? = null
        private set
    private val policy by lazy {
        val initial = recoveryPolicy.backgroundReconnectInitialDelayMillis.coerceAtLeast(1L)
        RemoteReconnectPolicy(
            initialDelayMs = initial,
            maxDelayMs = recoveryPolicy.backgroundReconnectMaxDelayMillis.coerceAtLeast(initial),
            jitterRatio = recoveryPolicy.backgroundReconnectJitterRatio,
        )
    }

    fun scope(): CoroutineScope = synchronized(ownership) {
        worker?.takeIf { supervisor?.isActive == true } ?: run {
            val active = SupervisorJob(owner.coroutineContext[Job])
            supervisor = active
            CoroutineScope(owner.coroutineContext + active).also { worker = it }
        }
    }

    fun startLoop(eligible: () -> Boolean, attemptReconnect: suspend () -> Boolean) {
        loop?.cancel()
        loop = scope().launch {
            var attempt = 0
            while (isActive && eligible()) {
                wait(policy.delayMs(attempt++, random))
                if (!isActive || !eligible() || !attemptReconnect()) break
            }
        }
    }

    /** 已开始的数据面恢复可以接住例行唤醒，换路和控制面变更仍走即时恢复入口。 */
    fun canContinueBackgroundConnection(reason: ReconnectReason, current: () -> BackgroundConnectionKey): Boolean = when (reason) {
        ReconnectReason.NETWORK_AVAILABLE, ReconnectReason.HOST_ONLINE,
        ReconnectReason.APP_FOREGROUND, ReconnectReason.ASSISTANT_VISIBLE ->
            backgroundConnection?.let { it == current() } == true
        else -> false
    }

    /** 调用方持有工作区选择锁，此处只登记建连和挂回会话的阶段。 */
    suspend fun connectInBackground(key: BackgroundConnectionKey, connect: suspend () -> Unit) {
        backgroundConnection = key
        try {
            connect()
        } finally {
            backgroundConnection = null
        }
    }

    fun stop(): CompletableJob? {
        val (job, active) = synchronized(ownership) {
            val heldJob = loop.also { loop = null }
            worker = null
            heldJob to supervisor.also { supervisor = null }
        }
        job?.cancel()
        active?.cancel()
        return active
    }
}

internal data class BackgroundConnectionKey(
    val selectionGeneration: Long,
    val networkLossEpoch: Long,
    val controlGeneration: Long,
    val account: RemoteActiveAccount?,
    val workspace: EndpointKey?,
    val threadId: String?,
)

internal sealed interface NetworkLossResult {
    data object Superseded : NetworkLossResult
    data class Handled(val graceTarget: RemoteWorkspace? = null) : NetworkLossResult
}

internal fun AgentConnectionState.permitsImmediateReconnect(startupActive: Boolean, repositoryOnline: Boolean) = when (phase) {
    AgentConnectionPhase.AUTH_REVOKED, AgentConnectionPhase.DISCONNECTED -> false
    AgentConnectionPhase.CONNECTING -> !busy && !startupActive
    AgentConnectionPhase.CONNECTED -> !repositoryOnline
    AgentConnectionPhase.RECONNECTING, AgentConnectionPhase.OFFLINE -> true
}
