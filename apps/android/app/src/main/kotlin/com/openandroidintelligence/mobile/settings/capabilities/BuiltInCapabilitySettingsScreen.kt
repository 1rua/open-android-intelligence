package com.openandroidintelligence.mobile.settings.capabilities

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openandroidintelligence.control.ScreenHostRegistry
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.LocalSettingsRuntime
import com.openandroidintelligence.mobile.PlatformSettingsEnvironment
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantInspector
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantState
import com.openandroidintelligence.mobile.plugins.ProductionPluginHost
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
    var permissionRevision by remember { mutableIntStateOf(0) }
    val status = rememberDeviceCapabilityReadiness(group, host, policy, permissionRevision)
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
    CapabilityDetailLayout(group, policy, status, host != null && !saving, presentation, onBack, ::update,
        saveFailed = saveFailed,
        onPermissionResult = {
            permissionRevision++
            host?.notifyCapabilityStateChanged()
            runtime?.refreshCapabilities?.invoke()
        },
        coreFooter = { BuiltInCapabilityCoreFooter(group, presentation) },
    ) { BuiltInCapabilityConfiguration(group, presentation, environment.devicePush) }
}

@Composable
private fun BuiltInCapabilityCoreFooter(group: BuiltInDeviceCapability, presentation: SettingsPresentation) {
    if (group == BuiltInDeviceCapability.NOTIFICATION) NotificationReadScopeInlineSection(presentation)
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
    onPermissionResult: () -> Unit = {},
    coreFooter: @Composable () -> Unit = {},
    configuration: @Composable () -> Unit,
) {
    val title = stringResource(group.titleRes())
    SettingsPageScaffold(title, presentation, onBack, backDescription = stringResource(UiR.string.common_action_back)) { padding ->
        SettingsPageColumn(padding, modifier = Modifier.testTag("capability-detail-menu")) {
            SettingsSectionCard(
                modifier = Modifier.testTag("capability-core-card:${group.routeKey}"),
                contentPadding = PaddingValues(Dimensions.SpaceMedium),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact)) {
                    CapabilityOverviewRow(group, title, policy, readiness.available, editable, saveFailed, onPolicyChange)
                    CapabilityAuthorizationModeCard(group, policy, editable, presentation, onPolicyChange)
                    coreFooter()
                }
            }
            if (group == BuiltInDeviceCapability.NOTIFICATION || group == BuiltInDeviceCapability.SMS) {
                configuration()
            }
            BuiltInCapabilitySystemPermissions(group, policy.mode, readiness.permissions, presentation, onPermissionResult)
        }
    }
}

@Composable
private fun CapabilityOverviewRow(
    group: BuiltInDeviceCapability,
    title: String,
    policy: CapabilityPolicy,
    available: Boolean,
    editable: Boolean,
    saveFailed: Boolean,
    onPolicyChange: (CapabilityPolicy) -> Unit,
) {
    val saveError = if (saveFailed) stringResource(UiR.string.settings_audit_failed) else null
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
            Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("capability-detail-title"))
            CapabilityStatusText(policy.enabled && available, Modifier.testTag("capability-effective-status:${group.routeKey}"))
        }
        Switch(
            checked = policy.enabled,
            onCheckedChange = { onPolicyChange(policy.copy(enabled = it)) },
            enabled = editable,
            modifier = Modifier.testTag("capability-page-enabled:${group.routeKey}").semantics {
                contentDescription = title
                if (saveError != null) error(saveError)
            },
        )
    }
}

@Composable
private fun CapabilityStatusText(effective: Boolean, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(if (effective) UiR.string.capability_status_enabled else UiR.string.capability_status_disabled),
        color = if (effective) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
        modifier = modifier,
    )
}

private fun needsSmsConfirmation(group: BuiltInDeviceCapability, mode: CapabilityAuthorizationMode): Boolean =
    group == BuiltInDeviceCapability.SMS && mode == CapabilityAuthorizationMode.MANUAL

internal fun manualSmsConfirmationReady(context: Context): Boolean =
    accessibilityServiceReady(context) && PhoneLocalControlUiRegistry.current != null

internal data class DeviceCapabilityReadiness(val available: Boolean, val permissions: Set<String>)

internal fun pageIsReady(
    group: BuiltInDeviceCapability,
    mode: CapabilityAuthorizationMode,
    readyOperations: Set<String>,
    permissions: Set<String>,
    manualConfirmationReady: Boolean = false,
): Boolean = group.requiredOperations(mode).all { it.id in readyOperations } &&
    builtInSystemPermissionRequirements(group, mode).all { it.key in permissions } &&
    (!needsSmsConfirmation(group, mode) || manualConfirmationReady)

@Composable
private fun rememberDeviceCapabilityReadiness(
    group: BuiltInDeviceCapability,
    host: ProductionPluginHost?,
    policy: CapabilityPolicy,
    permissionRevision: Int,
): DeviceCapabilityReadiness {
    val context = LocalContext.current
    val refreshKey = rememberCapabilityResume(context) to permissionRevision
    val hostRevision = host?.revision?.collectAsState()?.value
    val accessibility by ScreenHostRegistry.accessibilityConnected.collectAsState()
    val listenerConnected by rememberNotificationListenerConnected(refreshKey = refreshKey)
    val confirmationRevision = if (needsSmsConfirmation(group, policy.mode)) {
        PhoneLocalControlUiRegistry.changes.collectAsState().value
    } else null
    return key(group, host, policy.mode, policy.enabled, confirmationRevision) {
        val facts by produceState(DeviceCapabilityReadiness(false, emptySet()), hostRevision, refreshKey, accessibility, listenerConnected) {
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
    val inspector = DeviceCapabilityGrantInspector(context, ::isNotificationListenerReady,
        accessibilityEnabled = { accessibilityServiceReady(context) }, captureAuthorized = { false })
    val permissions = builtInSystemPermissionRequirements(group, mode)
        .filter { inspector.state(it) == DeviceCapabilityGrantState.GRANTED }
        .mapTo(linkedSetOf()) { it.key }
    if (group == BuiltInDeviceCapability.NOTIFICATION) host?.reconcileNotificationPolicyGrant()
    val ready = host?.readyDeviceOperations(group, mode).orEmpty()
    val confirmationReady = needsSmsConfirmation(group, mode) && manualSmsConfirmationReady(context)
    return DeviceCapabilityReadiness(pageIsReady(group, mode, ready, permissions, confirmationReady), permissions)
}
