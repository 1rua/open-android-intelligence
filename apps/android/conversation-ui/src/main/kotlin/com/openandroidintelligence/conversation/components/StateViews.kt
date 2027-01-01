package com.openandroidintelligence.conversation.components

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.READING_PROGRESS_READ_FAILED
import com.openandroidintelligence.conversation.state.READING_PROGRESS_WRITE_FAILED
import com.openandroidintelligence.conversation.state.WorkbenchHistoryFailure
import com.openandroidintelligence.conversation.state.WorkbenchNotices
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 无论处于哪一状态都保留调用方的尺寸约束，避免列表把编辑器挤出窗口。
 *
 * 加载 / 空 / 失败三态用同一套排版：[StatusColumn]（图标 + 标题 + 说明 + 动作），
 * 历史失败省略说明，其他失败由 [localizedLoadFailure] 提供可读的说明；
 * 空态与失败态仍然严格可分：前者是「请求成功但没有内容」，后者是「没问成」。
 */
@Composable
fun <T> LoadableRegion(state: Loadable<T>, emptyHint: String, onRetry: () -> Unit,
    modifier: Modifier = Modifier, ready: @Composable (T) -> Unit) {
    Box(modifier, contentAlignment = Alignment.Center) {
        when (state) {
            Loadable.Idle -> Text(
                stringResource(UiR.string.common_state_idle_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(Dimensions.SpaceMedium),
            )
            Loadable.Loading -> StatusColumn(
                icon = null,
                title = stringResource(UiR.string.common_status_loading_title),
                body = stringResource(UiR.string.common_state_loading_reading),
                failed = false,
                action = null,
            )
            Loadable.Empty -> StatusColumn(
                icon = Icons.Default.Forum,
                title = stringResource(UiR.string.common_status_empty),
                body = emptyHint,
                failed = false,
                action = stringResource(UiR.string.common_action_refresh) to onRetry,
            )
            is Loadable.Failed -> StatusColumn(
                icon = Icons.Default.ErrorOutline,
                title = stringResource(if (state.isHistoryReadFailure) UiR.string.conv_history_load_failed
                    else UiR.string.common_status_load_failed),
                body = if (state.isHistoryReadFailure) historyExplanation(state.code) else localizedLoadFailure(state.code),
                failed = true,
                action = if (state.retryable) stringResource(state.retryLabelRes) to onRetry else null,
            )
            is Loadable.Ready -> ready(state.value)
        }
    }
}

/** 上方保留历史加载反馈，同时在下面呈现本次发送。 */
@Composable
fun OpeningHistoryStatus(state: Loadable<*>, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    when (state) {
        Loadable.Loading -> LinearProgressIndicator(modifier.fillMaxWidth())
        is Loadable.Failed -> Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val title = if (state.isHistoryReadFailure) historyExplanation(state.code) ?: stringResource(UiR.string.conv_history_load_failed)
                else localizedLoadFailure(state.code)
            Text(
                title,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.retryable) TextButton(onClick = onRetry) {
                Text(stringResource(state.retryLabelRes))
            }
        }
        else -> Unit
    }
}

private val Loadable.Failed.retryLabelRes: Int
    get() = if (isHistoryReadFailure) UiR.string.conv_history_retry else UiR.string.common_action_retry

@Composable
internal fun workbenchHistoryFailureText(failure: WorkbenchHistoryFailure): String = stringResource(when (failure) {
    WorkbenchHistoryFailure.REMOTE_HISTORY_NOT_RETURNED -> UiR.string.conv_history_not_returned
    WorkbenchHistoryFailure.LOCAL_HISTORY_UNAVAILABLE -> UiR.string.conv_state_local_history_unavailable
    WorkbenchHistoryFailure.PI_HISTORY_BAD_FORMAT -> UiR.string.conv_history_pi_bad_format
    WorkbenchHistoryFailure.PI_HISTORY_TRANSPORT -> UiR.string.conv_failure_local_transport
    WorkbenchHistoryFailure.PI_HISTORY_REJECTED -> UiR.string.conv_history_host_rejected
    WorkbenchHistoryFailure.PI_UPSTREAM_ERROR -> UiR.string.conv_history_pi_upstream
    WorkbenchHistoryFailure.HERMES_UPSTREAM_ERROR -> UiR.string.conv_history_hermes_upstream
    WorkbenchHistoryFailure.OPENCODE_UPSTREAM_ERROR -> UiR.string.conv_history_opencode_upstream
    WorkbenchHistoryFailure.CURSOR_SESSION_OWNED -> UiR.string.conv_history_session_owned
})

