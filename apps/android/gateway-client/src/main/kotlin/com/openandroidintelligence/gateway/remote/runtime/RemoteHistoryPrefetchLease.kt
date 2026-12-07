package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.network.RemoteSignalService
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/** 临时 Client 和普通 Client 共享连接占用锁，设备条件检查可被前台撤销。 */
internal class RemoteHistoryPrefetchLease(private val selectionLock: Any) {
    @Volatile private var active: Job? = null
    val isHeld: Boolean get() = active != null

    fun cancel() {
        synchronized(selectionLock) { active?.cancel() }
    }

    suspend fun run(
        canAcquire: () -> Boolean,
        stillCurrent: () -> Boolean,
        detach: () -> Pair<RemoteSignalService?, Job?>,
        onRelease: () -> Unit,
        connectAndRead: suspend () -> Unit,
    ) = coroutineScope {
        val task = coroutineContext.job
        synchronized(selectionLock) {
            if (isHeld || !canAcquire()) return@coroutineScope
            active = task
        }
        try {
            if (!stillCurrent()) return@coroutineScope
            val (signal, supervisor) = synchronized(selectionLock) { task.ensureActive(); detach() }
            retirePrefetchPredecessor(signal, supervisor)
            connectAndRead()
        } finally {
            synchronized(selectionLock) {
                active = null
                onRelease()
            }
        }
    }
}
