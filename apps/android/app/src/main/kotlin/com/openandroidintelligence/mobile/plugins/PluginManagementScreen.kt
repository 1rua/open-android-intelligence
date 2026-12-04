package com.openandroidintelligence.mobile.plugins

import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.*
import com.openandroidintelligence.conversation.components.*
import com.openandroidintelligence.conversation.theme.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.OperationNoticeBanner
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.settings.*
import com.openandroidintelligence.mobile.settings.capabilities.isBuiltInPlugin
import com.openandroidintelligence.plugin.pkg.PackageRejected
import com.openandroidintelligence.plugin.ui.*
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import java.net.URISyntaxException
import java.security.GeneralSecurityException
import java.util.UUID
import kotlinx.coroutines.*

private const val PLUGIN_MGMT_LOG_TAG = "PluginManagementScreen"

/** 安装入口条目的 testTag，供渠道策略的点击门控测试定位。 */
const val PLUGIN_INSTALL_ENTRY_TAG = "plugin-install-entry"

/** 插件运行环境未就绪这一事实的统一措辞（对用户不使用「内核」这类内部术语）。 */
const val KERNEL_ABSENT_NOTICE = "当前版本暂不支持插件运行，这里的设置无法操作"

private data class PluginCapabilityNavigator(
    val onOpenCapability: ((String, String) -> Unit)?, val onOpenScreen: (() -> Unit)?,
    val onOpenNotificationSettings: (() -> Unit)?, val onOpenAuthorizations: (() -> Unit)?,
) {
    fun canOpen(entry: VerifiedCapability): Boolean = onOpenCapability != null || onOpenAuthorizations != null ||
        (onOpenScreen != null && entry.primitives.any { it.startsWith("kernel.screen.") }) ||
        (onOpenNotificationSettings != null && "kernel.notifications.read" in entry.primitives)
    fun canOpenAny(): Boolean = onOpenCapability != null || onOpenScreen != null || onOpenNotificationSettings != null || onOpenAuthorizations != null
    fun canOpenNotifications(): Boolean = onOpenCapability != null || onOpenNotificationSettings != null || onOpenAuthorizations != null
}

private class PluginSavedDialogState(
    grantPluginState: MutableState<String?>, grantFilterState: MutableState<String?>,
    removePluginState: MutableState<String?>, invokePluginState: MutableState<String?>,
    invokeCapabilityState: MutableState<String>, showRemoteState: MutableState<Boolean>,
    sourceUrlState: MutableState<String>, sourcePinState: MutableState<String>,
    sourceDigestState: MutableState<String>, indexPluginIdState: MutableState<String>,
) {
    var grantPlugin by grantPluginState
    var grantCapabilityFilter by grantFilterState
    var removePlugin by removePluginState
    var invokePlugin by invokePluginState
    var invokeCapability by invokeCapabilityState
    var showRemote by showRemoteState
    var sourceUrl by sourceUrlState
    var sourcePin by sourcePinState
    var sourceDigest by sourceDigestState
    var indexPluginId by indexPluginIdState
}

