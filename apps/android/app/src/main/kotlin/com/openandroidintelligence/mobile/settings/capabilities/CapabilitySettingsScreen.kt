package com.openandroidintelligence.mobile.settings.capabilities

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import com.openandroidintelligence.capability.RemoteScreenCaptureRegistry
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.control.ScreenHostRegistry
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.LocalSettingsRuntime
import com.openandroidintelligence.mobile.PlatformSettingsEnvironment
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.plugins.AndroidPermissionRequirement
import com.openandroidintelligence.mobile.plugins.CapabilityAuthorizationControls
import com.openandroidintelligence.mobile.plugins.CapabilitySnapshot
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantInspector
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantKind
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantState
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityIdentity
import com.openandroidintelligence.mobile.plugins.DeviceCapabilitySyncState
import com.openandroidintelligence.mobile.plugins.ProductionPluginHost
import com.openandroidintelligence.mobile.plugins.VerifiedCapability
import com.openandroidintelligence.mobile.plugins.androidPermissionRequirements
import com.openandroidintelligence.mobile.plugins.isNotificationListenerReady
import com.openandroidintelligence.mobile.plugins.manualGrantGuidance
import com.openandroidintelligence.mobile.plugins.needsFallbackConsent
import com.openandroidintelligence.mobile.plugins.openNotificationAccessSettings
import com.openandroidintelligence.mobile.screen.accessibilityServiceDisconnected
import com.openandroidintelligence.mobile.screen.accessibilityServiceReady
import com.openandroidintelligence.mobile.screen.probeAccessibilityBinding
import com.openandroidintelligence.mobile.settings.SectionLabel
import com.openandroidintelligence.mobile.settings.SettingsPageColumn
import com.openandroidintelligence.mobile.settings.SettingsPageScaffold
import com.openandroidintelligence.notification.control.NotificationControlRegistry
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop

/** 第三方插件的能力详情独立于内建四页。 */
@Composable
internal fun CapabilitySettingsScreen(
    pluginId: String,
    capability: String,
    environment: PlatformSettingsEnvironment,
    runtime: LocalSettingsRuntime?,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    onRequestScreenCaptureAuthorization: () -> Unit,
    onOpenPlugins: () -> Unit = {},
) {
    val selected = rememberPluginCapabilitySelection(environment, pluginId, capability)
    val title = selected.entries.firstOrNull()?.let { selected.titles.getValue(it.key) }
        ?: stringResource(genericCapabilityTitleRes(capability))
    SettingsPageScaffold(title = title, presentation = presentation, onBack = onBack) { padding ->
        SettingsPageColumn(contentPadding = padding) {
            CapabilityDetailContent(pluginId, selected, environment, runtime, presentation, onOpenPlugins, onRequestScreenCaptureAuthorization)
        }
    }
}

private data class PluginCapabilitySelection(
    val host: ProductionPluginHost?,
    val hostRevision: Long?,
    val entries: List<VerifiedCapability>,
    val titles: Map<String, String>,
)

@Composable
private fun rememberPluginCapabilitySelection(
    environment: PlatformSettingsEnvironment,
    pluginId: String,
    capability: String,
): PluginCapabilitySelection {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val host = remember(context, environment) { capabilityHost(context, environment) }
    val hostRevision = host?.revision?.collectAsState()?.value
    return remember(host, hostRevision, pluginId, capability, context, configuration) {
        val pluginEntries = host?.entries(pluginId).orEmpty()
        val selectedEntries = pluginEntries.filter { it.matchesRouteCapability(capability) }
        val titles = genericCapabilityTitles(pluginEntries, context::getString) { label, index ->
            context.getString(UiR.string.capability_detail_title_with_index, label, index)
        }
        PluginCapabilitySelection(host, hostRevision, selectedEntries, titles)
    }
}

private data class CapabilityEntryUi(
    val entry: VerifiedCapability,
    val title: String,
    val policy: CapabilityPolicy,
    val schemaSha256: String,
    val sortedPrimitives: List<String>,
    val draftIdentity: String,
)

