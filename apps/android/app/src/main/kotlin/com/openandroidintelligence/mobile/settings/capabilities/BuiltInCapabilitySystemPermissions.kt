package com.openandroidintelligence.mobile.settings.capabilities

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.plugins.AndroidPermissionRequirement
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantKind
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityPermissionRequests
import com.openandroidintelligence.mobile.plugins.androidPermissionRequirements
import com.openandroidintelligence.mobile.plugins.permissionActivity
import com.openandroidintelligence.mobile.settings.SettingsCardDivider
import com.openandroidintelligence.mobile.settings.SettingsStatusPill
import com.openandroidintelligence.mobile.settings.SettingsTonalPillButton
import com.openandroidintelligence.mobile.settings.isCompactSettingsSelector
import com.openandroidintelligence.ui.resources.R as UiR

private const val LOG_TAG = "DeviceCapabilitySettings"

// 页面显示由能力声明推导出的权限。短信本机确认的就绪条件由页面单独检查。
internal fun builtInSystemPermissionRequirements(
    group: BuiltInDeviceCapability,
    mode: CapabilityAuthorizationMode,
): List<AndroidPermissionRequirement> {
    val primitives = group.requiredOperations(mode).mapTo(linkedSetOf()) { it.primitive }
    return androidPermissionRequirements(primitives).filterNot { it.grantKind == DeviceCapabilityGrantKind.MEDIA_PROJECTION }
}

/**
 * 系统权限独立卡片：顶部提供统一的次级「系统设置」入口，已就绪项展示低调状态标签，
 * 仅未就绪项突出引导授权。从系统设置返回时由页面的 ON_RESUME 观察者重查。
 */
@Composable
internal fun BuiltInCapabilitySystemPermissions(
    group: BuiltInDeviceCapability,
    mode: CapabilityAuthorizationMode,
    ready: Set<String>,
    refresh: () -> Unit,
    presentation: SettingsPresentation = SettingsPresentation.SCREEN,
) {
    val context = LocalContext.current
    val requirements = remember(group, mode) { builtInSystemPermissionRequirements(group, mode) }
    val runtimeActions = if (requirements.any { it.manifestPermission != null }) {
        rememberBuiltInPermissionActions(requirements, ready, refresh)
    } else null
    val settingsKind = requirements.firstOrNull()?.grantKind ?: DeviceCapabilityGrantKind.RUNTIME_PERMISSION
    val stacked = isCompactSettingsSelector(presentation = presentation)
    SettingsSectionCard(
        modifier = Modifier.testTag("capability-system-permissions"),
        contentPadding = PaddingValues(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceSmall),
    ) {
        SystemPermissionsHeader(onOpenSettings = { openPermissionSettings(context, settingsKind) })
        SettingsCardDivider()
        requirements.forEachIndexed { index, requirement ->
            key(requirement.key) {
                if (index > 0) SettingsCardDivider()
                val permission = requirement.manifestPermission
                val canRequest = permission != null && runtimeActions?.requestable?.contains(permission) == true
                BuiltInSystemPermissionRow(requirement, requirement.key in ready, canRequest, stacked) {
                    if (permission != null && runtimeActions != null) runtimeActions.onClick(permission)
                    else openPermissionSettings(context, requirement.grantKind)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SystemPermissionsHeader(onOpenSettings: () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        Text(
            text = stringResource(UiR.string.capability_system_permissions_title),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterVertically),
        )
        TextButton(
            onClick = onOpenSettings,
            contentPadding = PaddingValues(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceTiny),
            modifier = Modifier.align(Alignment.CenterVertically).testTag("capability-system-settings-entry"),
        ) {
            Text(
                text = stringResource(UiR.string.capability_action_system_settings),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun BuiltInSystemPermissionRow(
    requirement: AndroidPermissionRequirement,
    ready: Boolean,
    canRequest: Boolean,
    stacked: Boolean,
    onClick: () -> Unit,
) {
    if (ready) {
        ReadyPermissionRow(requirement, stacked)
        return
    }
    PendingPermissionRow(requirement, canRequest, stacked, onClick)
}

@Composable
private fun ReadyPermissionRow(requirement: AndroidPermissionRequirement, stacked: Boolean) {
    val label = stringResource(permissionLabelRes(requirement))
    val pill = @Composable {
        SettingsStatusPill(
            text = stringResource(UiR.string.capability_status_ready),
            modifier = Modifier.testTag("grant-status:${requirement.key}"),
        )
    }
    if (stacked) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceCompact),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            pill()
        }
        return
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceCompact),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        pill()
    }
}

@Composable
private fun PendingPermissionRow(
    requirement: AndroidPermissionRequirement,
    canRequest: Boolean,
    stacked: Boolean,
    onClick: () -> Unit,
) {
    val actionLabel = stringResource(
        if (canRequest) UiR.string.capability_detail_request_permission else UiR.string.capability_action_open_settings,
    )
    val actionButton = @Composable {
        SettingsTonalPillButton(
            label = actionLabel,
            onClick = onClick,
            emphasized = true,
            maxLines = Int.MAX_VALUE,
            modifier = Modifier.testTag("grant-action:${requirement.key}"),
        )
    }
    if (stacked) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceCompact),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            PendingPermissionMeta(requirement)
            actionButton()
        }
        return
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceCompact),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PendingPermissionMeta(requirement, Modifier.weight(1f))
        actionButton()
    }
}