private class PluginManagementController(
    val context: Context, val resolvedStore: PluginInstallStore,
    var app: OpenAndroidIntelligenceApplication?, var host: ProductionPluginHost?,
    var scope: CoroutineScope, var navigator: PluginCapabilityNavigator, val saved: PluginSavedDialogState,
) {
    var installed by mutableStateOf(resolvedStore.listInstalled())
    var pendingApproval by mutableStateOf<ByteArray?>(null)
    var removeDamagedPlugin by mutableStateOf<String?>(null)
    var invokeParameters by mutableStateOf("{}")
    var notice by mutableStateOf<String?>(null)
    var installing by mutableStateOf(false)

    fun refresh() { host?.reload(); installed = resolvedStore.listInstalled() }

    fun installBytes(bytes: ByteArray, approved: Boolean = false) {
        if (installing) return
        installing = true
        scope.launch {
            try {
                runPluginIoAction("PLUGIN_INSTALL_FAILED") { runInterruptible(Dispatchers.IO) { resolvedStore.install(bytes, approved) } }
                    .onSuccess { view ->
                        refresh(); pendingApproval = null
                        notice = "已安装 ${view.pluginId} v${view.version}；启用插件后，设备请求仍按各项能力的本机授权模式处理。"
                    }.onFailure { cause -> handleInstallFailure(bytes, cause) }
            } finally { installing = false }
        }
    }

    private fun handleInstallFailure(bytes: ByteArray, cause: Throwable) {
        if ((cause as? PackageRejected)?.message?.startsWith("APPROVAL_REQUIRED:") == true) {
            pendingApproval = bytes.copyOf(); notice = "更新扩大了权限或资源范围，需要确认。"
        } else notice = installFailureNotice(cause)
    }

    fun installFromUri(uri: Uri) {
        scope.launch {
            runPluginIoAction("PLUGIN_PICK_PACKAGE_FAILED") {
                runInterruptible(Dispatchers.IO) { context.contentResolver.openInputStream(uri)?.use(::readPluginPackageBytes) ?: error("SOURCE_UNAVAILABLE") }
            }.onSuccess(::installBytes).onFailure { cause -> notice = installFailureNotice(cause) }
        }
    }

    // 能力策略、提供者及系统授权均由相应能力详情统一编辑。
    fun openCapability(id: String, entry: VerifiedCapability) {
        saved.grantPlugin = null
        val nav = navigator
        when {
            nav.onOpenCapability != null -> nav.onOpenCapability.invoke(id, entry.key)
            entry.primitives.any { it.startsWith("kernel.screen.") } && nav.onOpenScreen != null -> nav.onOpenScreen.invoke()
            "kernel.notifications.read" in entry.primitives && nav.onOpenNotificationSettings != null -> nav.onOpenNotificationSettings.invoke()
            nav.onOpenAuthorizations != null -> nav.onOpenAuthorizations.invoke()
            else -> notice = "无法打开能力设置，请从设备能力与授权中配置。"
        }
    }

    fun openCapabilitiesForAction(id: String, value: PluginUiActionValue) {
        val nav = navigator
        val requested = (value as? PluginUiActionValue.CapabilityValue)?.capability
        val matches = filterCapabilityMatches(host?.entries(id).orEmpty(), requested)
        when {
            matches.size == 1 -> openCapability(id, matches.single())
            matches.isNotEmpty() -> { saved.grantCapabilityFilter = requested; saved.grantPlugin = id }
            requested != null -> notice = "插件请求的能力未声明，无法打开能力设置。"
            nav.onOpenAuthorizations != null -> nav.onOpenAuthorizations.invoke()
            else -> notice = "这个插件没有可配置的能力。"
        }
    }

    fun sink(id: String) = PluginUiActionSink { component, action, value ->
        if (host == null) notice = "已提交 $action（$component）——$KERNEL_ABSENT_NOTICE"
        else handlePluginUiAction(id, component, action, value)
    }

    private fun handlePluginUiAction(id: String, component: String, action: UiActionId, value: PluginUiActionValue) {
        val activeHost = host ?: return
        when (action) {
            UiActionId.REQUEST_GRANT, UiActionId.SELECT_PROVIDER -> openCapabilitiesForAction(id, value)
            UiActionId.INVOKE_CAPABILITY, UiActionId.REFRESH_CARD -> {
                saved.invokePlugin = id; saved.invokeCapability = activeHost.entries(id).firstOrNull()?.key.orEmpty(); invokeParameters = "{}"
            }
            UiActionId.SET_SETTING -> runCatching {
                activeHost.setting(id, app?.remoteRuntime?.connectedAccountId ?: error("PAIRING_REQUIRED"), component, pluginSettingValue(value))
            }.fold(onSuccess = { notice = "设置已保存到当前账号。" }, onFailure = { notice = "保存失败：请先登录 Gateway。" })
        }
    }

    fun invokeSelectedCapability(id: String) {
        val selected = saved.invokeCapability; val parameters = invokeParameters; saved.invokePlugin = null
        scope.launch {
            runPluginIoAction("PLUGIN_CAPABILITY_INVOKE_FAILED") {
                val activeHost = host ?: error("PLUGIN_HOST_UNAVAILABLE")
                val entry = activeHost.entries(id).firstOrNull { it.key == selected } ?: error("CAPABILITY_NOT_DECLARED")
                val parsed = runInterruptible(Dispatchers.IO) { Json.parse(parameters) }
                val accountId = app?.remoteRuntime?.connectedAccountId ?: error("PAIRING_REQUIRED")
                runInterruptible(Dispatchers.IO) { activeHost.invoke(entry.identity, accountId, selected, parsed, "ui_${UUID.randomUUID()}") }
            }.onSuccess { result -> notice = result.decodeToString().take(4096) }
                .onFailure { notice = context.getString(UiR.string.settings_plugin_invoke_failed_notice) }
        }
    }

    fun downloadRemotePlugin() {
        saved.showRemote = false
        scope.launch {
            runPluginIoAction("PLUGIN_REMOTE_DOWNLOAD_FAILED") {
                runInterruptible(Dispatchers.IO) { RemotePluginSource.resolve(saved.sourceUrl, saved.sourcePin, saved.sourceDigest, saved.indexPluginId) }
            }.onSuccess(::installBytes).onFailure { notice = "下载失败，请检查地址、公钥指纹（SPKI）或文件摘要。" }
        }
    }
}

private fun filterCapabilityMatches(entries: List<VerifiedCapability>, requested: String?): List<VerifiedCapability> = when {
    requested == null -> entries
    requested.startsWith("kernel.") -> entries.filter { requested in it.primitives }
    else -> entries.filter { it.key == requested || it.id == requested }
}

private fun pluginSettingValue(value: PluginUiActionValue): Any = when (value) {
    is PluginUiActionValue.ToggleValue -> value.checked
    is PluginUiActionValue.ChoiceValue -> value.optionId
    else -> error("UI_ACTION_INVALID")
}

/** 安全执行插件 IO 与解析操作：继续传播协程取消，按具体异常类型记录告警并返回失败结果。 */
internal suspend fun <T> runPluginIoAction(operation: String, block: suspend () -> T): Result<T> = try { runPluginParseOrStateAction(operation, block) }
catch (cancelled: CancellationException) { throw cancelled }
catch (cause: IOException) { logPluginFailure(operation, cause) }
catch (cause: SecurityException) { logPluginFailure(operation, cause) }
catch (cause: GeneralSecurityException) { logPluginFailure(operation, cause) }
catch (cause: InterruptedException) { logPluginFailure(operation, cause) }
catch (cause: URISyntaxException) { logPluginFailure(operation, cause) }

