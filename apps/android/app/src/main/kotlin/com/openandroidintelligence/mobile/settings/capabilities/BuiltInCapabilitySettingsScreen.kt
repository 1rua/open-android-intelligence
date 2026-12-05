package com.openandroidintelligence.mobile.settings.capabilities

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openandroidintelligence.control.ScreenHostRegistry
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.LocalSettingsRuntime
import com.openandroidintelligence.mobile.PlatformSettingsEnvironment
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.plugins.AndroidPermissionRequirement
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantInspector
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantKind
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantState
import com.openandroidintelligence.mobile.plugins.ProductionPluginHost
import com.openandroidintelligence.mobile.plugins.androidPermissionRequirements
import com.openandroidintelligence.mobile.plugins.isNotificationListenerReady
import com.openandroidintelligence.mobile.screen.accessibilityServiceReady
import com.openandroidintelligence.mobile.screen.probeAccessibilityBinding
import com.openandroidintelligence.mobile.settings.SettingsPageColumn
import com.openandroidintelligence.mobile.settings.SettingsPageScaffold
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BuiltInCapabilitySettingsScreen(
    group: BuiltInDeviceCapability,
    environment: PlatformSettingsEnvironment,
    runtime: LocalSettingsRuntime?,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val host = capabilityHost(context, environment)
    val grant by environment.pairingGrants.state.collectAsState()
    val policy = remember(host, grant, group) {
        host?.deviceCapabilityPolicy(group) ?: group.normalize(CapabilityPolicy(enabled = false))
    }
    val status = rememberDeviceCapabilityReadiness(group, host, policy)
    val scope = rememberCoroutineScope()
    var saving by remember(host, group) { mutableStateOf(false) }
    var saveFailed by remember(host, group) { mutableStateOf(false) }
    fun update(next: CapabilityPolicy) {
        if (host == null || saving || next == policy) return
        saving = true
        saveFailed = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) { host.setDeviceCapabilityPolicy(group, next, expectedPolicy = policy) }
                runtime?.refreshCapabilities?.invoke()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IOException) {
                saveFailed = true
                Log.w("DeviceCapabilitySettings", "本机能力策略写入失败", failure)
            } catch (failure: IllegalStateException) {
                saveFailed = true
                Log.w("DeviceCapabilitySettings", "本机能力策略写入失败", failure)
            } finally {
                saving = false
            }
        }
    }
    CapabilityDetailLayout(group, policy, status, host != null && !saving, presentation, onBack, ::update, saveFailed = saveFailed)
}

@Composable
internal fun CapabilityDetailLayout(
    group: BuiltInDeviceCapability,
    policy: CapabilityPolicy,
    readiness: DeviceCapabilityReadiness,
    editable: Boolean,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    onPolicyChange: (CapabilityPolicy) -> Unit,
    saveFailed: Boolean = false,
    configuration: @Composable () -> Unit = { BuiltInCapabilityConfiguration(group, presentation) },
) {
    val title = stringResource(group.titleRes())
    val saveError = if (saveFailed) stringResource(UiR.string.settings_audit_failed) else null
    SettingsPageScaffold(title, presentation, onBack, topTitle = {
        Column {
            Text(title, style = MaterialTheme.typography.titleLarge)
            CapabilityStatusText(policy.enabled && readiness.available, Modifier.testTag("capability-effective-status:${group.routeKey}"))
        }
    }, topActions = {
        Switch(
            checked = policy.enabled,
            onCheckedChange = { onPolicyChange(policy.copy(enabled = it)) },
            enabled = editable,
            modifier = Modifier.padding(end = Dimensions.SpaceMedium).testTag("capability-page-enabled:${group.routeKey}")
                .semantics {
                    contentDescription = title
                    if (saveError != null) error(saveError)
                },
        )
    }) { padding ->
        SettingsPageColumn(padding) {
            AuthorizationModeCard(group, policy.mode, editable) { onPolicyChange(policy.copy(mode = it)) }
            configuration()
            SystemPermissionCard(pagePermissionRequirements(group, policy.mode), readiness.permissions)
        }
    }
}

