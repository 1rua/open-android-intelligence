package com.openandroidintelligence.assistant

import android.content.Context
import com.openandroidintelligence.ui.resources.R as UiR

internal fun assistantSessionNotice(state: AssistantState, context: Context): String? {
    val budgetNotice = when {
        state.bridgeComposerOmitted -> context.getString(UiR.string.assistant_bridge_composer_omitted)
        state.bridgeContentOmitted -> context.getString(UiR.string.assistant_bridge_content_omitted)
        state.agentQuestionsTruncated -> context.getString(UiR.string.agent_question_bridge_truncated)
        else -> null
    }
    val subscriptionNotice = state.timelineRetryThread()?.let { context.getString(UiR.string.conv_failure_subscription) }
    val remoteNotice = state.notice.takeIf {
        it.isNotBlank() && (subscriptionNotice == null || !it.startsWith("EVENTS_FAILED:"))
    }
    return listOfNotNull(state.advisory ?: remoteNotice, subscriptionNotice, budgetNotice)
        .distinct().takeIf { it.isNotEmpty() }?.joinToString("\n")
}

private fun AssistantState.timelineRetryThread(): String? = activeThread?.takeIf { canRetryTimeline }

/** 仅在当前会话仍满足重试条件时发送重试命令。 */
internal fun assistantTimelineRetry(state: AssistantState, client: AssistantBridgeClient): (() -> Unit)? {
    val thread = state.timelineRetryThread() ?: return null
    val session = state.sessionId ?: return null
    if (!state.canInteract) return null
    return {
        val latest = client.state.value
        if (latest.sessionId == session && latest.timelineRetryThread() == thread && latest.canInteract) {
            client.retry(AssistantRetryTarget.TIMELINE)
        }
    }
}
