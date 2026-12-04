package com.openandroidintelligence.mobile.settings.capabilities

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.PlatformSettingsEnvironment
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.deviceCapabilityReasonLabel
import com.openandroidintelligence.mobile.notifications.NotificationCollectionScreen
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
import com.openandroidintelligence.mobile.plugins.capabilityStatusLabel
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
    SettingsPageScaffold(title = capability.substringBefore('@'), presentation = presentation, onBack = onBack) { padding ->
        SettingsPageColumn(contentPadding = padding) {
            CapabilityDetailContent(pluginId, capability, environment, runtime, presentation, onOpenPlugins, onRequestScreenCaptureAuthorization)
        }
    }
}

private data class CapabilityEntryUi(
    val entry: VerifiedCapability,
    val policy: CapabilityPolicy,
    val schemaSha256: String,
    val sortedPrimitives: List<String>,
    val draftIdentity: String,
)

/** 一项能力的完整详情：开关与授权模式 → 系统权限 → 运行状态 → Core 同步 → 专属设置。
 *
 * 四条事实各自独立呈现，任何一条缺失都指名缺的是什么；不出现能力 ID、提供者标识或参数摘要。
 */
@Composable
private fun CapabilityDetailContent(
    pluginId: String,
    capability: String,
    environment: PlatformSettingsEnvironment,
    runtime: LocalSettingsRuntime?,
    presentation: SettingsPresentation,
    onOpenPlugins: () -> Unit,
    onRequestScreenCaptureAuthorization: () -> Unit,
) {
    val context = LocalContext.current
    val host = remember(context, environment) { capabilityHost(context, environment) }
    val observedHost = remember(context) {
        (context.applicationContext as? OpenAndroidIntelligenceApplication)?.pluginHost
    }
    val hostRevision = observedHost?.revision?.collectAsState()?.value
    val localState by environment.pairingGrants.state.collectAsState()
    val syncState = runtime?.capabilitySync?.collectAsState()?.value ?: DeviceCapabilitySyncState()
    val effectiveSync = syncState.forLocalState(localState?.revision ?: -1L, hostRevision ?: -1L)
    val entries = remember(host, hostRevision, pluginId, capability) {
        host?.entries(pluginId).orEmpty().filter { it.matchesRouteCapability(capability) }
    }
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
        SettingsSectionCard { Text("插件运行环境未连接，暂时无法读取或修改本机设置。") }
        return
    }
    if (entries.isEmpty()) {
        SettingsSectionCard {
            Text("看不到这项能力的提供者。请确认对应插件仍然安装并启用。", color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onOpenPlugins) { Text("打开插件管理") }
        }
        return
    }

    val snapshot by rememberCapabilitySnapshot(host, hostRevision, localState?.revision, accessibilityConnected,
        captureAvailabilityRevision, notificationListenerConnected, refreshTick, pollTick)
    val accessibilityScreenshotSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val capabilityRows = remember(host, hostRevision, localState, refreshTick, entries) {
        entries.map { entry ->
            CapabilityEntryUi(
                entry = entry,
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
    PluginNotificationScope(entries, host, pluginId, presentation, ::refresh)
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
private fun PluginNotificationScope(
    entries: List<VerifiedCapability>, host: ProductionPluginHost, pluginId: String,
    presentation: SettingsPresentation, onRefresh: () -> Unit,
) {
    // 采集范围按**原语**判定，而不是按插件 ID。
    //
    // `NotificationsReadPrimitive` 实际执行的是这一份全安装共享的采集策略，任何声明了
    // `kernel.notifications.read` 的提供者都受它约束。只按官方插件 ID 判定会让第三方通知
    // 提供者的详情页失去这个编辑入口，用户将无法配置真正生效的范围。
    if (entries.none { "kernel.notifications.read" in it.primitives }) return
    SectionLabel("通知采集范围")
    SettingsSectionCard {
        NotificationCollectionScreen(
            policy = NotificationControlRegistry.policyPort(),
            binding = NotificationControlRegistry.bindingPort(),
            onBack = {},
            presentation = presentation,
            embedded = true,
            onGrantChanged = { granted ->
                runCatching { host.syncNotificationCapabilitiesWithPolicyGrant(granted, targetPluginId = pluginId) }
                onRefresh()
            },
        )
    }
}

private data class PluginPermissionRequests(val denied: Set<String>, val request: (String) -> Unit)

@Composable
private fun rememberPluginPermissionRequests(onResult: (String) -> Unit): PluginPermissionRequests {
    var requested by remember { mutableStateOf<String?>(null) }
    var denied by remember { mutableStateOf(emptySet<String>()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        requested?.let { denied = if (granted) denied - it else denied + it }
        requested = null
        onResult(if (granted) "系统权限已授予；本机能力设置保持原样。"
            else "系统权限未授予；本机能力设置保持原样，可在应用权限设置中检查。")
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
    SectionLabel("能力")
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
                                ?.let { "本机授权设置未能保存，请检查存储后重试。" })
                        },
                    )
                }
                if (status == "PROVIDER_NOT_SELECTED" && row.policy.enabled) {
                    TextButton(onClick = {
                        onProviderSelected(runCatching { host.setCapabilityPolicy(pluginId, entry.key, row.policy) }.exceptionOrNull()
                            ?.let { "未能选择此提供者，请检查插件状态后重试。" })
                    }) { Text("使用此插件提供这项能力") }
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
        SectionLabel("运行状态")
        SettingsSectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                Text(localAvailabilityLabel(status, reason), Modifier.testTag("capability-inventory:${entry.key}"))
                if (showSync) {
                    val diagnostic = sync.diagnostic(DeviceCapabilityIdentity(entry.identity.pluginId, entry.id, entry.version))
                    Text("Core 同步：${capabilityStatusLabel(diagnostic.status, diagnostic.reason)}",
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
    val enabled = remember(host, hostRevision, localRevision, refreshTick, pluginId) { host.isBackgroundEnabled(pluginId) }
    SectionLabel("后台任务")
    SettingsSectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("允许后台任务", style = MaterialTheme.typography.bodyLarge)
                Switch(checked = enabled, onCheckedChange = { next ->
                    onSaved(runCatching { host.setBackgroundEnabled(pluginId, next) }.exceptionOrNull()?.let { "后台任务许可未能保存，请稍后重试。" })
                }, modifier = Modifier.testTag("capability-background-toggle:$pluginId").semantics { contentDescription = "允许后台任务开关" })
            }
            Text("定时与后台操作需要这项单独许可；普通查询不需要。它与上方能力开关、系统权限分别生效。",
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
    SectionLabel("Android 系统权限")
    SettingsSectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            states.filterKeys { showFallback || !it.isFallback }.forEach { (requirement, state) ->
                val openApp = { if (!openLegacyAppSettings(context)) onNotice(manualGrantGuidance(requirement)) }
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
    if (!opened) onNotice(manualGrantGuidance(requirement))
}

internal fun localAvailabilityLabel(status: String?, reason: String?): String {
    val label = when (status) {
        "READY" -> "已就绪"
        "PLUGIN_DISABLED" -> "插件未启用"
        "LOCAL_GRANT_REQUIRED" -> "未获手机授权"
        "ANDROID_PERMISSION_REQUIRED" -> "系统权限或服务未就绪"
        "PROVIDER_NOT_SELECTED" -> "尚未选择提供者"
        "PROVIDER_UNAVAILABLE" -> "手机服务未就绪"
        else -> "暂不可用"
    }
    return if (reason.isNullOrBlank()) label else "$label；${deviceCapabilityReasonLabel(reason)}"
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
    Text(requirement.label, style = MaterialTheme.typography.titleSmall)
    Text(
        when {
            // 无障碍已开启但服务断连时，说明真实处境，而不是笼统的“需开启”。
            requirement.grantKind == DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE &&
                state != DeviceCapabilityGrantState.GRANTED && accessibilityDisconnected ->
                "服务已开启但当前未连接，请回到无障碍设置确认服务显示「已连接」"
            requirement.grantKind == DeviceCapabilityGrantKind.NOTIFICATION_ACCESS &&
                state != DeviceCapabilityGrantState.GRANTED && notificationListenerBound ->
                stringResource(UiR.string.perm_notification_listener_disconnected)
            state == DeviceCapabilityGrantState.GRANTED -> "系统权限或服务已就绪"
            state == DeviceCapabilityGrantState.NOT_REQUESTED -> "权限尚未授予"
            state == DeviceCapabilityGrantState.DENIED -> "权限被拒绝"
            state == DeviceCapabilityGrantState.REQUIRES_SETTINGS -> "需在系统设置中开启"
            else -> "需要屏幕共享授权"
        },
        modifier = Modifier.testTag("capability-grant-status:${requirement.key}"),
        color = if (state == DeviceCapabilityGrantState.GRANTED) MaterialTheme.colorScheme.onSurface
        else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(requirement.purpose, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (state != DeviceCapabilityGrantState.GRANTED ||
        requirement.grantKind == DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE ||
        requirement.grantKind == DeviceCapabilityGrantKind.NOTIFICATION_ACCESS) {
        TextButton(onClick = onAction, modifier = Modifier.testTag("grant-action:${requirement.key}")) {
            Text(when (requirement.grantKind) {
                DeviceCapabilityGrantKind.RUNTIME_PERMISSION -> if (state == DeviceCapabilityGrantState.DENIED) "前往系统设置" else "申请系统权限"
                DeviceCapabilityGrantKind.ACCESSIBILITY_SERVICE -> "打开无障碍设置"
                DeviceCapabilityGrantKind.NOTIFICATION_ACCESS -> "打开通知使用权设置"
                DeviceCapabilityGrantKind.MEDIA_PROJECTION -> "发起屏幕共享授权"
            })
        }
    }
    if (requirement.grantKind == DeviceCapabilityGrantKind.RUNTIME_PERMISSION) {
        TextButton(onClick = onOpenAppSettings) { Text("打开应用权限设置") }
    }
}

private fun openSystemSettings(context: Context, intent: Intent): Boolean = runCatching {
    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
}.getOrDefault(false)
