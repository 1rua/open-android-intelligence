package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.GenerationState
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
            source.streamFailureDetail.collect { detail -> update { it.copy(streamFailureDetail = detail) } }
        }
        launch {
            source.streamFailure.collect { failure ->
                if (failure != null) mutableState.update { it.copy(notice = "EVENTS_FAILED:$failure") }
                else mutableState.update { state -> state.copy(notice = state.notice?.takeUnless { it.startsWith("EVENTS_FAILED:NATIVE_EVENT_SYNC_FAILED:") }) }
            }
        }
        source.streamHealth.collect { health ->
            val previous = mutableState.value.streamHealth
            update { state -> state.copy(
                streamHealth = health,
                notice = state.notice?.takeUnless {
                    health == com.openandroidintelligence.conversation.model.StreamHealth.LIVE && it == STREAM_FAILED_NOTICE
                },
            ) }
            if (previous == com.openandroidintelligence.conversation.model.StreamHealth.LIVE &&
                health != com.openandroidintelligence.conversation.model.StreamHealth.LIVE
            ) {
                activeThreadId?.let(::reloadTimeline)
            }
            if (health == com.openandroidintelligence.conversation.model.StreamHealth.LIVE && previous != health) {
                refreshThreads()
                repository.retryAllPendingDeliveries()
            }
            if (health == com.openandroidintelligence.conversation.model.StreamHealth.FAILED) {
                update { it.copy(notice = it.notice?.takeIf { notice -> notice.startsWith("EVENTS_FAILED:NATIVE_EVENT_SYNC_FAILED:") }
                    ?: STREAM_FAILED_NOTICE) }
            }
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
