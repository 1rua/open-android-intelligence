package com.openandroidintelligence.gateway.remote.runtime

import android.util.Log
import com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.network.RemoteSignalService
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 在唤醒入口合并同一控制连接的刷新，换代后允许新连接单独查询。 */
internal class RemotePresenceRefresh(
    private val scope: CoroutineScope,
    private val account: () -> RemoteActiveAccount?,
    private val control: () -> RemoteSignalService?,
    private val generation: () -> Long,
    private val lookup: suspend (RemoteActiveAccount, () -> Boolean) -> List<RemoteHostDevice>?,
) {
    private val requestLock = Mutex()
    private data class Owner(val source: RemoteSignalService, val attempt: Long)
    private val pending = mutableSetOf<Owner>()

    suspend fun list(active: RemoteActiveAccount): List<RemoteHostDevice> {
        while (true) {
            val devices = requestLock.withLock {
                val source = control()
                val epoch = generation()
                val attempt = source?.controlAttempt
                // 用户显式读取走独立 HTTP，换代才丢弃旧响应。
                lookup(active) { generation() == epoch && control() === source && source?.controlAttempt == attempt }
            }
            // 旧代际应答不发布也不返回，显式查询重新读取当前控制代际的目录。
            if (devices != null) return devices
        }
    }

    fun request(active: RemoteActiveAccount, source: RemoteSignalService, explicit: Boolean = false) {
        val owner = Owner(source, source.controlAttempt)
        if (!source.controlReady || !synchronized(pending) { pending.add(owner) }) return
        val epoch = generation()
        scope.launch { refresh(active, owner, epoch, explicit) }.invokeOnCompletion {
            synchronized(pending) { pending.remove(owner) }
        }
    }

    private suspend fun refresh(active: RemoteActiveAccount, owner: Owner, epoch: Long, explicit: Boolean) {
        val source = owner.source
        fun isCurrent() = account() == active && generation() == epoch && control() === source &&
            source.controlReady && source.controlAttempt == owner.attempt
        if (!isCurrent()) return
        runCatching {
            RemotePresenceTrace.refresh(source.controlEpoch, owner.attempt, explicit) {
                requestLock.withLock { if (isCurrent()) lookup(active, ::isCurrent) else null }
            }
        }.onFailure { failure ->
            if (failure !is Exception || failure is CancellationException) throw failure
            // 整次查询失败没有提供新的在线事实，保留上次确认的目录。
            val code = safeRoleErrorCode((failure as? RemoteRpcException)?.code.orEmpty(), "CONNECTION_FAILED")
            Log.w("RemoteAccountRuntime", "PRESENCE_REFRESH_FAILED:$code")
        }
    }
}
