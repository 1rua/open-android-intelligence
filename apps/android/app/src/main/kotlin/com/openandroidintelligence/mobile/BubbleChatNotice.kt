package com.openandroidintelligence.mobile

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.components.noticeText
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
internal fun BubbleChatNotice(controller: WorkbenchController, state: WorkbenchUiState, hasHistoryRetry: Boolean) {
    val failure = state.streamFailureDetail?.takeIf { it.conversationId == state.activeThreadId && it.canRetry }?.failure
    val padded = Modifier.fillMaxWidth().padding(horizontal = Dimensions.SpaceCompact)
    if (failure == null) {
        state.notice?.let { BubbleNoticeText(noticeText(it), padded) }
        return
    }

    val subscriptionNotice = listOf(failure.message, failure.reason, failure.details, failure.rawText)
        .firstOrNull { !it.isNullOrBlank() } ?: stringResource(UiR.string.conv_failure_subscription)
    val notice = state.notice?.takeUnless { it.startsWith("EVENTS_FAILED:") }?.let(::noticeText)
    Row(padded, verticalAlignment = Alignment.CenterVertically) {
        BubbleNoticeText(listOfNotNull(subscriptionNotice, notice).distinct().joinToString("\n"), Modifier.weight(1f))
        if (!hasHistoryRetry) {
            TextButton(onClick = controller::retryTimeline) { Text(stringResource(UiR.string.common_action_retry)) }
        }
    }
}

@Composable
private fun BubbleNoticeText(text: String, modifier: Modifier) {
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
}
