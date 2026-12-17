package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.RecoveryDispatch
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 只限时等待交给传输，派发后不再用恢复窗口取消或重试。 */
internal class RemoteRecoveryDispatch(private val window: RecoveryDispatch) {
    private val rejection = CompletableDeferred<RemoteSessionException?>()

    fun begin() {
        if (window.remainingMillis() <= 0L || !rejection.complete(null)) throw unsent()
    }

    fun reject(cause: Exception) {
        rejection.complete(unsent(cause))
    }

    suspend fun await(preparation: Job, abandon: suspend () -> Unit) {
        preparation.invokeOnCompletion { rejection.complete(unsent()) }
        try {
            withTimeoutOrNull(window.remainingMillis()) { rejection.await() }
        } finally {
            // 在截止和派发同时到达时，以先取得提交权的一方为准。
            rejection.complete(unsent())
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
