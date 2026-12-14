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
import androidx.compose.runtime.withFrameNanos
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
import com.openandroidintelligence.design.components.AppLoadingIndicator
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BuiltInCapabilitySettingsScreen(
    group: BuiltInDeviceCapability,
    environment: PlatformSettingsEnvironment,
    runtime: LocalSettingsRuntime?,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    host: ProductionPluginHost? = capabilityHost(LocalContext.current, environment),
) {
    val grant = rememberCommittedGrant(environment.pairingGrants)
    if (host != null && grant == null) {
        SettingsPageScaffold(stringResource(group.titleRes()), presentation, onBack) { padding ->
            SettingsPageColumn(padding) { AppLoadingIndicator() }
        }
        return
    }
    val editor = remember(host, group, environment.pairingGrants) { CapabilityPolicyEditor() }
    val saved = grant?.takeIf { host != null }?.capabilityPolicy(group.policyKey)
    val policy = editor.requested ?: group.normalize(saved ?: CapabilityPolicy(enabled = false))
    var permissionRevision by remember { mutableIntStateOf(0) }
    val status = rememberDeviceCapabilityReadiness(group, host, policy, permissionRevision, editor.requested != null)
    val scope = rememberCoroutineScope()
    fun update(next: CapabilityPolicy) {
        if (host == null || !editor.enqueue(policy, next)) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (editor.save(host, group, policy)) runtime?.refreshCapabilities?.invoke()
        }
    }
    CapabilityDetailLayout(group, policy, status, host != null, presentation, onBack, ::update,
        saveFailed = editor.failed,
        onPermissionResult = {
            permissionRevision++
            host?.notifyCapabilityStateChanged()
            runtime?.refreshCapabilities?.invoke()
        },
        coreFooter = { BuiltInCapabilityCoreFooter(group, presentation) },
    ) { BuiltInCapabilityConfiguration(group, presentation, environment.devicePush) }
}

/** 选择立即反馈。每次写入以先前确认的策略为前提，遇到外部修改或失败即停止。 */
private class CapabilityPolicyEditor {
    var requested by mutableStateOf<CapabilityPolicy?>(null)
        private set
    var failed by mutableStateOf(false)
        private set

    fun enqueue(displayed: CapabilityPolicy, next: CapabilityPolicy): Boolean {
        val pending = requested
        // 同一帧的两次点击可能来自同一份旧布局，仅应用各控件负责的字段。
        val latest = pending ?: displayed
        val updated = if (next.enabled != displayed.enabled) latest.copy(enabled = next.enabled) else latest.copy(mode = next.mode)
        if (updated == latest) return false
        requested = updated
        return pending == null
    }

    suspend fun save(host: ProductionPluginHost, group: BuiltInDeviceCapability, previous: CapabilityPolicy): Boolean {
        failed = false
        try {
            persistChanges(host, group, previous)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            recordFailure(failure)
        } catch (failure: IllegalStateException) {
            recordFailure(failure)
        } finally {
            requested = null
        }
        return !failed
    }

    private suspend fun persistChanges(host: ProductionPluginHost, group: BuiltInDeviceCapability, previous: CapabilityPolicy) {
        var expected = previous
        while (requested != expected) {
            try {
                // 每一笔都合并当前帧的选择，上一笔写入期间的追加操作也不例外。
                withFrameNanos { }
            } finally {
                // 离开页面时仍保存最后的决定，已撤回的中间授权不写入。
                val next = checkNotNull(requested)
                if (next != expected) {
                    withContext(NonCancellable) {
                        withContext(Dispatchers.IO) { host.setDeviceCapabilityPolicy(group, next, expectedPolicy = expected) }
                    }
                    expected = next
                }
            }
        }
    }

    private fun recordFailure(failure: Exception) {
        failed = true
        Log.w("DeviceCapabilitySettings", "本机能力策略写入失败", failure)
    }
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
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentPadding = PaddingValues(Dimensions.SpaceMedium),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact)) {
                    CapabilityOverviewRow(group, title, policy, readiness.available, editable, saveFailed, onPolicyChange)
                    CapabilityAuthorizationModeCard(group, policy, editable, onPolicyChange)
                    coreFooter()
                }
            }
            if (group == BuiltInDeviceCapability.NOTIFICATION || group == BuiltInDeviceCapability.SMS) {
                configuration()
            }
            // 降为只读时立即移除写权限入口。升为可写时等新权限核实后再显示。
            val permissionsMode = if (policy.mode == CapabilityAuthorizationMode.READ_ONLY) policy.mode
                else readiness.checkedMode ?: policy.mode
            BuiltInCapabilitySystemPermissions(group, permissionsMode, readiness.permissions, onPermissionResult)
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
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CapabilitySymbol(group)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("capability-detail-title"))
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
        style = MaterialTheme.typography.bodySmall,
        modifier = modifier,
    )
}

private fun needsSmsConfirmation(group: BuiltInDeviceCapability, mode: CapabilityAuthorizationMode): Boolean =
    group == BuiltInDeviceCapability.SMS && mode == CapabilityAuthorizationMode.MANUAL

internal fun manualSmsConfirmationReady(context: Context): Boolean =
    accessibilityServiceReady(context) && PhoneLocalControlUiRegistry.current != null

internal data class DeviceCapabilityReadiness(
    val available: Boolean,
    val permissions: Set<String>,
    val checkedMode: CapabilityAuthorizationMode? = null,
)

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
    saving: Boolean,
): DeviceCapabilityReadiness {
    val context = LocalContext.current
    val refreshKey = rememberCapabilityResume(context) to permissionRevision
    val hostRevision = host?.revision?.collectAsState()?.value
    val accessibility by ScreenHostRegistry.accessibilityConnected.collectAsState()
    val listenerConnected by rememberNotificationListenerConnected(refreshKey = refreshKey)
    val confirmationRevision = if (needsSmsConfirmation(group, policy.mode)) {
        PhoneLocalControlUiRegistry.changes.collectAsState().value
    } else null
    // 写入期间内核临时拒绝操作。页面保留上次核实的结果，待新模式和权限全部查完后一起发布。
    return key(group, host) {
        val facts by produceState(
            DeviceCapabilityReadiness(false, emptySet()), policy, saving, hostRevision, refreshKey,
            accessibility, listenerConnected, confirmationRevision,
        ) {
            if (!saving) {
                value = withContext(Dispatchers.IO) { readDeviceCapabilityReadiness(context, group, host, policy.mode) }
            }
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
    return DeviceCapabilityReadiness(pageIsReady(group, mode, ready, permissions, confirmationReady), permissions, mode)
}