@Composable
private fun CapabilityStatusText(effective: Boolean, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(if (effective) UiR.string.capability_status_enabled else UiR.string.capability_status_disabled),
        color = if (effective) LocalAppStateColors.current.success else MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.labelLarge,
        modifier = modifier,
    )
}

@Composable
private fun AuthorizationModeCard(
    group: BuiltInDeviceCapability,
    mode: CapabilityAuthorizationMode,
    editable: Boolean,
    onModeChange: (CapabilityAuthorizationMode) -> Unit,
) {
    var expanded by rememberSaveable(group) { mutableStateOf(false) }
    val rotation = rememberExpandChevronRotation(expanded)
    SettingsSectionCard(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
        androidx.compose.foundation.layout.Box {
            com.openandroidintelligence.conversation.components.SettingsListItem(
                headline = stringResource(mode.labelRes()),
                onClick = { expanded = !expanded },
                trailing = {
                    Icon(Icons.Default.ExpandMore, null, Modifier.graphicsLayer { rotationZ = rotation })
                },
                modifier = Modifier.testTag("capability-mode-card:${group.routeKey}"),
            )
        }
        ExpandableRegion(expanded, modifier = Modifier.selectableGroup()) {
            group.modes.forEach { option ->
                ModeOption(option, mode == option, editable, "capability-mode:${group.routeKey}:${option.name}") { onModeChange(option) }
            }
        }
    }
}

