package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationStreamFailure
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class ReplyWatchdogTarget(
    val conversationId: String,
    val clientMessageIds: Set<String>,
    val generationId: String?,
)

/** 回执流中断时补读历史，重试耗尽时提示用户。 */
internal fun WorkbenchSession.observeStreamHealth() {
    val source = streamHealthSource ?: return
    healthJob?.cancel()
    healthJob = workScope.launch {
        launch {
            source.streamFailureDetail.collect { detail -> applyStreamFailureDetail(detail) }
        }
        launch {
            source.streamFailure.collect { failure ->
                if (failure != null) mutableState.update { it.copy(notice = "EVENTS_FAILED:$failure") }
                else mutableState.update { state -> state.copy(notice = state.notice?.takeUnless { it.startsWith("EVENTS_FAILED:NATIVE_EVENT_SYNC_FAILED:") }) }
            }
        }
        source.streamHealth.collect { health -> applyStreamHealthUpdate(health) }
    }
}

private fun WorkbenchSession.applyStreamFailureDetail(
    detail: ConversationStreamFailure?,
) {
    val previous = state.value.streamFailureDetail
    update { state ->
        // 若先收到 FAILED 后收到会话级业务拒绝，撤回误报的实时通道断开提示。
        val notice = if (detail?.sessionNotice == true) {
            state.notice?.takeUnless { it == STREAM_FAILED_NOTICE }
        } else state.notice
        state.copy(streamFailureDetail = detail, notice = notice)
    }
    val gap = detail?.takeIf { it.canRetry && it.failure.origin == ConversationFailureOrigin.LOCAL &&
        it.failure.code == "EVENT_DELIVERY_FAILED" }
    if (gap == null || previous?.conversationId != gap.conversationId) deliveryGapAttempts = 0
    if (gap != null) recoverLocalGap(gap)
}

internal fun WorkbenchSession.ownsLocalGap(gap: ConversationStreamFailure, scope: ConversationScope, epoch: Long): Boolean =
    !closed && !retiring && canContinueRemoteHistory(epoch) && scopeFactory() == scope &&
        activeThreadId == gap.conversationId && state.value.streamFailureDetail === gap

private fun WorkbenchSession.recoverLocalGap(detail: ConversationStreamFailure) {
    val epoch = threadEpoch
    val scope = scopeFactory()
    val previous = timelineJob
    workScope.launch {
        // 等当前首屏完成。用户切换会话或主动刷新后，不再替换新的读取任务。
        previous?.join()
        if (timelineJob !== previous || !ownsLocalGap(detail, scope, epoch)) return@launch
        timelineJob = workScope.launch {
            syncRecentHistory(this, detail.conversationId, epoch, gap = detail)
        }
    }
}

private suspend fun WorkbenchSession.applyStreamHealthUpdate(health: com.openandroidintelligence.conversation.model.StreamHealth) {
    observedStreamHealth = health
    val previous = mutableState.value.streamHealth
    val live = com.openandroidintelligence.conversation.model.StreamHealth.LIVE
    update { state ->
        state.copy(
            streamHealth = health,
            notice = state.notice?.takeUnless { health == live && it == STREAM_FAILED_NOTICE },
        )
    }
    if (previous == live && health != live) activeThreadId?.let(::reloadTimeline)
    if (health == live && previous != health) {
        refreshThreads()
        retryPendingDeliveriesSafely()
    }
    if (health == com.openandroidintelligence.conversation.model.StreamHealth.FAILED) {
        update { state ->
            // 会话级业务拒绝（如 INVALID_MESSAGE）不得误报为实时通道已断开。
            if (state.streamFailureDetail?.sessionNotice == true) state
            else state.copy(
                notice = state.notice?.takeIf { notice -> notice.startsWith("EVENTS_FAILED:NATIVE_EVENT_SYNC_FAILED:") }
                    ?: STREAM_FAILED_NOTICE,
            )
        }
    }
}

/** 在独立协程触发待投递重试，防止单会话开流失败中断工作台健康监听。 */
private fun WorkbenchSession.retryPendingDeliveriesSafely() {
    workScope.launch {
        timelineLoadResult { repository.retryAllPendingDeliveries() }.onFailure { failure ->
            GatewayLog.w("OaiWatchdog", "retryAllPendingDeliveries failed code=${errorCodeOf(failure)}")
        }
    }
}

/** 首帧超时先补读历史，持续无回复时再提示用户。 */
internal fun WorkbenchSession.armReplyWatchdog(conversationId: String, clientMessageIds: Collection<String>, generationId: String?) {
    if (!replyTimeouts.enabled) return
    val target = ReplyWatchdogTarget(conversationId, clientMessageIds.toSet(), generationId)
    replyWatchdog?.cancel()
    awaitingReply = target
    replyWatchdog = workScope.launch {
        delay(replyTimeouts.firstReplyMillis)
        if (awaitingReply !== target) return@launch
        // 断线期间可能漏收回复，重新读取时间线后再决定是否结束等待。
        if (activeThreadId == conversationId) reloadTimeline(conversationId)
        delay((replyTimeouts.giveUpMillis - replyTimeouts.firstReplyMillis).coerceAtLeast(0L))
        if (awaitingReply !== target) return@launch
        awaitingReply = null
        update { state ->
            if (state.activeThreadId != conversationId) return@update state
            state.copy(
                notice = "REPLY_TIMEOUT:NO_REPLY_RECEIVED",
                generation = if (state.generation == GenerationState.RUNNING) {
                    GenerationState.RUNNING
                } else {
                    GenerationState.OUTCOME_UNKNOWN
                },
            )
        }
    }
}

internal fun WorkbenchSession.disarmReplyWatchdog() {
    replyWatchdog?.cancel()
    replyWatchdog = null
    awaitingReply = null
}

/** 旧轮次回执不能结束新一轮的等待。 */
internal fun WorkbenchSession.disarmReplyWatchdogFor(
    conversationId: String,
    generationId: String?,
    clientMessageId: String? = null,
    belongsToCurrentTurn: Boolean = false,
) {
    val target = awaitingReply ?: return
    if (target.conversationId != conversationId) return
    val isExactMessage = clientMessageId != null && clientMessageId in target.clientMessageIds
    val hasGenerationIds = generationId != null && target.generationId != null
    val isExactGeneration = hasGenerationIds && generationId == target.generationId
    if (isExactMessage || isExactGeneration || (!hasGenerationIds && belongsToCurrentTurn)) {
        disarmReplyWatchdog()
    }
}