/** 历史错误只显示已识别的失败原因，不把电脑端异常原文带入列表。 */
@Composable
private fun historyExplanation(code: String): String? =
    WorkbenchHistoryFailure.fromCode(code)?.takeIf { it.isAgentFailure }?.let { workbenchHistoryFailureText(it) }

@Composable
private fun localizedLoadFailure(code: String): String =
    WorkbenchHistoryFailure.fromCode(code)?.let { workbenchHistoryFailureText(it) } ?: LocalContext.current.readableFailure(code)

/** 连接页传入自己的兜底说明，未知错误不直接展示异常或服务地址。 */
fun Context.readableFailure(code: String, fallback: String = getString(UiR.string.conv_state_fallback_content)): String =
    specificFailureText(code) ?: fallback

/** 只匹配独立的 406 状态码，避免把标识中的数字误认为版本错误。 */
private val STATUS_406 = Regex("(:|^)406\\b")

private fun Context.specificFailureText(code: String): String? {
    val value = code.uppercase()
    if (value.startsWith("POST_LOGIN_INITIALIZATION_FAILED:")) {
        return getString(UiR.string.conv_state_init_failed, getString(initializationStage(value.substringAfter(':'))))
    }
    if (value.startsWith("SEND_OUTCOME_UNKNOWN:")) {
        return getString(missingSendResult(value))
    }
    val id = sessionFailure(value) ?: conversationFailure(value) ?: serviceFailure(value)
    return id?.let { getString(it) }
}

/** 只显示已经发生的错误。回执缺失时不能断言电脑没有收到，也不提示重新发送。 */
private fun missingSendResult(code: String): Int = when {
    // 已有的批次限制和原消息核对指引优先于通用缺回执提示。
    code == WorkbenchNotices.BatchDeleted -> UiR.string.conv_send_batch_deleted
    code == WorkbenchNotices.BatchAccepted -> UiR.string.conv_send_batch_accepted
    code == WorkbenchNotices.RetryBatch -> UiR.string.conv_send_retry_batch
    code == WorkbenchNotices.RetryMessage -> UiR.string.conv_send_retry_message
    code.contains("TIMEOUT") -> UiR.string.conv_send_timed_out
    code.includesAny("TRANSPORT_CLOSED", "DISCONNECTED", "CONNECTION", "CHANNEL_CLOSED") -> UiR.string.conv_send_disconnected
    else -> UiR.string.conv_send_no_result
}

private fun conversationFailure(value: String): Int? =
    approvalFailure(value) ?: managementFailure(value) ?: organizationFailure(value)
        ?: creationFailure(value) ?: requestFailure(value)

private fun serviceFailure(value: String): Int? =
    inputValidationFailure(value) ?: protocolFailure(value) ?: attachmentFailure(value) ?: accessFailure(value)
        ?: uploadFailure(value) ?: syncFailure(value) ?: transportFailure(value)

private fun inputValidationFailure(value: String): Int? = when {
    value.contains("IMAGE_FORMAT_UNSUPPORTED") -> UiR.string.conv_state_image_format_unsupported
    value.contains("IMAGE_TOO_LARGE") -> UiR.string.conv_state_image_too_large
    value.contains("IMAGE_DIMENSIONS_INVALID") -> UiR.string.conv_state_image_dimensions_invalid
    value.contains("ATTACHMENT_COUNT_EXCEEDED") -> UiR.string.conv_state_attachment_count_exceeded
    value.contains("MESSAGE_TEXT_TOO_LONG") -> UiR.string.conv_state_message_text_too_long
    value.contains("IMAGE_ATTACHMENT_UNSUPPORTED") -> UiR.string.conv_state_image_attachment_unsupported
    else -> null
}

private fun String.includesAny(vararg codes: String): Boolean = codes.any { contains(it) }

private fun initializationStage(stage: String): Int = when (stage) {
    "SESSION_SETUP" -> UiR.string.conv_state_stage_session_setup
    "PAIRING_STATE" -> UiR.string.conv_state_stage_pairing_state
    "DEVICE_EXECUTION" -> UiR.string.conv_state_stage_device_execution
    "ATTACHMENT_RECOVERY" -> UiR.string.conv_state_stage_attachment_recovery
    "MEDIA_CACHE" -> UiR.string.conv_state_stage_media_cache
    "MIRROR_RECOVERY" -> UiR.string.conv_state_stage_mirror_recovery
    "WORKBENCH" -> UiR.string.conv_state_stage_workbench
    else -> UiR.string.conv_state_stage_init_default
}

