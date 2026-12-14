package com.openandroidintelligence.mobile.settings.capabilities

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityBlock
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityDiagnostic
import com.openandroidintelligence.mobile.plugins.classifyCapabilityBlock
import com.openandroidintelligence.mobile.plugins.screenshotDiagnosisReasons
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
internal fun localAvailabilityLabel(status: String?, reason: String?): String = diagnosticLabel(
    statusRes = localStatusRes(status),
    reasonRes = diagnosticReasonRes(status, reason),
)

@Composable
internal fun capabilityDetailSyncLabel(diagnostic: DeviceCapabilityDiagnostic): String = stringResource(
    UiR.string.capability_detail_sync_format,
    diagnosticLabel(
        statusRes = capabilitySyncStatusResource(diagnostic.status),
        reasonRes = diagnosticReasonRes(diagnostic.status, diagnostic.reason),
    ),
)

@Composable
private fun diagnosticLabel(@StringRes statusRes: Int, @StringRes reasonRes: Int?): String {
    val label = stringResource(statusRes)
    if (reasonRes == null) return label
    return stringResource(UiR.string.capability_detail_status_with_reason, label, stringResource(reasonRes))
}

@StringRes
private fun localStatusRes(status: String?): Int = when (status) {
    "READY" -> UiR.string.capability_status_ready
    "PLUGIN_DISABLED" -> UiR.string.capability_detail_plugin_disabled
    "LOCAL_GRANT_REQUIRED" -> UiR.string.capability_detail_local_grant_required
    "ANDROID_PERMISSION_REQUIRED" -> UiR.string.capability_detail_android_not_ready
    "PROVIDER_NOT_SELECTED" -> UiR.string.capability_detail_provider_not_selected
    "PROVIDER_UNAVAILABLE" -> UiR.string.capability_detail_provider_unavailable
    else -> UiR.string.capability_detail_unavailable
}

@StringRes
internal fun capabilitySyncStatusResource(status: String): Int =
    syncStatusResources[status] ?: UiR.string.capability_detail_sync_waiting

// 本机就绪与 Core 确认是不同的状态，分别描述并保留各自的恢复建议。
private val syncStatusResources = mapOf(
    "READY" to UiR.string.capability_detail_sync_ready,
    "GATEWAY_DISABLED" to UiR.string.capability_detail_sync_gateway_disabled,
    "AUTHORIZATION_MODEL_UNSUPPORTED" to UiR.string.capability_detail_sync_model_unsupported,
    "PLUGIN_NOT_INSTALLED" to UiR.string.capability_detail_sync_plugin_not_installed,
    "PLUGIN_DISABLED" to UiR.string.capability_detail_sync_plugin_disabled,
    "LOCAL_GRANT_REQUIRED" to UiR.string.capability_detail_sync_local_grant_required,
    "ANDROID_PERMISSION_REQUIRED" to UiR.string.capability_detail_sync_android_permission,
    "PROVIDER_UNAVAILABLE" to UiR.string.capability_detail_sync_provider_unavailable,
    "PROVIDER_NOT_SELECTED" to UiR.string.capability_detail_provider_not_selected,
    "SYNCING" to UiR.string.capability_detail_sync_in_progress,
    "SYNC_RETRYING" to UiR.string.capability_detail_sync_retrying,
    "SYNC_FAILED" to UiR.string.capability_detail_sync_failed,
    "ANDROID_STATE_UNKNOWN" to UiR.string.capability_detail_sync_android_state_unknown,
    "STATUS_UNAVAILABLE" to UiR.string.capability_detail_sync_status_unavailable,
)

// 只显示已识别的原因说明，外部传入的原因值不进入任何文本。
private val commonReasonResources = mapOf(
    "LOCAL_AUTHORIZATION_CHANGED" to UiR.string.capability_detail_reason_local_changed,
    "PAIRING_BINDING_CHANGED" to UiR.string.capability_detail_reason_connection_changed,
    "DEVICE_SESSION_CHANGED" to UiR.string.capability_detail_reason_connection_changed,
    "GRANT_STALE" to UiR.string.capability_detail_reason_state_changed,
    "CAPABILITY_PUBLICATION_STALE" to UiR.string.capability_detail_reason_state_changed,
    "NETWORK_ERROR" to UiR.string.capability_detail_reason_network,
    "LOCAL_AUTHORIZATION_STATE_INCOMPLETE" to UiR.string.capability_detail_reason_storage,
    "INSTALLATION_CAPABILITY_MIGRATION_FAILED" to UiR.string.capability_detail_reason_storage,
    "LOCAL_AUTHORIZATION_MODEL_UNSUPPORTED" to UiR.string.capability_detail_reason_storage,
    "LOCAL_AUTHORIZATION_UPDATE_INCOMPLETE" to UiR.string.capability_detail_reason_storage,
    "LOCAL_AUTHORIZATION_AUDIT_FAILED" to UiR.string.capability_detail_reason_storage,
    "LOCAL_AUTHORIZATION_MIGRATION_REQUIRED" to UiR.string.capability_detail_reason_storage,
    "LOCAL_CAPABILITY_DISABLED" to UiR.string.capability_switch_off,
    "CAPABILITY_DIGEST_MISMATCH" to UiR.string.capability_detail_reason_validation,
    "CAPABILITY_BINDING_INVALID" to UiR.string.capability_detail_reason_validation,
    "PAIRING_INVALID" to UiR.string.capability_detail_reason_validation,
)

@StringRes
private fun diagnosticReasonRes(status: String?, reason: String?): Int? {
    if (reason.isNullOrBlank()) return null
    if (reason !in screenshotDiagnosisReasons) return commonReasonResources[reason]
    if (status == null || status == "READY") return null
    val block = classifyCapabilityBlock(status, reason)
    if (block == DeviceCapabilityBlock.SERVICE_DISCONNECTED && reason == "NOTIFICATION_LISTENER_UNAVAILABLE") {
        return UiR.string.perm_notification_listener_disconnected
    }
    return blockReasonResources[block]
}

// 复用现有阻塞分类，文案指向本页可执行的恢复操作。
private val blockReasonResources = mapOf(
    DeviceCapabilityBlock.NOT_YET_REQUESTED to UiR.string.capability_detail_reason_request_permission,
    DeviceCapabilityBlock.AWAITING_USER_ACTION to UiR.string.capability_detail_grant_settings_required,
    DeviceCapabilityBlock.SERVICE_DISCONNECTED to UiR.string.capability_detail_grant_accessibility_disconnected,
    DeviceCapabilityBlock.SYSTEM_REJECTED to UiR.string.capability_detail_reason_permission_rejected,
    DeviceCapabilityBlock.RATE_LIMITED to UiR.string.capability_detail_reason_rate_limited,
    DeviceCapabilityBlock.LOCAL_SWITCH_OFF to UiR.string.capability_detail_reason_switch_off,
    DeviceCapabilityBlock.PLUGIN_INACTIVE to UiR.string.capability_detail_reason_plugin_inactive,
    DeviceCapabilityBlock.PROVIDER_UNSELECTED to UiR.string.capability_detail_reason_provider_unselected,
    DeviceCapabilityBlock.UNAVAILABLE to UiR.string.capability_detail_reason_device_unsupported,
)