/** 通用详情依次显示授权、系统权限、运行状态、Core 同步与专属设置。 */
@Composable
private fun CapabilityDetailContent(
    pluginId: String,
    selection: PluginCapabilitySelection,
    environment: PlatformSettingsEnvironment,
    runtime: LocalSettingsRuntime?,
    presentation: SettingsPresentation,
    onOpenPlugins: () -> Unit,
    onRequestScreenCaptureAuthorization: () -> Unit,
) {
    val context = LocalContext.current
    val (host, hostRevision, entries, titles) = selection
    val localState by environment.pairingGrants.state.collectAsState()
    val syncState = runtime?.capabilitySync?.collectAsState()?.value ?: DeviceCapabilitySyncState()
    val effectiveSync = syncState.forLocalState(localState?.revision ?: -1L, hostRevision ?: -1L)
    var refreshTick by remember { mutableIntStateOf(0) }
    var pollTick by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val accessibilityConnected by ScreenHostRegistry.accessibilityConnected.collectAsState()
    val captureAvailabilityRevision by RemoteScreenCaptureRegistry.availabilityRevision.collectAsState()
    val notificationBinding = NotificationControlRegistry.bindingPort()
    val notificationListenerConnected by rememberNotificationListenerConnected(notificationBinding, refreshTick to pollTick)
    val lifecycle = LocalLifecycleOwner.current
    fun refresh() {
        probeAccessibilityBinding(context)
        refreshTick++
        runCatching { runtime?.refreshCapabilities?.invoke() }
    }
    val permissions = rememberPluginPermissionRequests { text -> notice = text; refresh() }
    DisposableEffect(lifecycle, runtime) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    ObservePluginPermissionChanges(lifecycle, host, entries, refreshTick, notificationListenerConnected, ::refresh) { pollTick++ }
    val inspector = remember(
        context,
        notificationBinding,
        refreshTick,
        pollTick,
        hostRevision,
        accessibilityConnected,
        captureAvailabilityRevision,
        notificationListenerConnected,
        permissions.denied,
    ) {
        DeviceCapabilityGrantInspector(
            context = context,
            notificationAccessGranted = ::isNotificationListenerReady,
            accessibilityEnabled = { accessibilityServiceReady(context) },
            captureAuthorized = ::isPluginCaptureAvailable,
            deniedRuntimePermissions = { it in permissions.denied },
        )
    }

    notice?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }

    if (host == null) {
        // 本机策略的读取依赖插件宿主本身；这一步与 Core 是否在线无关。
        SettingsSectionCard { Text(stringResource(UiR.string.capability_detail_host_unavailable)) }
        return
    }
    if (entries.isEmpty()) {
        SettingsSectionCard {
            Text(stringResource(UiR.string.capability_detail_capability_missing), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onOpenPlugins) { Text(stringResource(UiR.string.capability_manage_plugins)) }
        }
        return
    }

    val snapshot by rememberCapabilitySnapshot(host, hostRevision, localState?.revision, accessibilityConnected,
        captureAvailabilityRevision, notificationListenerConnected, refreshTick, pollTick)
    val accessibilityScreenshotSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val capabilityRows = remember(host, hostRevision, localState, refreshTick, entries, titles) {
        entries.map { entry ->
            CapabilityEntryUi(
                entry = entry,
                title = titles.getValue(entry.key),
                policy = host.capabilityPolicy(entry.identity.pluginId, entry.key),
                schemaSha256 = Json.sha256(entry.schema),
                sortedPrimitives = entry.primitives.sorted(),
                draftIdentity = host.authorizationScope(entry, Json.of(emptyMap<String, String>())).capability,
            )
        }
    }

    PluginPolicyRows(capabilityRows, snapshot, host, onSaved = { saveError = it; refreshTick++ }, onProviderSelected = {
        saveError = it
        refresh()
    })

    CapabilityTemporaryApprovals(environment.pairingGrants, capabilityRows.mapTo(linkedSetOf()) { it.draftIdentity })

    PluginBackgroundPolicy(host, pluginId, hostRevision, localState?.revision, refreshTick) { next ->
        saveError = next
        refreshTick++
    }

    PluginPermissionSection(entries, inspector, accessibilityScreenshotSupported, onRequestScreenCaptureAuthorization,
        onRequest = permissions.request,
        onNotice = { notice = it },
    )

    PluginRuntimeStatus(entries, snapshot, effectiveSync, runtime?.capabilitySync != null)
    PluginNotificationScope(entries, presentation)
}