private suspend fun <T> runPluginParseOrStateAction(operation: String, block: suspend () -> T): Result<T> = try { Result.success(block()) }
catch (cancelled: CancellationException) { throw cancelled }
catch (cause: JsonError) { logPluginFailure(operation, cause) }
catch (cause: IllegalArgumentException) { logPluginFailure(operation, cause) }
catch (cause: StringIndexOutOfBoundsException) { logPluginFailure(operation, cause) }
catch (cause: IllegalStateException) { logPluginFailure(operation, cause) }

private fun <T> logPluginFailure(operation: String, cause: Throwable): Result<T> { Log.w(PLUGIN_MGMT_LOG_TAG, operation, cause); return Result.failure(cause) }

@Composable
private fun rememberPluginManagementController(pluginRuntimesWired: Boolean, store: PluginInstallStore?, navigator: PluginCapabilityNavigator): PluginManagementController {
    val context = LocalContext.current
    // 未显式给 store 时按应用上下文自建（真实存储：filesDir/plugins）。
    val resolvedStore = store ?: remember { PluginInstallStore(context.applicationContext) }
    val app = context.applicationContext as? OpenAndroidIntelligenceApplication
    val host = app?.pluginHost?.takeIf { pluginRuntimesWired }
    val installScope = rememberCoroutineScope()
    val saved = PluginSavedDialogState(
        rememberSaveable { mutableStateOf<String?>(null) }, rememberSaveable { mutableStateOf<String?>(null) },
        rememberSaveable { mutableStateOf<String?>(null) }, rememberSaveable { mutableStateOf<String?>(null) },
        rememberSaveable { mutableStateOf("") }, rememberSaveable { mutableStateOf(false) },
        rememberSaveable { mutableStateOf("") }, rememberSaveable { mutableStateOf("") },
        rememberSaveable { mutableStateOf("") }, rememberSaveable { mutableStateOf("") },
    )
    return remember(resolvedStore) { PluginManagementController(context, resolvedStore, app, host, installScope, navigator, saved) }
        .also { it.app = app; it.host = host; it.scope = installScope; it.navigator = navigator }
}

/**
 * 设置内插件管理区域（规格 modular-plugin-architecture §4.1）。
 *
 * 诚实降级是本区域的底线：
 * - 宿主未装配插件运行时 → 明说「已安装插件不会运行，启用不可用」，不渲染
 *   一排点了没反应的启用开关；
 * - 无插件 → 「未安装任何插件」，不造假列表；
 * - 声明式设置用 [PluginDeclarativeUi] 渲染，动作经 [PluginUiActionSink]
 *   提交——内核未装配时动作无处授权，如实回显而非静默失败；
 * - 安装入口走真实 SAF 文件选择 → AlpVerifier 校验 → PluginInstaller 落盘，
 *   校验失败显示契约拒绝码；渠道策略禁止时入口禁用并说明。
 */
@Composable
fun PluginManagementScreen(
    allowRuntimePlugins: Boolean, pluginRuntimesWired: Boolean, onBack: () -> Unit,
    modifier: Modifier = Modifier, store: PluginInstallStore? = null,
    onOpenNotificationSettings: (() -> Unit)? = null,
    presentation: SettingsPresentation = SettingsPresentation.SCREEN,
    onOpenCapability: ((String, String) -> Unit)? = null,
    onOpenScreen: (() -> Unit)? = null, onOpenAuthorizations: (() -> Unit)? = null,
) {
    val navigator = PluginCapabilityNavigator(onOpenCapability, onOpenScreen, onOpenNotificationSettings, onOpenAuthorizations)
    val controller = rememberPluginManagementController(pluginRuntimesWired, store, navigator)
    val pluginRevision = controller.host?.revision?.collectAsState()?.value
    val gatewayState = controller.app?.remoteRuntime?.deviceCapabilityState?.collectAsState()?.value ?: DeviceCapabilitySyncState()
    // 只用于隐藏旧的发布回执，不将连接或配对状态作为本机设置的门槛。
    val localAuthorizationRevision = controller.app?.pairingGrants?.state?.collectAsState()?.value?.revision ?: -1L
    val currentGatewayState = gatewayState.forLocalState(localAuthorizationRevision, pluginRevision ?: -1L)
    val pickPackage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) controller.installFromUri(uri) }
    PluginApprovalAndRemovalDialogs(controller)
    PluginGrantCapabilitiesDialog(controller)
    PluginInvokeCapabilityDialog(controller)
    if (controller.saved.showRemote) RemotePluginInstallModal(controller, presentation)
    SettingsPageScaffold(title = "插件管理", presentation = presentation, onBack = onBack, modifier = modifier) { padding ->
        SettingsPageColumn(contentPadding = padding) {
            controller.notice?.let { text -> OperationNoticeBanner(text = text, onDismiss = { controller.notice = null }) }
            PluginRuntimeEnvironmentSection(pluginRuntimesWired, controller.host != null, controller.host?.loadFailures?.containsKey("*") == true, onOpenAuthorizations)
            InstalledPluginsSection(controller, pluginRevision, currentGatewayState)
            PluginInstallEntrySection(allowRuntimePlugins, { pickPackage.launch(arrayOf("*/*")) }, { controller.saved.showRemote = true })
        }
    }
}

