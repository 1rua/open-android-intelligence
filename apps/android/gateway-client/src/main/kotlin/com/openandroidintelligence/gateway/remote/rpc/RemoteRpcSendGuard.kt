package com.openandroidintelligence.gateway.remote.rpc

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 为单次 RPC 创建。目标锁与更新轮次身份时使用的是同一把锁。 */
class RemoteRpcSendGuard(
    private val targetLock: Any,
    private val isCurrent: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RemoteRpcSendGuard>

    /** 持有目标锁完成身份检查和发送认领。两步均须同步执行。 */
    internal fun claimIfCurrent(claim: () -> Boolean): Result<Boolean> = synchronized(targetLock) {
        val current = runCatching(isCurrent).getOrElse {
            if (it !is Exception) throw it
            return Result.failure(it)
        }
        if (current) Result.success(claim())
        else Result.failure(RemoteRpcException("STALE_GENERATION", RemoteDeliveryOutcome.NOT_SENT))
    }
}