private fun sessionFailure(value: String): Int? = when {
    value.contains("SESSION_REJECTED") -> UiR.string.conv_state_session_rejected
    value.contains("SESSION_REVOKED") -> UiR.string.conv_state_session_revoked
    value == READING_PROGRESS_READ_FAILED -> UiR.string.conv_state_reading_progress_read_failed
    value == READING_PROGRESS_WRITE_FAILED -> UiR.string.conv_state_reading_progress_write_failed
    value.contains("LOCAL_SAVE_FAILED") -> UiR.string.conv_state_local_save_failed
    value.contains("EVENT_APPLY_FAILED") -> UiR.string.conv_state_sync_data_unprocessed
    value.contains("DEVICE_KEY_REGISTRATION_UPGRADE_REQUIRED") -> UiR.string.conv_state_device_key_upgrade
    value.contains("MASTER_KEY_UNAVAILABLE") -> UiR.string.conv_state_master_key_unavailable
    else -> null
}

private fun approvalFailure(value: String): Int? = when {
    value.contains("APPROVAL_UNSUPPORTED") -> UiR.string.conv_state_approval_unavailable
    value.contains("APPROVAL_EXPIRED") -> UiR.string.conv_state_approval_timeout
    value.contains("APPROVAL_FAILED") -> UiR.string.conv_state_approval_not_delivered
    else -> steeringNotice(value)
}

private fun steeringNotice(value: String): Int? = when {
    value.startsWith("STEERED:") -> UiR.string.conv_state_steer_delivered
    value.substringAfterLast(':') == "STEERING_GENERATION_CHANGED" -> UiR.string.conv_steer_task_changed
    value.substringAfterLast(':') == "NO_RUNNING_GENERATION" -> UiR.string.conv_steer_task_ended
    value.contains("STEERING_UNSUPPORTED") -> UiR.string.conv_state_steering_unsupported
    value.startsWith("STEERING_UNAVAILABLE:") || value.substringAfterLast(':') == "STEER_UNAVAILABLE" -> when {
        value.endsWith(":ATTACHMENTS") -> UiR.string.conv_state_steer_attachments_rejected
        else -> UiR.string.conv_state_steer_failed
    }
    else -> null
}

private fun managementFailure(value: String): Int? = when {
    value.contains("CONVERSATION_MANAGEMENT_UNSUPPORTED") -> UiR.string.conv_state_mgmt_unsupported
    value.contains("CONVERSATION_DELETE_UNSUPPORTED") -> UiR.string.conv_state_delete_unsupported
    value.contains("CONVERSATION_ARCHIVE_UNSUPPORTED") -> UiR.string.conv_state_archive_unsupported
    value.contains("CONVERSATION_RENAME_UNSUPPORTED") -> UiR.string.conv_state_rename_unsupported
    value.contains("LOCAL_HISTORY_UNAVAILABLE") -> UiR.string.conv_state_local_history_unavailable
    value.contains("AGENT_OFFLINE") -> UiR.string.conv_state_agent_offline
    value.contains("CONVERSATION_BUSY") -> UiR.string.conv_state_conversation_busy
    else -> null
}

private fun organizationFailure(value: String): Int? = when {
    value.contains("ORGANIZATION_CONFLICT") -> UiR.string.conv_state_organization_conflict
    value.contains("FOLDER_NOT_FOUND") -> UiR.string.conv_state_folder_not_found
    value.contains("CONVERSATION_MANAGEMENT_FAILED") -> UiR.string.conv_state_mgmt_failed
    value.contains("THREAD_SYNC_FAILED") -> UiR.string.conv_state_thread_sync_failed
    value.contains("CONVERSATION_CREATING") -> UiR.string.conv_state_conversation_creating
    else -> null
}

/** ACP 的目录保护沿用早期错误码，适用于同一 Host 上的各后端。 */
fun rejectedWorkspacePath(value: String?): Boolean =
    value?.removePrefix("SEND_FAILED:") in setOf("CURSOR_PATH_NOT_ALLOWED", "WORKSPACE_PATH_DENIED")

