package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.GenerationSnapshot
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 将中断请求绑定到当前轮次，在共享快照上提供等待状态。 */
internal class RemoteStopRequests(
    private val carrier: RemoteSessionCarrier,
    private val scope: CoroutineScope,
    private val checkConnection: () -> Unit,
    private val publishGeneration: () -> Unit,
) {
    private class Request(val generationId: String)
    private val stopping = ConcurrentHashMap<String, Request>()

    /** 在投影锁内判断，旧轮的等待状态不能覆盖已经收到的终态或新轮。 */
    fun snapshot(conversationId: String, target: RemoteTimelineProjection): GenerationSnapshot {
        val actual = target.generationSnapshot(conversationId)
        val request = stopping[conversationId] ?: return actual
        if (target.cancellationGeneration(request.generationId) != null) {
            return actual.copy(state = GenerationState.CANCEL_REQUESTED)
        }
        stopping.remove(conversationId, request)
        return actual
    }

    suspend fun interrupt(conversationId: String, generationId: String, target: RemoteTimelineProjection): CancelGenerationResult {
        val request = Request(generationId)
        synchronized(target) {
            nativeGeneration(target, generationId) ?: return CancelGenerationResult(
                CancelGenerationOutcome.OUTCOME_UNKNOWN, "REMOTE_GENERATION_UNCONFIRMED",
            )
            if (stopping[conversationId]?.let { target.cancellationGeneration(it.generationId) } != null) {
                return CancelGenerationResult(CancelGenerationOutcome.REQUESTED)
            }
            stopping[conversationId] = request
        }
        dispatch(conversationId, target, request)
        return CancelGenerationResult(CancelGenerationOutcome.REQUESTED)
    }

    private suspend fun dispatch(conversationId: String, target: RemoteTimelineProjection, request: Request) {
        var dispatched = false
        try {
            val sessionId = RemoteLocalIds.decode(conversationId)
            publishGeneration()
            checkConnection()
            // 派发前重新校验轮次，Codex 只使用已绑定的原生轮次 ID。
            val turnId = synchronized(target) { nativeGeneration(target, request.generationId) }
                ?: throw RemoteSessionException("STALE_GENERATION")
            carrier.interrupt(sessionId, turnId)
            checkConnection()
            dispatched = true
            scope.launch {
                delay(STOP_CONFIRMATION_TIMEOUT_MS)
                release(conversationId, request)
            }
        } finally {
            if (!dispatched) release(conversationId, request)
        }
    }

    private fun nativeGeneration(target: RemoteTimelineProjection, generationId: String): String? {
        val active = target.cancellationGeneration(generationId) ?: throw RemoteSessionException("STALE_GENERATION")
        return active.takeUnless { carrier.backend == "codex" && target.isUnconfirmedGeneration(generationId) }
    }

    private fun release(conversationId: String, request: Request) {
        if (stopping.remove(conversationId, request)) publishGeneration()
    }

    companion object {
        // 回执后若一直没有终态，恢复显示宿主最近一次确认的生成状态。
        private const val STOP_CONFIRMATION_TIMEOUT_MS = 30_000L
    }
}