@Composable
private fun PluginApprovalAndRemovalDialogs(controller: PluginManagementController) {
    controller.pendingApproval?.let { candidate ->
        AlertDialog(
            onDismissRequest = { controller.pendingApproval = null }, shape = RoundedCornerShape(AppRadius.Card),
            title = { Text(stringResource(UiR.string.settings_plugin_update_dialog_title)) },
            text = { Text(stringResource(UiR.string.settings_plugin_update_dialog_message)) },
            confirmButton = { TextButton(onClick = { controller.installBytes(candidate, true) }, enabled = !controller.installing) { Text(stringResource(UiR.string.settings_plugin_update_dialog_confirm)) } },
            dismissButton = { TextButton(onClick = { controller.pendingApproval = null }) { Text(stringResource(UiR.string.settings_plugin_dialog_cancel)) } },
        )
    }
    controller.removeDamagedPlugin?.let { directoryName ->
        AlertDialog(
            onDismissRequest = { controller.removeDamagedPlugin = null }, shape = RoundedCornerShape(AppRadius.Card),
            title = { Text(stringResource(UiR.string.settings_plugin_remove_damaged_dialog_title)) },
            text = { Text(stringResource(UiR.string.settings_plugin_remove_damaged_dialog_message, directoryName)) },
            confirmButton = { TextButton(onClick = { uninstallDamagedPlugin(controller, directoryName) }, modifier = Modifier.testTag("damaged-plugin-delete-confirm")) { Text(stringResource(UiR.string.settings_plugin_remove_dialog_confirm)) } },
            dismissButton = { TextButton(onClick = { controller.removeDamagedPlugin = null }) { Text(stringResource(UiR.string.settings_plugin_dialog_cancel)) } },
        )
    }
    controller.saved.removePlugin?.let { id ->
        AlertDialog(
            onDismissRequest = { controller.saved.removePlugin = null }, shape = RoundedCornerShape(AppRadius.Card),
            title = { Text(stringResource(UiR.string.settings_plugin_uninstall_dialog_title)) },
            text = { Text(stringResource(UiR.string.settings_plugin_uninstall_dialog_message, id)) },
            confirmButton = { TextButton(onClick = { uninstallInstalledPlugin(controller, id) }, modifier = Modifier.testTag("plugin-uninstall-confirm")) { Text(stringResource(UiR.string.settings_plugin_remove_dialog_confirm)) } },
            dismissButton = { TextButton(onClick = { controller.saved.removePlugin = null }) { Text(stringResource(UiR.string.settings_plugin_dialog_cancel)) } },
        )
    }
}

private fun uninstallDamagedPlugin(controller: PluginManagementController, directoryName: String) {
    controller.removeDamagedPlugin = null
    runCatching {
        require(isSafePluginDirectoryName(directoryName)) { "INVALID_PLUGIN_DIRECTORY" }
        val app = controller.app
        if (app != null) app.pluginHost.uninstall(directoryName) else controller.resolvedStore.uninstall(directoryName)
        controller.refresh()
    }.fold(onSuccess = { controller.notice = "损坏插件包已卸载，请重新安装并启用。" }, onFailure = { controller.notice = "损坏插件包未能卸载，请检查本机存储。" })
}

private fun uninstallInstalledPlugin(controller: PluginManagementController, id: String) {
    controller.saved.removePlugin = null
    runCatching { controller.host?.uninstall(id) ?: error("PLUGIN_HOST_UNAVAILABLE"); controller.refresh() }
        .fold(onSuccess = { controller.notice = "已卸载并清理插件数据。" }, onFailure = { controller.notice = "卸载未完成，请检查存储。" })
}