private fun creationFailure(value: String): Int? = when {
    value.contains("CONVERSATION_CREATE_NO_RESULT") -> UiR.string.conv_state_create_missing_result
    value.contains("CONVERSATION_CREATE_UNSUPPORTED") -> UiR.string.conv_state_app_create_unsupported
    value.contains("CONVERSATION_CREATE_UNAVAILABLE") -> UiR.string.conv_state_create_unavailable
    value.contains("CONVERSATION_CREATE_TIMEOUT") -> UiR.string.conv_state_create_timeout
    value.contains("CONVERSATION_CREATE_CANCELLED") || value.contains("USER_CANCELLED") -> UiR.string.conv_state_create_stopped
    value.startsWith("MODEL_CATALOG_FAILED:") -> UiR.string.conv_catalog_missing
    value.contains("CONVERSATION_CREATE_FAILED") -> creationReason(value.substringAfterLast(':'))
    else -> null
}

private fun creationReason(code: String) = when (code) {
    "OUTCOME_UNKNOWN" -> UiR.string.conv_create_no_receipt
    "PI_UPSTREAM_ERROR" -> UiR.string.conv_create_pi_upstream
    "HERMES_UPSTREAM_ERROR" -> UiR.string.conv_create_hermes_upstream
    "OPENCODE_UPSTREAM_ERROR" -> UiR.string.conv_create_opencode_upstream
    else -> if (rejectedWorkspacePath(code)) UiR.string.conv_workspace_path_denied else UiR.string.conv_state_create_failed_fallback
}

private fun requestFailure(value: String): Int? = when {
    value == "ATTACHMENT_DELIVERY_UNCONFIRMED" -> UiR.string.conv_attachment_delivery_unconfirmed
    rejectedWorkspacePath(value) -> UiR.string.conv_workspace_path_denied
    value == com.openandroidintelligence.conversation.state.LOCAL_RECOVERY_SEND_FAILED -> UiR.string.conv_composer_delivery_failed
    value.contains("RENAME") || value.contains("TITLE_UPDATE") -> UiR.string.conv_state_rename_failed
    value.contains("REQUEST_BODY_INVALID") -> UiR.string.conv_state_request_body_invalid
    value.contains("CURSOR_EXPIRED") -> UiR.string.conv_state_cursor_expired
    value.contains("URL-SCHEME") -> UiR.string.conv_state_url_scheme_unsupported
    else -> null
}

// 具体的身份错误优先于同一条消息中的协商失败前缀。
private fun protocolFailure(value: String): Int? = when {
    value.contains("MISSING-TLS-IDENTITY") -> UiR.string.conv_state_missing_tls_identity
    value.contains("PROTOCOL_INCOMPATIBLE") || STATUS_406.containsMatchIn(value) -> UiR.string.conv_state_protocol_mismatch
    value.contains("HOST_INCOMPATIBLE") -> UiR.string.conv_state_host_incompatible
    value.contains("NEGOTIATION_FAILED") -> UiR.string.conv_state_gateway_connecting_fallback
    value.contains("OUTCOME_UNKNOWN") -> UiR.string.conv_state_outcome_unknown
    else -> null
}

private fun attachmentFailure(value: String): Int? = when {
    value.contains("AGENT_MESSAGE_FAILED") && value.contains("ATTACHMENT_READ_FAILED") -> UiR.string.conv_state_attachment_read_failed
    value.contains("AGENT_MESSAGE_FAILED") && value.contains("AGENT_MEDIA_REJECTED") -> UiR.string.conv_state_attachment_unsupported
    value.contains("AGENT_MESSAGE_FAILED") && value.contains("MODEL_REQUEST_REJECTED") -> UiR.string.conv_state_model_attachment_rejected
    value.contains("AGENT_MESSAGE_FAILED") && value.contains("AGENT_UNAVAILABLE") -> UiR.string.conv_state_agent_unavailable_attachment_queued
    else -> null
}

private fun accessFailure(value: String): Int? = when {
    value.contains("IDEMPOTENCY") || value.contains("409") -> UiR.string.conv_state_idempotency_conflict
    value.includesAny("UNAUTHORIZED", "401", "CREDENTIAL", "SESSION_EXPIRED") -> UiR.string.conv_state_unauthorized
    value.includesAny("403", "FORBIDDEN", "REVOKED") -> UiR.string.conv_state_forbidden
    value.includesAny("SSL", "TLS", "CERTIFICATE") -> UiR.string.conv_state_ssl_error
    else -> null
}

private fun uploadFailure(value: String): Int? = when {
    value.contains("ATTACHMENT_STORAGE_UNAVAILABLE") -> UiR.string.conv_state_attachment_storage_unavailable
    value.contains("413") -> UiR.string.conv_state_payload_too_large
    value.contains("429") || value.contains("RATE_LIMIT") -> UiR.string.conv_state_rate_limit
    else -> null
}

