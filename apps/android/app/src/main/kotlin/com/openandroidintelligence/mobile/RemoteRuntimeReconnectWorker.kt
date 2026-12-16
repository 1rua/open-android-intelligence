package com.openandroidintelligence.mobile

import com.openandroidintelligence.gateway.remote.runtime.RemoteReconnectPolicy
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
