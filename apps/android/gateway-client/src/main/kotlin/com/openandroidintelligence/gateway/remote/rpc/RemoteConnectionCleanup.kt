package com.openandroidintelligence.gateway.remote.rpc

import kotlinx.coroutines.CancellationException

/** 清理失败不能跳过其他连接资源；全部尝试后只向外暴露固定错误码。 */
fun closeRemoteConnectionResources(vararg actions: () -> Unit) {
    var failed = false
    var cancelled: CancellationException? = null
    actions.forEach { action ->
        runCatching(action).onFailure { failure ->
            if (failure !is Exception) throw failure
            if (failure is CancellationException) {
                if (cancelled == null) cancelled = failure
            } else {
                recordRemoteFailure("CONNECTION_CLEANUP_FAILED", failure)
                failed = true
            }
        }
    }
    cancelled?.let { throw it }
    if (failed) throw RemoteRpcException("CONNECTION_CLEANUP_FAILED")
}

/** 业务边界保留真实的协程取消及进程级故障。 */
internal fun Throwable.rethrowRemoteFatalOrCancellation() {
    if (this is CancellationException || this is VirtualMachineError || this is ThreadDeath) throw this
}