private fun syncFailure(value: String): Int? = when {
    value.contains("REPLY_TIMEOUT") || value.contains("NO_REPLY") -> UiR.string.conv_state_no_reply
    value.contains("NATIVE_EVENT_SYNC_FAILED:ACK_FAILED") -> UiR.string.conv_state_sync_unconfirmed
    value.contains("NATIVE_EVENT_SYNC_FAILED:READ_FAILED") -> UiR.string.conv_state_sync_read_failed
    value.contains("EVENTS_FAILED") || value.contains("EVENT_STREAM") -> UiR.string.conv_state_stream_disconnected
    else -> null
}

private fun transportFailure(value: String): Int? = when {
    value.contains("TIMEOUT") || value.contains("TIMED OUT") -> UiR.string.conv_state_timeout
    value.includesAny("CONNECT", "NETWORK", "IOEXCEPTION", "UNKNOWNHOST") -> UiR.string.conv_state_network_error
    else -> null
}

/** 将底层 Remote 传输路由类型映射为顶栏/抽屉展示的简短协议标识。 */
fun transportRouteLabel(route: com.openandroidintelligence.conversation.model.RemoteTransportRoute): String =
    when (route) {
        com.openandroidintelligence.conversation.model.RemoteTransportRoute.LAN -> "LAN"
        com.openandroidintelligence.conversation.model.RemoteTransportRoute.P2P -> "P2P"
        com.openandroidintelligence.conversation.model.RemoteTransportRoute.TURN -> "TURN"
        com.openandroidintelligence.conversation.model.RemoteTransportRoute.RELAY -> "Relay"
    }

/** 顶栏副标题用的通道状态短标签：已连接且已知真实路由时直接展示传输方式，否则兜底原有文案。 */
fun connectionLabel(
    health: com.openandroidintelligence.conversation.model.StreamHealth,
    transportRoute: com.openandroidintelligence.conversation.model.RemoteTransportRoute? = null,
): String =
    when (health) {
        // IDLE 表示「实时通道还没建立」，不是「已连接」。把它说成已连接会在离线镜像
        // 状态下与页面顶部的离线横幅自相矛盾，用户无法判断现在到底能不能收发。
        com.openandroidintelligence.conversation.model.StreamHealth.IDLE -> "实时通道未建立"
        com.openandroidintelligence.conversation.model.StreamHealth.CONNECTING -> "正在连接…"
        com.openandroidintelligence.conversation.model.StreamHealth.LIVE ->
            transportRoute?.let(::transportRouteLabel) ?: "已连接"
        com.openandroidintelligence.conversation.model.StreamHealth.RECONNECTING -> "重连中…"
        com.openandroidintelligence.conversation.model.StreamHealth.FAILED -> "通道已断开"
    }

/** 优先解释已知的错误原因，保留原本可读的通知。 */
fun Context.noticeText(notice: String): String {
    if (!notice.contains(':')) return specificFailureText(notice) ?: notice
    specificFailureText(notice)?.let { return it }
    // 复合错误码的前后两部分都可能包含更具体的失败原因。
    val candidates = listOf(notice.substringBefore(':'), notice.substringAfter(':'))
    for (candidate in candidates) {
        val code = candidate.trim()
        if (code.isEmpty() || !Regex("[A-Z0-9_]{3,}").containsMatchIn(code)) continue
        specificFailureText(code)?.let { return it }
    }
    return notice
}

/**
 * 统一的空 / 加载 / 失败排版：图标（加载时换成进度圈）+ 标题 + 可选说明与动作。
 *
 * 图标只做装饰（`contentDescription = null`），信息由标题与说明文字承担 ——
 * 状态不允许只靠图形或颜色传达。
 */
@Composable
private fun StatusColumn(
    icon: ImageVector?,
    title: String,
    body: String?,
    failed: Boolean,
    action: Pair<String, () -> Unit>?,
) {
    Column(
        Modifier
            .widthIn(max = Dimensions.FormWidth)
            .padding(Dimensions.SpaceLarge)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(Dimensions.Icon),
            )
        } else {
            CircularProgressIndicator(
                modifier = Modifier.size(Dimensions.Progress),
                strokeWidth = Dimensions.StrokeMedium,
            )
        }
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        if (body != null) {
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        action?.let { (label, click) ->
            FilledTonalButton(onClick = click) { Text(label) }
        }
    }
}