@Composable
private fun ModeOption(mode: CapabilityAuthorizationMode, selected: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectable(selected, enabled, Role.RadioButton, onClick)
            .testTag(tag).padding(vertical = Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Column {
            Text(stringResource(mode.labelRes()), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(mode.descriptionRes()), style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun needsSmsConfirmation(group: BuiltInDeviceCapability, mode: CapabilityAuthorizationMode): Boolean =
    group == BuiltInDeviceCapability.SMS && mode == CapabilityAuthorizationMode.MANUAL

private val smsConfirmationPermission = AndroidPermissionRequirement(
    key = "accessibility",
    labelRes = UiR.string.capability_permission_accessibility,
    grantKind = DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE,
    purposeRes = UiR.string.capability_mode_manual_desc,
)

internal fun pagePermissionRequirements(group: BuiltInDeviceCapability, mode: CapabilityAuthorizationMode): List<AndroidPermissionRequirement> =
    androidPermissionRequirements(group.requiredOperations(mode).map { it.primitive }.toSet())
        .filterNot { it.grantKind == DeviceCapabilityGrantKind.MEDIA_PROJECTION } +
        listOfNotNull(smsConfirmationPermission.takeIf { needsSmsConfirmation(group, mode) })

internal data class DeviceCapabilityReadiness(val available: Boolean, val permissions: Set<String>)

internal fun pageIsReady(group: BuiltInDeviceCapability, mode: CapabilityAuthorizationMode, readyOperations: Set<String>, permissions: Set<String>): Boolean =
    group.requiredOperations(mode).all { it.id in readyOperations } &&
        pagePermissionRequirements(group, mode).all { it.key in permissions }

@Composable
private fun rememberDeviceCapabilityReadiness(group: BuiltInDeviceCapability, host: ProductionPluginHost?, policy: CapabilityPolicy): DeviceCapabilityReadiness {
    val context = LocalContext.current
    val resumeGeneration = rememberCapabilityResume(context)
    val hostRevision = host?.revision?.collectAsState()?.value
    val accessibility by ScreenHostRegistry.accessibilityConnected.collectAsState()
    val listenerConnected by rememberNotificationListenerConnected(refreshKey = resumeGeneration)
    val confirmationRevision = if (needsSmsConfirmation(group, policy.mode)) {
        PhoneLocalControlUiRegistry.changes.collectAsState().value to resumeGeneration
    } else null
    return key(group, host, policy.mode, policy.enabled, confirmationRevision) {
        val facts by produceState(DeviceCapabilityReadiness(false, emptySet()), hostRevision, resumeGeneration, accessibility, listenerConnected) {
            value = withContext(Dispatchers.IO) { readDeviceCapabilityReadiness(context, group, host, policy.mode) }
        }
        facts
    }
}

@Composable
private fun rememberCapabilityResume(context: Context): Int {
    var generation by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                probeAccessibilityBinding(context)
                generation++
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return generation
}

internal fun readDeviceCapabilityReadiness(
    context: Context, group: BuiltInDeviceCapability, host: ProductionPluginHost?, mode: CapabilityAuthorizationMode,
): DeviceCapabilityReadiness {
    val inspector = DeviceCapabilityGrantInspector(context, ::isNotificationListenerReady, accessibilityEnabled = {
        accessibilityServiceReady(context) && (!needsSmsConfirmation(group, mode) || PhoneLocalControlUiRegistry.current != null)
    }, captureAuthorized = { false })
    val permissions = pagePermissionRequirements(group, mode).filter { inspector.state(it) == DeviceCapabilityGrantState.GRANTED }
        .mapTo(linkedSetOf()) { it.key }
    if (group == BuiltInDeviceCapability.NOTIFICATION) host?.reconcileNotificationPolicyGrant()
    val ready = host?.readyDeviceOperations(group, mode).orEmpty()
    return DeviceCapabilityReadiness(pageIsReady(group, mode, ready, permissions), permissions)
}

@Composable
private fun SystemPermissionCard(requirements: List<AndroidPermissionRequirement>, ready: Set<String>) {
    val context = LocalContext.current
    SettingsSectionCard(modifier = Modifier.testTag("capability-system-permissions")) {
        requirements.forEachIndexed { index, requirement ->
            if (index > 0) HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceSmall), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(permissionLabelRes(requirement)), style = MaterialTheme.typography.bodyLarge)
                    Text(stringResource(if (requirement.key in ready) UiR.string.capability_status_ready else UiR.string.capability_status_disabled))
                }
                TextButton(onClick = { openPermissionSettings(context, requirement.grantKind) }, modifier = Modifier.testTag("grant-action:${requirement.key}")) {
                    Text(stringResource(UiR.string.capability_action_open_settings))
                }
            }
        }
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

private fun openPermissionSettings(context: Context, kind: DeviceCapabilityGrantKind) {
    val intent = when (kind) {
        DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        DeviceCapabilityGrantKind.NOTIFICATION_ACCESS -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        DeviceCapabilityGrantKind.RUNTIME_PERMISSION -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        DeviceCapabilityGrantKind.MEDIA_PROJECTION -> return
    }
    try {
        context.startActivity(intent)
    } catch (failure: ActivityNotFoundException) {
        Log.w("DeviceCapabilitySettings", "系统权限设置入口不可用", failure)
    }
}

private fun CapabilityAuthorizationMode.labelRes(): Int = when (this) {
    CapabilityAuthorizationMode.READ_ONLY -> UiR.string.capability_mode_read_only
    CapabilityAuthorizationMode.MANUAL -> UiR.string.capability_mode_manual
    CapabilityAuthorizationMode.AUTOMATIC -> UiR.string.capability_mode_automatic
}

private fun CapabilityAuthorizationMode.descriptionRes(): Int = when (this) {
    CapabilityAuthorizationMode.READ_ONLY -> UiR.string.capability_mode_read_only_desc
    CapabilityAuthorizationMode.MANUAL -> UiR.string.capability_mode_manual_desc
    CapabilityAuthorizationMode.AUTOMATIC -> UiR.string.capability_mode_automatic_desc
}