@Composable
private fun PendingPermissionMeta(requirement: AndroidPermissionRequirement, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
        Text(
            text = stringResource(permissionLabelRes(requirement)),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(UiR.string.capability_status_disabled),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("grant-status:${requirement.key}"),
        )
    }
}

private fun permissionLabelRes(requirement: AndroidPermissionRequirement): Int = when (requirement.key) {
    "sms" -> UiR.string.capability_permission_sms_read
    "sms-send" -> UiR.string.capability_permission_sms_send
    "sms-subscription" -> UiR.string.capability_permission_phone_state
    "notifications" -> UiR.string.capability_permission_notification
    "call-log" -> UiR.string.capability_permission_call_log
    "accessibility" -> UiR.string.capability_permission_accessibility
    else -> requirement.labelRes
}

private data class BuiltInPermissionActions(val requestable: Set<String>, val onClick: (String) -> Unit)

@Composable
private fun rememberBuiltInPermissionActions(
    requirements: List<AndroidPermissionRequirement>,
    ready: Set<String>,
    refresh: () -> Unit,
): BuiltInPermissionActions {
    val context = LocalContext.current
    val history = remember(context) { DeviceCapabilityPermissionRequests(context) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var hadRationale by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        pending?.let { history.recordResult(it, hadRationale, granted) }
        pending = null
        revision++
        refresh()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { revision++ }
    // 从系统设置获得权限时同步清除之前的拒绝记录。
    LaunchedEffect(requirements, ready, history) {
        requirements.asSequence().filter { it.key in ready }.mapNotNull { it.manifestPermission }.forEach(history::clearDenial)
    }
    val requestable = remember(requirements, ready, history, revision) {
        requirements.asSequence().filterNot { it.key in ready }.mapNotNull { it.manifestPermission }
            .filter(history::canRequest).toSet()
    }
    return BuiltInPermissionActions(requestable) action@{ permission ->
        if (pending != null) return@action
        if (history.canRequest(permission)) {
            pending = permission
            hadRationale = history.showsRationale(permission)
            if (launchRuntimePermission { launcher.launch(permission) }) return@action
            pending = null
        }
        openPermissionSettings(context, DeviceCapabilityGrantKind.RUNTIME_PERMISSION)
    }
}

private fun launchRuntimePermission(launch: () -> Unit): Boolean = try {
    launch()
    true
} catch (failure: ActivityNotFoundException) {
    Log.w(LOG_TAG, "系统权限弹窗不可用", failure)
    false
} catch (failure: SecurityException) {
    Log.w(LOG_TAG, "系统禁止申请权限", failure)
    false
}

private fun openPermissionSettings(context: Context, kind: DeviceCapabilityGrantKind) {
    val intent = when (kind) {
        DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        DeviceCapabilityGrantKind.NOTIFICATION_ACCESS -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        DeviceCapabilityGrantKind.RUNTIME_PERMISSION -> Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
        DeviceCapabilityGrantKind.MEDIA_PROJECTION -> return
    }
    val activity = context.permissionActivity()
    if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        (activity ?: context).startActivity(intent)
    } catch (failure: ActivityNotFoundException) {
        Log.w(LOG_TAG, "系统权限设置入口不可用", failure)
    } catch (failure: SecurityException) {
        Log.w(LOG_TAG, "系统禁止打开权限设置", failure)
    }
}
