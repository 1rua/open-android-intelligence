package com.openandroidintelligence.mobile.settings

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NamedNavArgument
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.openandroidintelligence.conversation.motion.AppTransitions
import com.openandroidintelligence.conversation.motion.LocalPredictiveOverlayBackController
import com.openandroidintelligence.conversation.motion.NavPageTransitionRole
import com.openandroidintelligence.conversation.motion.PredictiveBackOverlayBridge
import com.openandroidintelligence.conversation.motion.ProvideSharedVisibilityScope
import com.openandroidintelligence.conversation.motion.navPageTransitionDecoration
import com.openandroidintelligence.conversation.motion.predictiveBackSlideTransform
import com.openandroidintelligence.conversation.motion.rememberPredictiveBackState
import com.openandroidintelligence.kernel.AuditSummarySnapshot
import com.openandroidintelligence.kernel.DeveloperTrustMode
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.PlatformSettingsEnvironment
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.SettingsRoutes
import com.openandroidintelligence.mobile.SettingsViewModel
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogStore
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.PluginManagementScreen
import com.openandroidintelligence.mobile.settings.appearance.AppearanceSettingsScreen
import com.openandroidintelligence.mobile.settings.advanced.AdvancedSettingsScreen
import com.openandroidintelligence.mobile.settings.advanced.BuildDetailsScreen
import com.openandroidintelligence.mobile.settings.advanced.OpenSourceNoticesScreen
import com.openandroidintelligence.mobile.settings.backup.SettingsBackupRoute
import com.openandroidintelligence.mobile.settings.capabilities.BuiltInCapabilitySettingsScreen
import com.openandroidintelligence.mobile.settings.capabilities.DeviceCapabilitiesScreen
import com.openandroidintelligence.mobile.settings.capabilities.CapabilitySettingsScreen
import com.openandroidintelligence.mobile.settings.logs.SettingsLogRoute
import com.openandroidintelligence.mobile.settings.notifications.NotificationSettingsScreen
import com.openandroidintelligence.mobile.settings.security.SecuritySettingsScreen
import com.openandroidintelligence.mobile.settings.security.AuditSettingsScreen
import com.openandroidintelligence.mobile.updates.AppUpdateRoute
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun SettingsNavHost(
    viewModel: SettingsViewModel,
    environment: PlatformSettingsEnvironment,
    onBack: () -> Unit,
    modifier: Modifier,
    presentation: SettingsPresentation,
    onRequestScreenCaptureAuthorization: () -> Unit,
    remoteRuntime: com.openandroidintelligence.mobile.RemoteRuntime? = null,
    hostOpen: Boolean = true,
) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val reduce = LocalMotionPolicy.current.isReduced
    val snackbar = remember { SnackbarHostState() }
    val dialogs = rememberSettingsDialogs()
    val history = rememberSaveable(stateSaver = ShortcutSaver) { mutableStateOf(SettingsShortcutHistory()) }
    val router = SettingsRouter(nav, onBack, history)
    val notificationChange = settingsNotificationHandler(viewModel, snackbar)
    val route = entry?.destination?.route
    val host = settingsBackModifier(modifier, presentation, hostOpen, route == SettingsRoutes.OVERVIEW, reduce, onBack)
    val color = MaterialTheme.colorScheme.surfaceContainerLow
    val app = LocalContext.current.applicationContext as? OpenAndroidIntelligenceApplication
    val screens = SettingsPages(
        router, viewModel, environment, presentation, onRequestScreenCaptureAuthorization, remoteRuntime,
        notificationChange, dialogs, app, color, reduce,
    )
    Box(host.background(color).clipToBounds()) {
        SettingsAdaptivePanes(
            route = route,
            list = { SettingsOverview(presentation, onBack, router::selectCategory, router.currentRoute()) },
        ) {
            SettingsPageStack(nav, entry, screens, reduce)
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
    // 同级跳转优先恢复来源，其他情况仍由 NavHost 处理预测性返回。
    BackHandler(enabled = hostOpen && history.value.sources.isNotEmpty(), onBack = router::back)
    SettingsSafetyDialogs(viewModel, dialogs)
}

@Composable
private fun settingsNotificationHandler(viewModel: SettingsViewModel, snackbar: SnackbarHostState): (Boolean) -> Unit {
    val localError by viewModel.localError.collectAsStateWithLifecycle()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        viewModel.refreshReplyNotificationPermission()
    }
    val lifecycle = LocalLifecycleOwner.current
    DisposableEffect(viewModel, lifecycle) {
        viewModel.refreshReplyNotificationPermission()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshReplyNotificationPermission()
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(localError) {
        val message = localError ?: return@LaunchedEffect
        snackbar.showSnackbar(message, withDismissAction = true)
        viewModel.dismissLocalError()
    }

    fun setNotifications(value: Boolean) {
        if (!viewModel.setNotificationsGrant(value)) return
        if (value && viewModel.shouldRequestReplyNotificationPermission()) {
            viewModel.markReplyNotificationPermissionRequested()
            permission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    return ::setNotifications
}

@Composable
private fun settingsBackModifier(
    modifier: Modifier,
    presentation: SettingsPresentation,
    hostOpen: Boolean,
    atOverview: Boolean,
    reduce: Boolean,
    onBack: () -> Unit,
): Modifier {
    val rootPredictiveBackEnabled = hostOpen && atOverview && presentation == SettingsPresentation.SCREEN
    val overlayBackController = LocalPredictiveOverlayBackController.current
    val standaloneBackState = if (overlayBackController == null) {
        rememberPredictiveBackState(
            enabled = rootPredictiveBackEnabled,
            onBack = onBack,
        )
    } else {
        PredictiveBackOverlayBridge(
            controller = overlayBackController,
            enabled = rootPredictiveBackEnabled,
            onDismiss = onBack,
        )
        null
    }
    val drawerHandlesBack = com.openandroidintelligence.mobile.LocalSettingsDrawerHandlesBack.current
    BackHandler(enabled = hostOpen && atOverview && presentation == SettingsPresentation.SIDEBAR && !drawerHandlesBack, onBack = onBack)
    // 设置内部无跨路由共享边界需求，避免挂载冗余 SharedTransitionLayout（LookaheadScope）引发双倍测量。
    return if (standaloneBackState != null) {
        modifier
            .fillMaxSize()
            .predictiveBackSlideTransform(
                stateProvider = { standaloneBackState.value },
                reduced = reduce,
            )
    } else {
        modifier.fillMaxSize()
    }
}

@Composable
private fun SettingsPageStack(
    nav: NavHostController, entry: NavBackStackEntry?, screens: SettingsPages, reduce: Boolean,
) {
    val transitionRoles = remember { mutableMapOf<String, NavPageTransitionRole>() }
    LaunchedEffect(entry) {
        val visibleIds = nav.visibleEntries.value.mapTo(HashSet()) { it.id }
        transitionRoles.keys.retainAll(visibleIds)
    }

    NavHost(
        navController = nav,
        startDestination = SettingsRoutes.OVERVIEW,
        modifier = Modifier.fillMaxSize(),
        enterTransition = {
            transitionRoles[targetState.id] = NavPageTransitionRole.FOREGROUND
            AppTransitions.navEnter(reduce)
        },
        exitTransition = {
            transitionRoles[initialState.id] = NavPageTransitionRole.BACKGROUND
            AppTransitions.navExit(reduce)
        },
        popEnterTransition = {
            transitionRoles[targetState.id] = NavPageTransitionRole.BACKGROUND
            AppTransitions.navPopEnter(reduce)
        },
        popExitTransition = {
            transitionRoles[initialState.id] = NavPageTransitionRole.FOREGROUND
            AppTransitions.navPopExit(reduce)
        },
    ) {
        val roleProvider: (String) -> NavPageTransitionRole? = { transitionRoles[it] }
        with(screens) {
            generalPages(roleProvider)
            capabilityPages(roleProvider)
            administrationPages(roleProvider)
        }
    }
}

private class SettingsPages(
    val router: SettingsRouter,
    val viewModel: SettingsViewModel,
    val environment: PlatformSettingsEnvironment,
    val presentation: SettingsPresentation,
    val onRequestScreenCaptureAuthorization: () -> Unit,
    val remoteRuntime: com.openandroidintelligence.mobile.RemoteRuntime?,
    val setNotifications: (Boolean) -> Unit,
    val dialogs: SettingsDialogs,
    val app: OpenAndroidIntelligenceApplication?,
    val containerColor: Color,
    val reduce: Boolean,
) {
    val localRuntime = viewModel.localSettingsRuntime

    fun NavGraphBuilder.generalPages(roleProvider: (String) -> NavPageTransitionRole?) {
        settingsComposable(SettingsRoutes.OVERVIEW, containerColor, roleProvider, reduce) {
            SettingsOverview(presentation, router.onBack, router::open)
        }
        settingsComposable(SettingsRoutes.APPEARANCE, containerColor, roleProvider, reduce) {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            AppearanceSettingsScreen(uiState, presentation, router::back, viewModel::setTheme, viewModel::setDynamicColor,
                viewModel::setDynamicIconColor, viewModel::setPalette, viewModel::setReduceMotion,
                onStreamingHapticFeedbackChange = viewModel::setStreamingHapticFeedback)
        }
        settingsComposable(SettingsRoutes.GATEWAY, containerColor, roleProvider, reduce) {
            if (remoteRuntime != null) com.openandroidintelligence.mobile.RemoteConnectionSettingsScreen(remoteRuntime, presentation, router::back,
                onOpenDiagnostics = { router.open(SettingsRoutes.CONNECTION_DETAILS) })
            else SettingsPageScaffold("Remote", presentation, router::back) { padding ->
                SettingsPageColumn(padding) { Text(androidx.compose.ui.res.stringResource(com.openandroidintelligence.ui.resources.R.string.remote_conversation_not_ready)) }
            }
        }
        settingsComposable(SettingsRoutes.CONNECTION_DETAILS, containerColor, roleProvider, reduce) {
            if (remoteRuntime != null) com.openandroidintelligence.mobile.RemoteConnectionDiagnosticsScreen(remoteRuntime, presentation, router::back)
        }
        settingsComposable(SettingsRoutes.REMINDERS, containerColor, roleProvider, reduce) {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            NotificationSettingsScreen(uiState, presentation, router::back, setNotifications)
        }
    }

    fun NavGraphBuilder.capabilityPages(roleProvider: (String) -> NavPageTransitionRole?) {
        settingsComposable(SettingsRoutes.PAIRING, containerColor, roleProvider, reduce) {
            DeviceCapabilitiesScreen(environment, presentation, router::back,
                onOpenCapability = { router.open(builtInCapabilityRoute(it.routeKey)) },
                onOpenPlugins = { router.open(SettingsRoutes.PLUGINS) })
        }
        addBuiltInDeviceCapabilityPages(containerColor, roleProvider, reduce, environment, localRuntime, presentation, router::back)
        settingsComposable(
            route = SettingsRoutes.CAPABILITY,
            containerColor = containerColor,
            roleProvider = roleProvider,
            reduced = reduce,
            arguments = listOf(navArgument("pluginId") { type = NavType.StringType }, navArgument("capability") { type = NavType.StringType }),
        ) { destination ->
            CapabilitySettingsScreen(destination.arguments?.getString("pluginId").orEmpty(), destination.arguments?.getString("capability").orEmpty(),
                environment, localRuntime, presentation, router::back, onRequestScreenCaptureAuthorization,
                onOpenPlugins = { router.open(SettingsRoutes.PLUGINS) })
        }
        settingsComposable(SettingsRoutes.PLUGINS, containerColor, roleProvider, reduce) {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            PluginManagementScreen(uiState.allowRuntimePlugins, uiState.pluginRuntimesWired, router::back,
                onOpenNotificationSettings = { router.open(SettingsRoutes.NOTIFICATIONS) }, presentation = presentation,
                onOpenCapability = { plugin, capability -> router.open(capabilitySettingsRoute(plugin, capability)) },
                onOpenScreen = { router.open(SettingsRoutes.SCREEN_CAPABILITY) }, onOpenAuthorizations = { router.open(SettingsRoutes.PAIRING) })
        }
    }

    fun NavGraphBuilder.administrationPages(roleProvider: (String) -> NavPageTransitionRole?) {
        settingsComposable(SettingsRoutes.SECURITY, containerColor, roleProvider, reduce) {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            SecuritySettingsScreen(uiState, presentation, router::back,
                onToggleTrustMode = { if (it) dialogs.trust = true else viewModel.disableTrustMode() },
                onOpenAudit = { router.open(SettingsRoutes.AUDIT_LOG) }, onRequestEmergencyStop = { dialogs.emergency = true })
        }
        settingsLogDestinations(containerColor, roleProvider, reduce, presentation, router::back, app?.runtimeLogStore, viewModel.auditSummary)
        settingsComposable(SettingsRoutes.ADVANCED, containerColor, roleProvider, reduce) {
            AdvancedSettingsScreen(localRuntime, presentation, router::back,
                onOpenUpdates = { router.open(SettingsRoutes.APP_UPDATES) }, onOpenBuildDetails = { router.open(SettingsRoutes.BUILD_DETAILS) },
                onOpenLicenses = { router.open(SettingsRoutes.LICENSES) }, onOpenBackup = { router.open(SettingsRoutes.BACKUP) },
                onOpenLogs = { router.open(SettingsRoutes.LOGS) },
                onReplayOnboarding = { app?.onboardingPreferences?.startReplay(); router.onBack() }, remoteRuntime = remoteRuntime)
        }
        settingsComposable(SettingsRoutes.APP_UPDATES, containerColor, roleProvider, reduce) {
            AppUpdateRoute(onBack = router::back, presentation = presentation)
        }
        settingsComposable(SettingsRoutes.BUILD_DETAILS, containerColor, roleProvider, reduce) {
            BuildDetailsScreen(presentation, router::back)
        }
        settingsComposable(SettingsRoutes.LICENSES, containerColor, roleProvider, reduce) {
            OpenSourceNoticesScreen(presentation, router::back)
        }
        settingsComposable(SettingsRoutes.BACKUP, containerColor, roleProvider, reduce) {
            SettingsBackupRoute(presentation, router::back, remoteRuntime)
        }
    }
}

private class SettingsDialogs(
    trustState: androidx.compose.runtime.MutableState<Boolean>,
    emergencyState: androidx.compose.runtime.MutableState<Boolean>,
) {
    var trust by trustState
    var emergency by emergencyState
}

@Composable
private fun rememberSettingsDialogs() = SettingsDialogs(
    rememberSaveable { mutableStateOf(false) }, rememberSaveable { mutableStateOf(false) },
)

@Composable
private fun SettingsSafetyDialogs(viewModel: SettingsViewModel, state: SettingsDialogs) {
    if (state.trust) AlertDialog(
        properties = DialogProperties(dismissOnClickOutside = false),
        onDismissRequest = { state.trust = false }, title = { Text("开启开发者信任模式？") },
        text = { Text("原生插件将使用本应用的权限并访问全部数据。请仅在信任插件来源时开启。\n\n${DeveloperTrustMode.Acknowledgement.REQUIRED_TEXT}") },
        confirmButton = { TextButton(shapes = ButtonDefaults.shapes(), onClick = { viewModel.enableTrustMode(); state.trust = false }) { Text("我已知晓并开启") } },
        dismissButton = { TextButton(shapes = ButtonDefaults.shapes(), onClick = { state.trust = false }) { Text("取消") } })
    if (state.emergency) AlertDialog(
        properties = DialogProperties(dismissOnClickOutside = false),
        onDismissRequest = { state.emergency = false }, title = { Text("紧急停止所有插件？") },
        text = { Text("将立即停止所有插件并撤销临时授权，需重启应用恢复。保存的设置与系统权限不变。") },
        confirmButton = { TextButton(shapes = ButtonDefaults.shapes(), onClick = { viewModel.emergencyStop(); state.emergency = false }) { Text("确认停止", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(shapes = ButtonDefaults.shapes(), onClick = { state.emergency = false }) { Text("取消") } })
}

private fun NavGraphBuilder.settingsLogDestinations(
    containerColor: Color,
    roleProvider: (String) -> NavPageTransitionRole?,
    reduced: Boolean,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    store: RuntimeLogStore?,
    auditSummary: StateFlow<AuditSummarySnapshot?>,
) {
    settingsComposable(SettingsRoutes.AUDIT_LOG, containerColor, roleProvider, reduced) {
        val audit by auditSummary.collectAsStateWithLifecycle()
        AuditSettingsScreen(audit, presentation, onBack)
    }
    settingsComposable(SettingsRoutes.LOGS, containerColor, roleProvider, reduced) { entry ->
        SettingsLogRoute(entry, store, auditSummary, presentation, onBack)
    }
}

/** 统一注入设置子路由的 [ProvideSharedVisibilityScope] 与分层导航视差阴影修饰。 */
private fun NavGraphBuilder.addBuiltInDeviceCapabilityPages(
    containerColor: Color,
    roleProvider: (String) -> NavPageTransitionRole?,
    reduced: Boolean,
    environment: PlatformSettingsEnvironment,
    runtime: com.openandroidintelligence.mobile.LocalSettingsRuntime?,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
) {
    for (group in BuiltInDeviceCapability.entries) {
        settingsComposable(builtInCapabilityRoute(group.routeKey), containerColor, roleProvider, reduced) {
            BuiltInCapabilitySettingsScreen(group, environment, runtime, presentation, onBack)
        }
    }
}

private fun NavGraphBuilder.settingsComposable(
    route: String,
    containerColor: Color,
    roleProvider: (String) -> NavPageTransitionRole?,
    reduced: Boolean,
    arguments: List<NamedNavArgument> = emptyList(),
    content: @Composable (NavBackStackEntry) -> Unit,
) {
    composable(route = route, arguments = arguments) { backStackEntry ->
        ProvideSharedVisibilityScope {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(containerColor)
                    .navPageTransitionDecoration(
                        roleProvider = { roleProvider(backStackEntry.id) },
                        reduced = reduced,
                    ),
            ) {
                content(backStackEntry)
            }
        }
    }
}
