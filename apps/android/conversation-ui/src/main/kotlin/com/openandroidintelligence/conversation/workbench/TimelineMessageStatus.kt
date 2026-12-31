package com.openandroidintelligence.conversation.workbench

import android.content.ClipData
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.components.readableFailure
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.ports.AgentMessageErrorCode
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.design.components.AppLoadingIndicator
import com.openandroidintelligence.ui.resources.R as UiR
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

internal fun messageStatusResource(status: AgentMessageStatus, errorCode: AgentMessageErrorCode?): Int = when (status) {
    AgentMessageStatus.QUEUED -> UiR.string.conv_timeline_status_queued
    AgentMessageStatus.DELIVERED -> UiR.string.conv_timeline_status_delivered
    AgentMessageStatus.COMPLETED -> UiR.string.conv_timeline_status_completed
    AgentMessageStatus.FAILED -> failureResource(errorCode)
}

private fun failureResource(errorCode: AgentMessageErrorCode?): Int = when (errorCode) {
    AgentMessageErrorCode.AGENT_UNAVAILABLE -> UiR.string.conv_timeline_err_agent_unavailable
    AgentMessageErrorCode.INVALID_MESSAGE -> UiR.string.conv_timeline_err_invalid_message
    AgentMessageErrorCode.UNSUPPORTED_CAPABILITY -> UiR.string.conv_timeline_err_unsupported_capability
    AgentMessageErrorCode.PROTOCOL_ERROR -> UiR.string.conv_timeline_err_protocol_error
    AgentMessageErrorCode.ATTACHMENT_READ_FAILED -> UiR.string.conv_timeline_err_attachment_read_failed
    AgentMessageErrorCode.AGENT_MEDIA_REJECTED -> UiR.string.conv_timeline_err_agent_media_rejected
    AgentMessageErrorCode.MODEL_REQUEST_REJECTED -> UiR.string.conv_timeline_err_model_request_rejected
    AgentMessageErrorCode.APPROVAL_UNSUPPORTED -> UiR.string.conv_timeline_err_approval_fallback
    AgentMessageErrorCode.AGENT_REQUEST_FAILED, null -> UiR.string.conv_failure_no_detail
}

@Composable
private fun messageStatusLabel(status: AgentMessageStatus, errorCode: AgentMessageErrorCode?): String {
    val resource = messageStatusResource(status, errorCode)
    val text = stringResource(resource)
    return if (status == AgentMessageStatus.FAILED && resource != UiR.string.conv_failure_no_detail) {
        stringResource(UiR.string.conv_timeline_status_failed_prefix, text)
    } else text
}

@Composable
internal fun ConversationFailureRow(
    key: String,
    failure: ConversationFailure?,
    modifier: Modifier = Modifier,
    legacyCode: AgentMessageErrorCode? = null,
    subscription: Boolean = false,
    sessionNotice: Boolean = false,
    onRetry: (() -> Unit)? = null,
) {
    val fields = remember(failure) {
        listOfNotNull(failure?.message, failure?.reason, failure?.details, failure?.rawText)
            .filter { it.isNotBlank() }.distinct()
    }
    val code = failure?.code?.takeIf { it.isNotBlank() && it !in fields }
    val fullText = remember(fields, code) { (fields + listOfNotNull(code)).joinToString("\n\n") }
    val fallback = conversationFailureFallback(failure, legacyCode, subscription)
    val context = LocalContext.current
    // 会话级业务拒绝没有正文时优先映射稳定错误码，避免误显示为订阅中断。
    val preview = when {
        failure?.origin == ConversationFailureOrigin.REMOTE && fields.firstOrNull().equals("Internal error", ignoreCase = true) ->
            stringResource(UiR.string.conv_agent_internal_error)
        fields.isNotEmpty() -> fields.first()
        sessionNotice && code != null -> context.readableFailure(code, fallback)
        else -> fallback
    }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var detailsOpen by rememberSaveable(key) { mutableStateOf(false) }
    val copyLabel = stringResource(UiR.string.conv_failure_copy)
    val copyText = fullText.ifBlank { fallback }
    val copy: () -> Unit = {
        scope.launch { clipboard.setClipEntry(ClipData.newPlainText(copyLabel, copyText).toClipEntry()) }
    }
    MessageRowLayout(isUser = false, modifier = modifier.testTag("conversation-failure:$key")) {
        ConversationFailureBody(preview, failure, fallback, code, sessionNotice)
        ConversationFailureActions(fullText.isNotBlank(), copyLabel, onRetry, { detailsOpen = true }, copy)
    }
    if (detailsOpen) {
        ConversationFailureDetailsDialog(copyText, copyLabel, copy) { detailsOpen = false }
    }
}