private fun VerifiedCapability.matchesRouteCapability(capability: String): Boolean =
    if ('@' in capability) key == capability else id == capability

private fun isPluginCaptureAvailable(): Boolean = try {
    RemoteScreenCaptureRegistry.source?.isAvailable == true
} catch (failure: IllegalStateException) {
    Log.w("PluginCapabilitySettings", "屏幕采集状态读取失败", failure)
    false
}

@Composable
private fun PluginNotificationScope(entries: List<VerifiedCapability>, presentation: SettingsPresentation) {
    if (entries.any { "kernel.notifications.read" in it.primitives }) NotificationReadConfiguration(presentation)
}

private data class PluginPermissionRequests(val denied: Set<String>, val request: (String) -> Unit)

@Composable
private fun rememberPluginPermissionRequests(onResult: (String) -> Unit): PluginPermissionRequests {
    val context = LocalContext.current
    var requested by remember { mutableStateOf<String?>(null) }
    var denied by remember { mutableStateOf(emptySet<String>()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        requested?.let { denied = if (granted) denied - it else denied + it }
        requested = null
        val message = if (granted) UiR.string.capability_detail_grant_result_yes else UiR.string.capability_detail_grant_result_no
        onResult(context.getString(message))
    }
    return PluginPermissionRequests(denied) { permission -> requested = permission; launcher.launch(permission) }
}

@Composable
private fun ObservePluginPermissionChanges(
    lifecycle: androidx.lifecycle.LifecycleOwner, host: ProductionPluginHost?, entries: List<VerifiedCapability>,
    refreshTick: Int, notificationConnected: Boolean, onRefresh: () -> Unit, onPoll: () -> Unit,
) {
    LaunchedEffect(lifecycle, entries) {
        lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) { delay(1_000L); onPoll() }
        }
    }
    if (host == null || entries.none { "kernel.notifications.read" in it.primitives }) return
    val notificationPolicy = NotificationControlRegistry.policyPort()
    LaunchedEffect(notificationPolicy) { notificationPolicy.observe().drop(1).collect { onRefresh() } }
    LaunchedEffect(host, notificationConnected, refreshTick) {
        val reconciled = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            host.reconcileNotificationPolicyGrant()
        }
        if (reconciled) onRefresh()
    }
}

@Composable
private fun PluginPolicyRows(
    rows: List<CapabilityEntryUi>, snapshot: CapabilitySnapshot?, host: ProductionPluginHost,
    onSaved: (String?) -> Unit, onProviderSelected: (String?) -> Unit,
) {
    val context = LocalContext.current
    SectionLabel(stringResource(UiR.string.capability_detail_policy_section))
    rows.forEach { row ->
        val entry = row.entry
        val pluginId = entry.identity.pluginId
        val status = snapshot?.findInventory(entry)?.get("status")
        SettingsSectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                key(entry.identity.pluginId, entry.identity.authorKeyFingerprint, entry.key, row.schemaSha256, entry.risk, row.sortedPrimitives) {
                    CapabilityAuthorizationControls(pluginId, entry.key, entry.risk == "read" && "kernel.screen.control" !in entry.primitives,
                        row.policy, onPolicyChange = { next ->
                            onSaved(runCatching { host.setCapabilityPolicy(pluginId, entry.key, next) }.exceptionOrNull()
                                ?.let { context.getString(UiR.string.capability_detail_policy_save_failed) })
                        },
                        title = row.title,
                    )
                }
                if (status == "PROVIDER_NOT_SELECTED" && row.policy.enabled) {
                    TextButton(onClick = {
                        onProviderSelected(runCatching { host.setCapabilityPolicy(pluginId, entry.key, row.policy) }.exceptionOrNull()
                            ?.let { context.getString(UiR.string.capability_detail_provider_select_failed) })
                    }) { Text(stringResource(UiR.string.capability_detail_select_provider)) }
                }
            }
        }
    }
}

private fun CapabilitySnapshot.findInventory(entry: VerifiedCapability) = inventory.firstOrNull {
    it["pluginId"] == entry.identity.pluginId && it["capabilityId"] == entry.id && it["capabilityVersion"] == entry.version
}

