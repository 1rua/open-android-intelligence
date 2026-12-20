package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.RecoveryDispatch
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 只限时等待交给传输，派发后不再用恢复窗口取消或重试。 */
internal class RemoteRecoveryDispatch(private val window: RecoveryDispatch) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RemoteRecoveryDispatch>
    private val rejection = CompletableDeferred<RemoteSessionException?>()

    private var canSubmit: () -> Boolean = { false }
    val guard = RemoteRpcSendGuard(this, onClaimed = { rejection.complete(null) }) {
        !rejection.isCompleted && canSubmit() && window.remainingMillis() > 0L
    }

    @Synchronized
    fun begin(queuedTransport: Boolean, current: () -> Boolean) {
        if (rejection.isCompleted || window.remainingMillis() <= 0L) throw unsent()
        // 同步载体直接交付，异步 RPC 在加密发送锁内完成登记。
        if (queuedTransport) canSubmit = current else rejection.complete(null)
    }

    @Synchronized
    fun reject(cause: Exception? = null): Boolean = rejection.complete(unsent(cause))

    suspend fun await(preparation: Job, abandon: suspend () -> Unit) {
        preparation.invokeOnCompletion { reject() }
        try {
            withTimeoutOrNull(window.remainingMillis()) { rejection.await() }
        } finally {
            // 在截止和派发同时到达时，以先取得提交权的一方为准。
            reject()
            withContext(NonCancellable) {
                if (rejection.await() != null) {
                    preparation.cancel()
                    abandon()
                }
            }
        }
        rejection.await()?.let { throw it }
    }

    suspend fun <T : Any> prepare(block: suspend () -> T): T =
        withTimeoutOrNull(window.remainingMillis()) { block() } ?: throw unsent()

    private fun unsent(cause: Exception? = null) = RemoteSessionException(
        "REMOTE_SUBMISSION_NOT_SENT", cause?.conversationFailure(), RemoteDeliveryOutcome.NOT_SENT,
    ).apply { if (cause != null) initCause(cause) }
}

internal suspend fun <T : Any> RemoteRecoveryDispatch?.beforeDeadline(block: suspend () -> T): T =
    if (this == null) block() else prepare(block)

/** 只把轮次守卫安装在最终写请求上。分块准备和关闭句柄应能在轮次变化后正常收尾。 */
internal class RemoteSteerDispatch(target: RemoteTimelineProjection, private val current: () -> Boolean) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RemoteSteerDispatch>
    val guard = RemoteRpcSendGuard(target, isCurrent = current)

    fun requireCurrent() {
        if (!current()) throw RemoteSessionException("STALE_GENERATION", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)
    }
}

/** 只有最终正文和分片提交可认领本次发送，订阅、预读和清理不得提前认领。 */
internal suspend fun <T> dispatchCarrierWrite(before: (suspend () -> Unit)?, send: suspend () -> T): T {
    before?.invoke()
    currentCoroutineContext()[RemoteSteerDispatch]?.let { steer ->
        steer.requireCurrent()
        return withContext(steer.guard) { send() }
    }
    if (before == null) return send()
    val recovery = currentCoroutineContext()[RemoteRecoveryDispatch] ?: return send()
    return withContext(recovery.guard) { send() }
}
