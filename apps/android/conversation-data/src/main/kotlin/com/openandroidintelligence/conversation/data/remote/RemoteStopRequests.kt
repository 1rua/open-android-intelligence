package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.GenerationSnapshot
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 同一会话的界面共用一次中断及确认状态。 */
internal class RemoteStopRequests(
    private val carrier: RemoteSessionCarrier,
    private val scope: CoroutineScope,
    private val isCurrent: () -> Boolean,
    private val publishGeneration: () -> Unit,
    private val readHistory: suspend (String) -> RemoteReconciliationSnapshot,
) {
    private inner class Request(val conversationId: String, val generationId: String, val target: RemoteTimelineProjection) {
        val receipt = scope.async(start = CoroutineStart.LAZY) { dispatch(this@Request) }
        @Volatile var timedOut = false

        // 鉴权连接与原始轮次都必须仍有效。
        fun maySend(): Boolean = isCurrent() && synchronized(target) {
            stopping[conversationId] === this && activeId() != null
        }

        fun activeId(): String? = synchronized(target) { target.cancellationGeneration(generationId) }
    }

    private val stopping = ConcurrentHashMap<String, Request>()

    /** 在投影锁内判断，旧轮的等待状态不能覆盖已经收到的终态或新轮。 */
    fun snapshot(conversationId: String, target: RemoteTimelineProjection): GenerationSnapshot {
        val actual = target.generationSnapshot(conversationId)
        val request = stopping[conversationId] ?: return actual
        if (target.cancellationGeneration(request.generationId) != null) {
            val state = if (request.timedOut) GenerationState.OUTCOME_UNKNOWN else GenerationState.CANCEL_REQUESTED
            return actual.copy(state = state)
        }
        stopping.remove(conversationId, request)
        return actual
    }

    suspend fun interrupt(conversationId: String, generationId: String, target: RemoteTimelineProjection): CancelGenerationResult {
        val request = synchronized(target) {
            nativeGeneration(target, generationId) ?: return CancelGenerationResult(
                CancelGenerationOutcome.OUTCOME_UNKNOWN, "REMOTE_GENERATION_UNCONFIRMED",
            )
            stopping[conversationId]?.takeIf { target.cancellationGeneration(it.generationId) != null }
                ?: Request(conversationId, generationId, target).also { stopping[conversationId] = it }
        }
        return request.receipt.await()
    }

    private suspend fun dispatch(request: Request): CancelGenerationResult {
        var acknowledged = false
        try {
            publishGeneration()
            if (!request.maySend()) throw RemoteSessionException("STALE_GENERATION")
            val turnId = synchronized(request.target) { nativeGeneration(request.target, request.generationId) }
                ?: throw RemoteSessionException("STALE_GENERATION")
            withContext(RemoteRpcSendGuard(request::maySend)) {
                carrier.interrupt(RemoteLocalIds.decode(request.conversationId), turnId)
            }
            check(isCurrent()) { "REMOTE_CONNECTION_REPLACED" }
            acknowledged = true
            scope.launch {
                delay(STOP_CONFIRMATION_TIMEOUT_MS)
                reconcileTimeout(request)
            }
            return CancelGenerationResult(CancelGenerationOutcome.REQUESTED)
        } finally {
            if (!acknowledged) release(request)
        }
    }

    private suspend fun reconcileTimeout(request: Request) {
        if (!request.maySend()) return
        val history = try {
            readHistory(request.conversationId)
        } catch (failure: IOException) {
            historyUnavailable(failure)
        } catch (failure: IllegalStateException) {
            historyUnavailable(failure)
        } catch (failure: IllegalArgumentException) {
            historyUnavailable(failure)
        }
        if (!request.maySend()) return
        if (history?.activityKnown == true && history.activeGenerationId == request.activeId()) release(request)
        else {
            request.timedOut = true
            publishGeneration()
        }
    }

    private fun historyUnavailable(failure: Exception): RemoteReconciliationSnapshot? {
        if (failure is CancellationException) throw failure
        GatewayLog.w("OaiRemoteStop", "stage=stop.reconcile code=${failure.javaClass.simpleName}")
        return null
    }

    private fun nativeGeneration(target: RemoteTimelineProjection, generationId: String): String? {
        val active = target.cancellationGeneration(generationId) ?: throw RemoteSessionException("STALE_GENERATION")
        return active.takeUnless { carrier.backend == "codex" && target.isUnconfirmedGeneration(generationId) }
    }

    private fun release(request: Request) {
        if (stopping.remove(request.conversationId, request)) publishGeneration()
    }

    companion object {
        private const val STOP_CONFIRMATION_TIMEOUT_MS = 30_000L
    }
}