@Composable
private fun PluginGrantCapabilitiesDialog(controller: PluginManagementController) {
    val id = controller.saved.grantPlugin ?: return
    val entries = controller.host?.entries(id).orEmpty()
    val target = controller.saved.grantCapabilityFilter
    AlertDialog(onDismissRequest = { controller.saved.grantPlugin = null }, shape = RoundedCornerShape(AppRadius.Card), title = { Text(stringResource(UiR.string.settings_plugin_grant_dialog_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                if (entries.isEmpty()) Text(stringResource(UiR.string.settings_plugin_grant_dialog_empty))
                entries.filter { entry -> target == null || entry.key == target || entry.id == target || target in entry.primitives }.forEach { entry ->
                    SettingsNavigationItem(headline = entry.key, supporting = stringResource(UiR.string.settings_plugin_grant_dialog_risk, entry.risk, entry.primitives.joinToString()),
                        onClick = { controller.openCapability(id, entry) }, enabled = controller.navigator.canOpen(entry),
                        modifier = Modifier.testTag("plugin-capability-choice:$id:${entry.key}"))
                }
            }
        }, confirmButton = { TextButton(onClick = { controller.saved.grantPlugin = null }) { Text(stringResource(UiR.string.settings_plugin_grant_dialog_close)) } })
}

@Composable
private fun PluginInvokeCapabilityDialog(controller: PluginManagementController) {
    val id = controller.saved.invokePlugin ?: return
    AlertDialog(
        onDismissRequest = { controller.saved.invokePlugin = null }, shape = RoundedCornerShape(AppRadius.Card),
        title = { Text(stringResource(UiR.string.settings_plugin_invoke_dialog_title)) },
        text = {
            Column(Modifier.imePadding().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                Text(controller.host?.entries(id).orEmpty().joinToString("\n") { it.key })
                OutlinedTextField(controller.saved.invokeCapability, { controller.saved.invokeCapability = it }, label = { Text(stringResource(UiR.string.settings_plugin_invoke_capability_label)) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(controller.invokeParameters, { controller.invokeParameters = it }, label = { Text(stringResource(UiR.string.settings_plugin_invoke_params_label)) }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = { controller.invokeSelectedCapability(id) }) { Text(stringResource(UiR.string.settings_plugin_invoke_dialog_confirm)) } },
        dismissButton = { TextButton(onClick = { controller.saved.invokePlugin = null }) { Text(stringResource(UiR.string.settings_plugin_dialog_cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RemotePluginInstallModal(controller: PluginManagementController, presentation: SettingsPresentation) {
    // 四个输入框在大字号和横屏下可滚动；侧栏模式不扩大弹窗窗口。
    if (presentation == SettingsPresentation.SIDEBAR) {
        Dialog(onDismissRequest = { controller.saved.showRemote = false }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            val drawerWidth = with(LocalDensity.current) { Dimensions.DrawerWidth.roundToPx() }
            SideEffect { window?.setDimAmount(0f); window?.setGravity(Gravity.START or Gravity.TOP); window?.setLayout(drawerWidth, WindowManager.LayoutParams.MATCH_PARENT) }
            Surface(modifier = Modifier.widthIn(max = Dimensions.DrawerWidth).windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Vertical + WindowInsetsSides.Start))) {
                RemotePluginInstallForm(controller)
            }
        }
    } else {
        ModalBottomSheet(onDismissRequest = { controller.saved.showRemote = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) { RemotePluginInstallForm(controller) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemotePluginInstallForm(controller: PluginManagementController) {
    Column(
        modifier = Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(start = Dimensions.ScreenHorizontal, end = Dimensions.ScreenHorizontal, bottom = Dimensions.SpaceLarge),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceMedium),
    ) {
        Text(stringResource(UiR.string.settings_plugin_remote_install_title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(UiR.string.settings_plugin_remote_install_message), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(controller.saved.sourceUrl, { controller.saved.sourceUrl = it }, label = { Text(stringResource(UiR.string.settings_plugin_remote_install_url)) }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(controller.saved.sourcePin, { controller.saved.sourcePin = it }, label = { Text(stringResource(UiR.string.settings_plugin_remote_install_spki)) }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(controller.saved.sourceDigest, { controller.saved.sourceDigest = it }, label = { Text(stringResource(UiR.string.settings_plugin_remote_install_digest)) }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(controller.saved.indexPluginId, { controller.saved.indexPluginId = it }, label = { Text(stringResource(UiR.string.settings_plugin_remote_install_index_id)) }, modifier = Modifier.fillMaxWidth())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            TextButton(onClick = { controller.saved.showRemote = false }) { Text(stringResource(UiR.string.settings_plugin_dialog_cancel)) }
            Button(onClick = controller::downloadRemotePlugin) { Text(stringResource(UiR.string.settings_plugin_remote_install_download)) }
        }
    }
}

@Composable
private fun PluginRuntimeEnvironmentSection(pluginRuntimesWired: Boolean, hostReady: Boolean, loadFailed: Boolean, onOpenAuthorizations: (() -> Unit)?) {
    // 运行时事实：能否执行、能否启用，只由内核装配状态决定。
    SectionLabel("插件运行环境")
    SettingsSectionCard {
        SettingsListItem(
            headline = if (pluginRuntimesWired) "插件可用" else "当前版本暂不支持运行插件",
            supporting = if (pluginRuntimesWired) "已安装并启用的插件，只有在本机能力开关、应用声明和系统权限均满足时才会执行" else "已安装插件不会运行，「启用」不可用；安装仍会校验并保管包内容",
            icon = Icons.Default.Extension, tone = if (pluginRuntimesWired) SettingsTone.PRIMARY else SettingsTone.NEUTRAL,
        )
        if (hostReady && onOpenAuthorizations != null) TextButton(onClick = onOpenAuthorizations, modifier = Modifier.testTag("revoke-temporary-approvals")) { Text("撤销临时授权") }
        if (loadFailed) SettingsListItem(headline = "无法读取插件列表", supporting = "无法确认已安装的插件，请检查手机存储后重试。", tone = SettingsTone.DANGER)
    }
}

@Composable
private fun InstalledPluginsSection(controller: PluginManagementController, pluginRevision: Long?, currentGatewayState: DeviceCapabilitySyncState) {
    // 已安装列表：真实存储扫描。
    SectionLabel("已安装插件")
    SettingsSectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            val thirdParty = controller.installed.filterNot { view -> isBuiltInPlugin(view.pluginId ?: view.directory.name) }
            if (thirdParty.isEmpty()) Text("未安装任何插件", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = Dimensions.SpaceSmall))
            thirdParty.forEachIndexed { index, view ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                InstalledPluginBlock(view = view, onAction = controller.sink(view.pluginId ?: view.directory.name), host = controller.host)
                InstalledPluginFooter(controller, view, pluginRevision, currentGatewayState)
            }
        }
    }
}

@Composable
private fun InstalledPluginFooter(controller: PluginManagementController, view: InstalledPluginView, pluginRevision: Long?, currentGatewayState: DeviceCapabilitySyncState) {
    if (pluginLoadFailure(view, controller.host) != null) {
        TextButton(onClick = { controller.removeDamagedPlugin = view.directory.name }, enabled = isSafePluginDirectoryName(view.directory.name),
            modifier = Modifier.testTag("damaged-plugin-delete:${view.directory.name}"),
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("卸载损坏包") }
        return
    }
    val id = view.pluginId ?: return
    val host = controller.host ?: return
    InstalledPluginHostControls(controller, host, id, pluginRevision, currentGatewayState)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InstalledPluginHostControls(controller: PluginManagementController, host: ProductionPluginHost, id: String, pluginRevision: Long?, currentGatewayState: DeviceCapabilitySyncState) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
        // 能力状态：图标 + 语义色 + 文字三件套，颜色不是唯一信号。
        val entries = remember(host, id, pluginRevision) { host.entries(id) }
        entries.forEach { entry ->
            val diagnostic = currentGatewayState.diagnostic(DeviceCapabilityIdentity(id, entry.id, entry.version))
            CapabilityStatusRow(entryId = entry.id, status = diagnostic.status, reason = diagnostic.reason)
            if (controller.navigator.canOpen(entry)) TextButton(onClick = { controller.openCapability(id, entry) }, modifier = Modifier.testTag("plugin-open-capability:$id:${entry.key}")) { Text("设置此项能力") }
        }
        if (host.supportsBackground(id)) PluginBackgroundToggle(controller, host, id, host.isBackgroundEnabled(id))
        // 常规动作：FlowRow 自动换行，窄屏不会再被挤成一条溢出屏幕的长行。
        PluginActionsFlowRow(controller, host, id, entries, host.isEnabled(id), host.hasNativeUi(id), host.isQuarantined(id))
        // 卸载与日常可逆设置分开呈现。
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            TextButton(onClick = { controller.saved.removePlugin = id }, modifier = Modifier.testTag("plugin-uninstall:$id"),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("卸载") }
        }
    }
}

@Composable
private fun PluginBackgroundToggle(controller: PluginManagementController, host: ProductionPluginHost, id: String, backgroundEnabled: Boolean) {
    SettingsSwitchItem(
        headline = "允许后台任务",
        supporting = if (backgroundEnabled) "已在本机明确允许后台任务" else "普通查询无需此许可；定时/后台操作仍受系统调度和当前本地授权约束",
        checked = backgroundEnabled, modifier = Modifier.testTag("plugin-background-toggle:$id"),
        onCheckedChange = { enabled ->
            runCatching { host.setBackgroundEnabled(id, enabled) }.fold(
                onSuccess = { controller.notice = if (enabled) "已明确允许此插件执行后台任务。" else "已在本机关闭此插件的后台任务许可。" },
                onFailure = { controller.notice = "后台任务许可未能保存，请稍后重试。" },
            )
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PluginActionsFlowRow(
    controller: PluginManagementController, host: ProductionPluginHost, id: String,
    entries: List<VerifiedCapability>, pluginEnabled: Boolean, hasNativeUi: Boolean, quarantined: Boolean,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
        TextButton(onClick = { runCatching { host.enable(id, !host.isEnabled(id)) }.fold(onSuccess = { controller.notice = "插件状态已更新。" }, onFailure = { controller.notice = "启用失败：请检查开发者信任模式、插件兼容性或安全限制。" }) }) {
            Text(if (pluginEnabled) "停用" else "启用")
        }
        if (entries.isNotEmpty() && controller.navigator.canOpenAny()) TextButton(onClick = { controller.saved.grantCapabilityFilter = null; controller.saved.grantPlugin = id }) { Text("系统权限与后台任务") }
        if (hasNativeUi) TextButton(onClick = { runCatching { host.selectNativeUi(id) }.fold(onSuccess = { controller.notice = "已切换为该插件自带的界面，随时可以切回来。" }, onFailure = { controller.notice = "需要先开启开发者信任模式并启用插件。" }) }) {
            Text("使用插件界面")
        }
        if (quarantined) TextButton(onClick = { host.recoverNative(id); controller.refresh() }) { Text("解除安全限制（保持停用）") }
        entries.firstOrNull { "kernel.notifications.read" in it.primitives }?.let { notification ->
            if (controller.navigator.canOpenNotifications()) TextButton(onClick = { controller.openCapability(id, notification) }) { Text("通知读取范围") }
        }
    }
}

@Composable
private fun PluginInstallEntrySection(allowRuntimePlugins: Boolean, onPickFile: () -> Unit, onOpenRemote: () -> Unit) {
    // 安装入口：渠道策略真实控制可用性。
    SectionLabel("安装新插件")
    SettingsSectionCard {
        if (allowRuntimePlugins) {
            SettingsListItem(headline = "从文件安装插件", supporting = "选择一个插件包文件，应用会先校验它的签名与内容再安装", icon = Icons.Default.InstallMobile, onClick = onPickFile, modifier = Modifier.testTag(PLUGIN_INSTALL_ENTRY_TAG))
            SettingsListItem(headline = "从网络地址安装", supporting = "需要提供服务器证书公钥指纹或文件摘要，安装前仍会校验插件作者签名", onClick = onOpenRemote)
        } else {
            SettingsListItem(headline = "从文件安装插件", supporting = "当前版本不允许安装插件", icon = Icons.Default.InstallMobile, enabled = false, modifier = Modifier.testTag(PLUGIN_INSTALL_ENTRY_TAG))
        }
    }
}

internal fun capabilityStatusLabel(status: String, reason: String? = null): String {
    val label = when(status) {
    "READY" -> "服务端报告已就绪；本机权限与数据范围仍单独检查"
    "GATEWAY_DISABLED" -> "服务端仍使用旧账号能力策略，请升级 OAI Core"
    "AUTHORIZATION_MODEL_UNSUPPORTED" -> "服务端尚不支持 Android 统一授权，请升级 OAI Core；当前设备能力不可用"
    "PLUGIN_NOT_INSTALLED" -> "Android 未安装对应插件"
    "PLUGIN_DISABLED" -> "Android 插件未启用"
    "LOCAL_GRANT_REQUIRED" -> "本机能力尚未开启或需要重新同步"
    "ANDROID_PERMISSION_REQUIRED" -> "需要 Android 系统权限"
    "PROVIDER_UNAVAILABLE" -> "本机采集器或监听服务未就绪"
    "PROVIDER_NOT_SELECTED" -> "尚未选择此能力提供者"
    "SYNCING" -> "正在同步本机能力设置，尚未确认服务端状态"
    "SYNC_RETRYING" -> "正在重试同步，尚未确认当前能力状态"
    "SYNC_FAILED" -> "设备能力同步失败，正在重试"
    "ANDROID_STATE_UNKNOWN" -> "Android 版本未提供详细授权状态"
    "STATUS_UNAVAILABLE" -> "Gateway 未提供能力状态；请检查连接与 OAI Core 版本"
    else -> "等待同步当前设备能力状态"
    }
    if (reason.isNullOrBlank()) return label
    // 截图相关的新诊断码用可恢复性说明（问题三）：它们必须讲清「能不能恢复、下一步做什么」。
    if (reason in screenshotDiagnosisReasons) return "$label；${capabilityBlockDetail(status, reason)}"
    // 既有原因码保持原有展开方式，不改变既有界面语义。
    return "$label；${com.openandroidintelligence.mobile.deviceCapabilityReasonLabel(reason)}"
}

/**
 * 追加「现在的具体处境 + 下一步该做什么」。
 *
 * 问题三要求区分未申请、等待用户操作、服务未连接、系统拒绝与真正不可用。
 * 只对确实存在阻塞的状态给出说明，READY 与同步中不啰嗦。
 */
internal fun capabilityBlockDetail(status: String, reason: String?): String? {
    if (status == "READY") return null
    val block = classifyCapabilityBlock(status, reason)
    // 同步中属于等待，无需解释阻塞原因。
    if (block == DeviceCapabilityBlock.SYNCING) return null
    val cause = when (block) {
        DeviceCapabilityBlock.NOT_YET_REQUESTED -> "尚未申请授权"
        DeviceCapabilityBlock.AWAITING_USER_ACTION -> "等待你在系统里操作"
        DeviceCapabilityBlock.SERVICE_DISCONNECTED -> "服务未连接"
        DeviceCapabilityBlock.SYSTEM_REJECTED -> "系统拒绝了授权"
        DeviceCapabilityBlock.RATE_LIMITED -> "系统暂时限速"
        DeviceCapabilityBlock.LOCAL_SWITCH_OFF -> "本机能力开关已关闭"
        DeviceCapabilityBlock.PLUGIN_INACTIVE -> "插件未安装或未启用"
        DeviceCapabilityBlock.PROVIDER_UNSELECTED -> "尚未选择提供者"
        DeviceCapabilityBlock.SYNCING -> "等待同步"
        DeviceCapabilityBlock.UNAVAILABLE -> "当前不可用"
    }
    val next = capabilityBlockNextStep(block, reason)
    val recoverable = if (block.isRecoverable) "" else "（这一项不能在本机恢复）"
    return "$cause$recoverable，$next"
}

/**
 * 诊断详情相关的稳定原因码。
 *
 * 这些码在失败时给出，必须能区分失败、系统拒绝、频率限制、服务断连与
 * 监听器未就绪，因此单独用可恢复性说明呈现，而不是套用既有的通用阻塞码文案。
 */
internal val screenshotDiagnosisReasons: Set<String> = setOf(
    "SCREEN_CAPTURE_AUTHORIZATION_REQUIRED",
    "ACCESSIBILITY_SERVICE_UNAVAILABLE",
    "SCREEN_CAPTURE_SYSTEM_REJECTED",
    "SCREEN_CAPTURE_SECURE_WINDOW",
    "SCREEN_CAPTURE_RATE_LIMITED",
    "SCREEN_CAPTURE_FAILED",
    "SCREEN_CAPTURE_UNSUPPORTED",
    "SCREEN_DEVICE_LOCKED",
    "NOTIFICATION_LISTENER_UNAVAILABLE",
)

/** 一个已安装插件的真实状态与其声明式设置贡献。 */
@Composable
private fun InstalledPluginBlock(
    view: InstalledPluginView,
    onAction: PluginUiActionSink,
    host: ProductionPluginHost? = null,
) {
    val failure = pluginLoadFailure(view,host)
    val headline = if (failure != null) view.directory.name else view.displayName ?: view.directory.name
    val supporting = if (view.pluginId == null) {
        "这个插件的配置文件无法读取，已按未知插件列出"
    } else {
        buildString {
            append(view.pluginId)
            view.version?.let { append(" · v$it") }
            view.runtimeType?.let { append(" · $it") }
            append(when {
                host == null -> " · 已安装，未启用（当前版本暂不支持运行插件）"
                host.loadFailures.containsKey(view.directory.name) -> " · 载入失败"
                host.isEnabled(view.pluginId) -> " · 已启用"
                else -> " · 已停用"
            })
        }
    }
    SettingsListItem(headline = headline, supporting = supporting)

    if (failure != null) {
        SettingsListItem(headline = "这个插件无法载入", supporting = "请先卸载它，再重新安装并检查本机能力开关和所需系统权限。", tone = SettingsTone.DANGER)
        return
    }

    if (host != null) {
        host.contributions(view.pluginId ?: "").forEach { contribution -> PluginDeclarativeUi(contribution = contribution,onAction = onAction) }
        return
    }
    view.declarationFiles.forEach { file ->
        val parsed = remember(file.absolutePath) {
            runCatching { DeclarativeUiSchema.parse(file.readText()) }
        }
        parsed.fold(
            onSuccess = { contribution ->
                Column {
                    Text(
                        text = KERNEL_ABSENT_NOTICE,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = Dimensions.SpaceTiny),
                    )
                    PluginDeclarativeUi(contribution = contribution, onAction = onAction)
                }
            },
            onFailure = { cause ->
                val code = (cause as? UiRejected)?.message ?: cause::class.java.simpleName
                SettingsListItem(
                    headline = "插件设置无法显示",
                    supporting = "这个插件提供的设置项无法被安全显示：$code",
                    tone = SettingsTone.DANGER,
                )
            },
        )
    }
}

private fun pluginLoadFailure(view: InstalledPluginView, host: ProductionPluginHost?): String? =
    host?.loadFailures?.get(view.directory.name) ?: if (view.pluginId == null || view.pluginId != view.directory.name)
        "PLUGIN_MANIFEST_INVALID" else null

private fun isSafePluginDirectoryName(value: String): Boolean = Regex("[A-Za-z0-9][A-Za-z0-9.-]*").matches(value)

/**
 * 能力状态行：图标 + 语义色 + 文字。
 *
 * 状态只靠颜色是读不出来的：每种状态都同时有图标和文字说明，颜色取自
 * [LocalAppStateColors] 的 success / warning 与 M3 的 error，不再借用品牌 primary。
 */
@Composable
private fun CapabilityStatusRow(entryId: String, status: String, reason: String? = null) {
    val stateColors = LocalAppStateColors.current
    val icon: ImageVector
    val tone: SettingsTone
    val textColor: Color
    when (status) {
        "READY" -> {
            icon = Icons.Default.CheckCircle
            tone = SettingsTone.PRIMARY
            textColor = stateColors.success
        }
        "SYNC_FAILED", "STATUS_UNAVAILABLE" -> {
            icon = Icons.Default.SyncProblem
            tone = SettingsTone.DANGER
            textColor = MaterialTheme.colorScheme.error
        }
        "GATEWAY_DISABLED", "AUTHORIZATION_MODEL_UNSUPPORTED", "PLUGIN_NOT_INSTALLED", "PLUGIN_DISABLED", "LOCAL_GRANT_REQUIRED",
        "ANDROID_PERMISSION_REQUIRED", "PROVIDER_UNAVAILABLE", "PROVIDER_NOT_SELECTED" -> {
            icon = Icons.Default.Warning
            tone = SettingsTone.NEUTRAL
            textColor = stateColors.warning
        }
        else -> {
            icon = Icons.Default.HourglassEmpty
            tone = SettingsTone.NEUTRAL
            textColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingsIconBadge(icon = icon, tone = tone)
        Spacer(modifier = Modifier.width(Dimensions.SpaceSmall))
        Column(modifier = Modifier.weight(1f)) {
            // 能力 ID 是技术元数据，用等宽样式；状态说明走正文辅助样式。
            Text(text = entryId, style = AppTextStyles.MonoSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text = capabilityStatusLabel(status, reason), style = MaterialTheme.typography.bodySmall, color = textColor)
        }
    }
}

/** 安装失败的如实说明：契约拒绝码原样给出，不回显原始异常文本。 */
internal fun installFailureNotice(cause: Throwable): String = when (cause) {
    is BundledPluginUnavailable -> "当前安装包未附带${cause.plugin.displayName}插件，请从文件导入已签名的 .alp 插件包。"
    is PackageRejected -> "插件包校验未通过：${cause.message ?: "未知拒绝码"}"
    is PluginInstallRefused -> "安装被拒绝：${cause.message ?: cause::class.java.simpleName}"
    else -> "安装失败：无法读取或处理所选插件包。"
}
