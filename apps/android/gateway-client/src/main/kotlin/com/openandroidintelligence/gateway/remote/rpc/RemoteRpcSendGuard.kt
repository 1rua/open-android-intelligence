package com.openandroidintelligence.gateway.remote.rpc

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 为单次 RPC 创建。调用方在发送前用同步、无副作用的检查复核请求身份。 */
class RemoteRpcSendGuard(private val isCurrent: () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RemoteRpcSendGuard>

    internal fun rejection(): Exception? = runCatching(isCurrent).fold(
        onSuccess = { if (it) null else RemoteRpcException("STALE_GENERATION", RemoteDeliveryOutcome.NOT_SENT) },
        // 调用方检查失败时，把原异常交回该请求的等待方。
        onFailure = { if (it is Exception) it else throw it },
    )
}