@Composable
private fun PluginRuntimeStatus(entries: List<VerifiedCapability>, snapshot: CapabilitySnapshot?, sync: DeviceCapabilitySyncState, showSync: Boolean) {
    entries.forEach { entry ->
        val local = snapshot?.findInventory(entry)
        val status = local?.get("status") as? String
        val reason = (local?.get("reason") as? String)?.takeIf(String::isNotBlank)
        SectionLabel(stringResource(UiR.string.capability_detail_runtime_status))
        SettingsSectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                Text(localAvailabilityLabel(status, reason), Modifier.testTag("capability-inventory:${entry.key}"))
                if (showSync) {
                    val diagnostic = sync.diagnostic(DeviceCapabilityIdentity(entry.identity.pluginId, entry.id, entry.version))
                    Text(capabilityDetailSyncLabel(diagnostic),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun PluginBackgroundPolicy(
    host: ProductionPluginHost, pluginId: String, hostRevision: Long?, localRevision: Long?, refreshTick: Int,
    onSaved: (String?) -> Unit,
) {
    val supports = remember(host, hostRevision, pluginId) { host.supportsBackground(pluginId) }
    if (!supports) return
    val context = LocalContext.current
    val switchDescription = stringResource(UiR.string.capability_detail_background_switch)
    val enabled = remember(host, hostRevision, localRevision, refreshTick, pluginId) { host.isBackgroundEnabled(pluginId) }
    SectionLabel(stringResource(UiR.string.conv_quick_control_jobs_sheet_title))
    SettingsSectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(UiR.string.capability_detail_background_allowed), style = MaterialTheme.typography.bodyLarge)
                Switch(checked = enabled, onCheckedChange = { next ->
                    onSaved(runCatching { host.setBackgroundEnabled(pluginId, next) }.exceptionOrNull()
                        ?.let { context.getString(UiR.string.capability_detail_background_save_failed) })
                }, modifier = Modifier.testTag("capability-background-toggle:$pluginId").semantics { contentDescription = switchDescription })
            }
            Text(stringResource(UiR.string.capability_detail_background_note),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun PluginPermissionSection(
    entries: List<VerifiedCapability>, inspector: DeviceCapabilityGrantInspector, screenshotSupported: Boolean,
    onCaptureConsent: () -> Unit, onRequest: (String) -> Unit, onNotice: (String) -> Unit,
) {
    val requirements = remember(entries, screenshotSupported) {
        entries.flatMap { androidPermissionRequirements(it.primitives, screenshotSupported) }.distinctBy { it.key }
    }
    if (requirements.isEmpty()) return
    val context = LocalContext.current
    val states = remember(inspector, requirements) { requirements.associateWith(inspector::state) }
    val showFallback = remember(requirements, states) { needsFallbackConsent(requirements) { states.getValue(it) } }
    val disconnected = states.any { (row, state) -> row.grantKind == DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE && state != DeviceCapabilityGrantState.GRANTED } &&
        accessibilityServiceDisconnected(context)
    val listenerBound = states.any { (row, state) -> row.grantKind == DeviceCapabilityGrantKind.NOTIFICATION_ACCESS && state != DeviceCapabilityGrantState.GRANTED } &&
        isPluginNotificationListenerBound()
    SectionLabel(stringResource(UiR.string.capability_detail_system_permissions))
    SettingsSectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            states.filterKeys { showFallback || !it.isFallback }.forEach { (requirement, state) ->
                val openApp = { if (!openLegacyAppSettings(context)) onNotice(manualGrantGuidance(requirement, context)) }
                GrantRequirementRow(requirement, state, disconnected, listenerBound,
                    onAction = { applyPluginPermissionAction(context, requirement, state, onRequest, onCaptureConsent, onNotice) },
                    onOpenAppSettings = openApp,
                )
            }
        }
    }
}

private fun isPluginNotificationListenerBound(): Boolean = try {
    NotificationControlRegistry.bindingPort().isListenerBound()
} catch (failure: IllegalStateException) {
    Log.w("PluginCapabilitySettings", "通知监听状态读取失败", failure)
    false
}

private fun openLegacyAppSettings(context: Context) = openSystemSettings(context,
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))

private fun applyPluginPermissionAction(
    context: Context, requirement: AndroidPermissionRequirement, state: DeviceCapabilityGrantState,
    onRequest: (String) -> Unit, onCaptureConsent: () -> Unit, onNotice: (String) -> Unit,
) {
    val opened = when (requirement.grantKind) {
        DeviceCapabilityGrantKind.RUNTIME_PERMISSION -> {
            val permission = requirement.manifestPermission
            when {
                permission == null -> false
                state == DeviceCapabilityGrantState.DENIED -> openLegacyAppSettings(context)
                else -> { onRequest(permission); true }
            }
        }
        DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE -> openSystemSettings(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        DeviceCapabilityGrantKind.NOTIFICATION_ACCESS -> openNotificationAccessSettings(context)
        DeviceCapabilityGrantKind.MEDIA_PROJECTION -> { onCaptureConsent(); true }
    }
    if (!opened) onNotice(manualGrantGuidance(requirement, context))
}

@Composable
private fun GrantRequirementRow(
    requirement: AndroidPermissionRequirement,
    state: DeviceCapabilityGrantState,
    accessibilityDisconnected: Boolean,
    notificationListenerBound: Boolean,
    onAction: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    val kind = requirement.grantKind
    val granted = state == DeviceCapabilityGrantState.GRANTED
    Text(stringResource(requirement.labelRes), style = MaterialTheme.typography.titleSmall)
    Text(
        stringResource(grantStatusRes(kind, state, accessibilityDisconnected, notificationListenerBound)),
        modifier = Modifier.testTag("capability-grant-status:${requirement.key}"),
        color = if (granted) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(stringResource(requirement.purposeRes), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (!granted || kind == DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE || kind == DeviceCapabilityGrantKind.NOTIFICATION_ACCESS) {
        TextButton(onClick = onAction, modifier = Modifier.testTag("grant-action:${requirement.key}")) {
            Text(stringResource(grantActionRes(kind, state)))
        }
    }
    if (kind == DeviceCapabilityGrantKind.RUNTIME_PERMISSION) {
        TextButton(onClick = onOpenAppSettings) { Text(stringResource(UiR.string.capability_detail_open_app_permissions)) }
    }
}

@StringRes
private fun grantStatusRes(
    kind: DeviceCapabilityGrantKind, state: DeviceCapabilityGrantState,
    accessibilityDisconnected: Boolean, notificationListenerBound: Boolean,
): Int {
    if (state == DeviceCapabilityGrantState.GRANTED) return UiR.string.capability_detail_grant_ready
    // 服务已授权但断连时，保留对应的恢复提示。
    return when {
        kind == DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE && accessibilityDisconnected ->
            UiR.string.capability_detail_grant_accessibility_disconnected
        kind == DeviceCapabilityGrantKind.NOTIFICATION_ACCESS && notificationListenerBound ->
            UiR.string.perm_notification_listener_disconnected
        state == DeviceCapabilityGrantState.NOT_REQUESTED -> UiR.string.capability_detail_grant_not_requested
        state == DeviceCapabilityGrantState.DENIED -> UiR.string.capability_detail_grant_denied
        state == DeviceCapabilityGrantState.REQUIRES_SETTINGS -> UiR.string.capability_detail_grant_settings_required
        else -> UiR.string.capability_detail_grant_projection_required
    }
}

@StringRes
private fun grantActionRes(kind: DeviceCapabilityGrantKind, state: DeviceCapabilityGrantState): Int = when (kind) {
    DeviceCapabilityGrantKind.RUNTIME_PERMISSION ->
        if (state == DeviceCapabilityGrantState.DENIED) UiR.string.capability_action_open_settings else UiR.string.capability_detail_request_permission
    DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE, DeviceCapabilityGrantKind.NOTIFICATION_ACCESS ->
        UiR.string.capability_action_open_settings
    DeviceCapabilityGrantKind.MEDIA_PROJECTION -> UiR.string.capability_detail_projection_action
}

private fun openSystemSettings(context: Context, intent: Intent): Boolean = runCatching {
    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
}.getOrDefault(false)