@Composable
private fun ConversationFailureBody(
    preview: String,
    failure: ConversationFailure?,
    fallback: String,
    code: String?,
    sessionNotice: Boolean,
) {
    Text(
        text = preview,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
    if (sessionNotice && code != null) {
        Text(
            text = code,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = AppTextStyles.MonoSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (failure?.origin == ConversationFailureOrigin.LOCAL_TRANSPORT && preview != fallback) {
        Text(fallback, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun ConversationFailureActions(
    hasDetails: Boolean,
    copyLabel: String,
    onRetry: (() -> Unit)?,
    onOpenDetails: () -> Unit,
    onCopy: () -> Unit,
) {
    if (!hasDetails && onRetry == null) return
    Row {
        if (onRetry != null) {
            TextButton(shapes = ButtonDefaults.shapes(), onClick = onRetry) { Text(stringResource(UiR.string.common_action_retry)) }
        }
        if (hasDetails) {
            TextButton(shapes = ButtonDefaults.shapes(), onClick = onOpenDetails) { Text(stringResource(UiR.string.conv_failure_details)) }
            TextButton(shapes = ButtonDefaults.shapes(), onClick = onCopy) { Text(copyLabel) }
        }
    }
}

@Composable
private fun conversationFailureFallback(
    failure: ConversationFailure?,
    legacyCode: AgentMessageErrorCode?,
    subscription: Boolean,
): String = when {
    failure?.origin == ConversationFailureOrigin.LOCAL_TRANSPORT -> stringResource(UiR.string.conv_failure_local_transport)
    subscription -> stringResource(UiR.string.conv_failure_subscription)
    legacyCode != null && legacyCode != AgentMessageErrorCode.AGENT_REQUEST_FAILED ->
        messageStatusLabel(AgentMessageStatus.FAILED, legacyCode)
    else -> stringResource(UiR.string.conv_failure_no_detail)
}

/** 复制成功提示的展示时长：足够看清，又不会长期占位。 */
private const val CopyFeedbackDurationMillis = 1600L

/**
 * 单条消息的「复制原文」按钮。
 *
 * 复制的是消息未渲染前的原始内容（含 Markdown 标记），与界面上看到的样子无关；
 * 成功后按钮原地变成「复制成功」并在 1.6 秒后恢复，不弹 Toast、不推动正文布局。
 */
@Composable
fun MessageCopyAction(
    messageKey: String,
    text: String,
    modifier: Modifier = Modifier,
) {
    ConversationCopyButton(
        text = text,
        feedbackKey = messageKey,
        feedbackMillis = CopyFeedbackDurationMillis,
        copyLabel = stringResource(UiR.string.conv_timeline_action_copy),
        copiedLabel = stringResource(UiR.string.conv_timeline_action_copied),
        modifier = modifier,
    )
}

/**
 * 时间 / 送达状态：统一等宽小字，状态用文字而不是"变色圆点"。
 *
 * 颜色映射只有两处例外：等待（QUEUED / 等待合并）用 warning，失败才用 error；
 * 其余保持 onSurfaceVariant —— 时间戳不该抢正文的注意力。
 */
@Composable
internal fun MessageMetadata(
    entry: TimelineEntry,
    failed: Boolean,
    modifier: Modifier = Modifier,
) {
    val meta = messageMetadataText(entry, failed)
    meta?.let { (text, color) ->
        Row(
            modifier = modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            // 进度图形与状态文字并存，减少动态时保持静止。
            if (entry.isStreaming) AppLoadingIndicator(Modifier.size(Dimensions.SmallIcon))
            Text(
                text = text,
                style = AppTextStyles.MonoSmall,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun messageMetadataText(entry: TimelineEntry, failed: Boolean): Pair<String, Color>? {
    val stateColors = LocalAppStateColors.current
    return when {
        entry.failure != null -> null // 已在独立错误行展示。
        entry.submissionFailureCode != null ->
            stringResource(UiR.string.conv_timeline_send_failed_with_code, entry.submissionFailureCode) to MaterialTheme.colorScheme.error
        entry.messageStatus != null ->
            messageStatusLabel(entry.messageStatus, entry.messageStatusErrorCode) to metadataColor(entry.messageStatus, failed)
        entry.pendingAcceptance ->
            stringResource(if (entry.batchGroupId != null) UiR.string.conv_timeline_waiting_merge else UiR.string.conv_timeline_waiting_gateway) to stateColors.warning
        entry.isStreaming -> stringResource(UiR.string.conv_timeline_streaming_output) to MaterialTheme.colorScheme.onSurfaceVariant
        else -> formatTime(entry.timestamp).takeIf { it.isNotEmpty() }
            ?.let { it to MaterialTheme.colorScheme.onSurfaceVariant }
    }
}

@Composable
private fun metadataColor(status: AgentMessageStatus, failed: Boolean): Color = when {
    failed -> MaterialTheme.colorScheme.error
    status == AgentMessageStatus.QUEUED -> LocalAppStateColors.current.warning
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun formatTime(epochMillis: Long): String = if (epochMillis <= 0) "" else
    DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(epochMillis))
