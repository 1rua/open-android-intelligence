package com.openandroidintelligence.mobile.onboarding

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.openandroidintelligence.conversation.theme.Dimensions
import androidx.compose.ui.Alignment
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.openandroidintelligence.ui.resources.R as UiR
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.AppearancePreferences
import com.openandroidintelligence.mobile.AppearanceSettings
import com.openandroidintelligence.mobile.onboarding.screens.AppearanceSetupScreen
import com.openandroidintelligence.mobile.onboarding.motion.ButtonRevealTransition
import com.openandroidintelligence.mobile.onboarding.motion.RevealOrigin
import com.openandroidintelligence.mobile.onboarding.motion.RevealPhase
import com.openandroidintelligence.mobile.onboarding.screens.RemoteConnectionChoiceScreen
import com.openandroidintelligence.mobile.onboarding.screens.RemoteGuideScreen
import com.openandroidintelligence.mobile.onboarding.screens.PermissionsScreen
import com.openandroidintelligence.mobile.onboarding.screens.WelcomeScreen
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityPermissionRequests
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlinx.coroutines.launch

/**
 * 首次启动引导的流程容器。
 *
 * 职责边界：
 * 1. **只负责引导流程本身**：阶段切换、返回键、权限状态查询、以及最后一段转场动画。
 * 2. **不碰登录**：流程结束后调用 [onFinished]，由宿主继续走既有的登录 / 工作台分支。
 *    这样登录、配对、会话逻辑一行都不用改（需求五.5、六.9）。
 * 3. **不伪造状态**：完成引导只写「用户走完了引导」，与 Gateway 是否连接完全无关。
 *
 * @param onFinished 用户点下「准备登录」或「了解完毕」并完成转场后回调。
 *   宿主据此把引导标记为完成，并显示原有的登录界面。
 * @param onExit 用户在欢迎页再按返回时退出引导（不标记完成，下次启动仍会展示）。
 * @param pluginPrimitives 已启用插件声明的 kernel primitive 集合，
 *   用于决定「设备能力」权限卡片是否出现（不存在的能力不展示）。
 */
@Composable
fun OnboardingFlow(
    state: OnboardingState,
    appearanceSettings: AppearanceSettings,
    appearancePreferences: AppearancePreferences,
    onStageChange: (OnboardingStage) -> Unit,
    onGatewaySelected: (String) -> Unit,
    onFinished: () -> Unit,
    onExit: () -> Unit,
    pluginPrimitives: Set<String> = emptySet(),
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val reduceMotion = LocalMotionPolicy.current.isReduced

    val permissions = rememberPermissionActions(context, pluginPrimitives)
    // ---- 转场状态 ----
    var revealPhase by remember { mutableStateOf<RevealPhase>(RevealPhase.Idle) }

    // 触摸和无障碍动作都能触发完成，转场期间只接受第一次。
    fun beginReveal(origin: RevealOrigin) {
        if (revealPhase !is RevealPhase.Idle) return
        revealPhase = RevealPhase.Expanding(origin, 0f)
        scope.launch {
            val progress = Animatable(0f)
            progress.animateTo(1f, MotionSpecs.effectsSlow(reduceMotion)) {
                revealPhase = RevealPhase.Expanding(origin, value)
            }
            revealPhase = RevealPhase.Settled
            onFinished()
            revealPhase = RevealPhase.Idle
        }
    }

    // 系统返回：流程内逐级回退；欢迎页再按则退出引导。
    //
    // 转场进行中必须**吞掉返回**：那段协程在结束时无条件调用 onFinished()，
    // 若此时用户已经退回上一页，仍会被标记「引导已完成」——用户没走完却被判定完成。
    BackHandler(enabled = true) {
        if (revealPhase !is RevealPhase.Idle) {
            // 转场是关键过渡，期间忽略返回；用户可在转场结束后正常操作。
            return@BackHandler
        }
        val previous = state.previous()
        if (previous != null) onStageChange(previous) else onExit()
    }

    Box(modifier.fillMaxSize()) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            // 阶段之间用统一的淡入淡出：引导页之间是「同一流程内的连续步骤」，
            // 用位移会让人误以为是层级的跳转；只有最后进入登录才用几何展开。
            AnimatedContent(
                targetState = state.stage,
                transitionSpec = {
                    val fade = MotionSpecs.fade<Float>(reduceMotion)
                    (fadeIn(fade) togetherWith fadeOut(fade)).using(
                        SizeTransform { _, _ -> MotionSpecs.morph(reduceMotion) },
                    )
                },
                label = "onboarding-stage",
            ) { stage ->
                OnboardingPage(
                    stage, state, appearanceSettings, appearancePreferences, permissions,
                    onStageChange, onGatewaySelected, ::beginReveal,
                )
            }
        }

        // 转场覆盖层：只有 Expanding / Settled 时才参与绘制。
        // 内容是引导页本身（不是登录页）的淡出 —— 登录页由宿主在 onFinished 后接管，
        // 因此这里只需要把引导页「化掉」，扩展面本身与页面同色，不会产生空白帧。
        if (revealPhase !is RevealPhase.Idle) {
            ButtonRevealTransition(
                phase = revealPhase,
                modifier = Modifier.fillMaxSize(),
            ) {
                // 转场期间呈现登录页的品牌标识：它是登录界面的第一个元素，
                // 被 ButtonRevealTransition 裁剪在扩展面内部，因此会真正「从按钮里长出来」。
                // 完整登录表单由宿主在 onFinished 之后接管，此处不做第二份登录实现。
                RevealLandingMark()
            }
        }
    }
}

@Composable
private fun OnboardingPage(
    stage: OnboardingStage,
    state: OnboardingState,
    appearanceSettings: AppearanceSettings,
    appearancePreferences: AppearancePreferences,
    permissions: PermissionActions,
    onStageChange: (OnboardingStage) -> Unit,
    onGatewaySelected: (String) -> Unit,
    beginReveal: (RevealOrigin) -> Unit,
) {
    val context = LocalContext.current
    when (stage) {
        OnboardingStage.WELCOME -> WelcomeScreen(
            onStart = { onStageChange(OnboardingStage.APPEARANCE) },
            modifier = Modifier.fillMaxSize(),
        )

        OnboardingStage.APPEARANCE -> AppearanceSetupScreen(
            settings = appearanceSettings,
            onSetTheme = appearancePreferences::setTheme,
            onSetDynamicColor = appearancePreferences::setDynamicColor,
            onSetPalette = appearancePreferences::selectPalette,
            onNext = { onStageChange(OnboardingStage.PERMISSIONS) },
            onBack = { onStageChange(OnboardingStage.WELCOME) },
            modifier = Modifier.fillMaxSize(),
        )

        OnboardingStage.PERMISSIONS -> PermissionsScreen(
            entries = permissions.entries,
            statuses = permissions.statuses,
            onRequestPermission = permissions.requestPermission,
            onOpenSystemSettings = { id -> openPermissionSettings(context, id) },
            onNext = { onStageChange(OnboardingStage.DEPLOYMENT) },
            onSkipOptional = { onStageChange(OnboardingStage.DEPLOYMENT) },
            onBack = { onStageChange(OnboardingStage.APPEARANCE) },
            modifier = Modifier.fillMaxSize(),
        )

        OnboardingStage.DEPLOYMENT -> RemoteConnectionChoiceScreen(
            onAlreadyDeployed = beginReveal,
            onNotDeployed = { onStageChange(OnboardingStage.GUIDE) },
            onBack = { onStageChange(OnboardingStage.PERMISSIONS) },
            modifier = Modifier.fillMaxSize(),
        )

        OnboardingStage.GUIDE -> RemoteGuideScreen(
            selectedGatewayId = state.lastGatewayId
                ?: "remote",
            onSelectGateway = onGatewaySelected,
            onDone = beginReveal,
            onBack = { onStageChange(OnboardingStage.DEPLOYMENT) },
            modifier = Modifier.fillMaxSize(),
        )

        // 已完成后不应再渲染任何引导页；宿主会立刻切到登录。
        OnboardingStage.COMPLETED -> Unit
    }
}

private fun openPermissionSettings(context: Context, id: String) {
    when (id) {
        "screen_capture" -> if (!openOnboardingAccessibilitySettings(context)) {
            Toast.makeText(context, UiR.string.perm_accessibility_settings_unavailable, Toast.LENGTH_LONG).show()
        }
        "notification_access" -> openNotificationAccessSettings(context)
        else -> openAppDetailsSettings(context)
    }
}

private data class PermissionActions(
    val entries: List<PermissionEntry>,
    val statuses: Map<String, PermissionStatus>,
    val requestPermission: (String) -> Unit,
)

/** 回到引导后检查系统授权结果，保留手动操作触发的权限申请和默认助理回访提示。 */
@Composable
private fun rememberPermissionActions(context: Context, pluginPrimitives: Set<String>): PermissionActions {
    val entries = remember(pluginPrimitives) { buildVisiblePermissions(pluginPrimitives) }
    val statuses = remember { mutableStateMapOf<String, PermissionStatus>() }
    val visit = rememberSaveable { mutableStateOf(AssistantSettingsVisit.IDLE) }
    fun refreshPermissions() {
        entries.forEach { entry ->
            statuses[entry.id] = resolvePermissionStatus(context, entry)
        }
    }
    ObservePermissionResume(context, entries, statuses, visit, ::refreshPermissions)
    val requestRuntimePermission = rememberRuntimePermissionRequest(context, statuses, ::refreshPermissions)
    fun requestPermission(id: String) {
        val entry = entries.firstOrNull { it.id == id } ?: return
        when {
            entry.systemRole != null -> visit.value = requestSystemRole(context, entry.systemRole)
            // 通知使用权是特殊权限：只能引导用户去系统设置页开启。
            id == "notification_access" -> openNotificationAccessSettings(context)
            else -> requestRuntimePermission(entry)
        }
    }
    return PermissionActions(entries, statuses.toMap(), ::requestPermission)
}

private fun requestSystemRole(context: Context, role: SystemRole): AssistantSettingsVisit {
    val opened = when (role) {
        SystemRole.ASSISTANT -> AssistantRole.openSettings(context)
    }
    if (opened) return AssistantSettingsVisit.LAUNCHED
    Toast.makeText(context, UiR.string.perm_role_assistant_settings_unavailable, Toast.LENGTH_LONG).show()
    return AssistantSettingsVisit.IDLE
}

@Composable
private fun ObservePermissionResume(
    context: Context,
    entries: List<PermissionEntry>,
    statuses: Map<String, PermissionStatus>,
    visit: androidx.compose.runtime.MutableState<AssistantSettingsVisit>,
    refreshPermissions: () -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context, entries) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    if (visit.value == AssistantSettingsVisit.LAUNCHED) {
                        visit.value = AssistantSettingsVisit.PAUSED
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    refreshPermissions()
                    if (visit.value == AssistantSettingsVisit.PAUSED) {
                        visit.value = AssistantSettingsVisit.IDLE
                        if (statuses["assistant_role"] == PermissionStatus.DENIED) {
                            Toast.makeText(context, UiR.string.perm_role_assistant_not_set_hint, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        refreshPermissions()
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

@Composable
private fun rememberRuntimePermissionRequest(
    context: Context,
    statuses: MutableMap<String, PermissionStatus>,
    refreshPermissions: () -> Unit,
): (PermissionEntry) -> Unit {
    // 记录本次申请对应的权限 id，结果回来后只更新那一张卡片。
    var pendingPermissionId by remember { mutableStateOf<String?>(null) }
    val singlePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        pendingPermissionId?.let { id ->
            statuses[id] = if (granted) PermissionStatus.GRANTED else PermissionStatus.DENIED
            // 通知权限的申请结果必须同步给既有的 ReplyNotificationSettings：
            // 它用 permissionRequested 标记避免登录后再次自动弹窗。若只在引导内记录，
            // 用户刚在这里拒绝，连上网关时又会被弹一次——正是需求禁止的重复弹窗。
            if (id == "notifications") {
                markNotificationRequested(context)
            }
        }
        pendingPermissionId = null
        refreshPermissions()
    }
    val requestDevicePermissions = rememberOnboardingDevicePermissionLauncher { results ->
        results.forEach { (permission, granted) ->
            manifestPermissionToEntryId(permission)?.let { id ->
                statuses[id] = if (granted) PermissionStatus.GRANTED else PermissionStatus.DENIED
            }
        }
        pendingPermissionId = null
        refreshPermissions()
    }
    return request@{ entry ->
        val id = entry.id
        if (id in setOf("sms", "call_log")) {
            val needed = entry.manifestPermissions.filter {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
            if (needed.isEmpty()) statuses[id] = PermissionStatus.GRANTED else requestDevicePermissions(needed)
        } else {
            val permission = entry.manifestPermissions.firstOrNull() ?: return@request
            pendingPermissionId = id
            notePermissionRequested(listOf(permission))
            singlePermissionLauncher.launch(permission)
        }
    }
}

private fun markNotificationRequested(context: Context) {
    val app = context.applicationContext as? OpenAndroidIntelligenceApplication ?: return
    app.remoteRuntime.replyNotifications.markPermissionRequested()
}

private enum class AssistantSettingsVisit {
    IDLE,
    LAUNCHED,
    PAUSED,
}

/** 打开本应用的系统详情页：权限被永久拒绝后的唯一可靠出口。 */
@Composable
private fun rememberOnboardingDevicePermissionLauncher(
    onResult: (Map<String, Boolean>) -> Unit,
): (List<String>) -> Unit {
    val context = LocalContext.current
    val requests = remember(context) { DeviceCapabilityPermissionRequests(context) }
    var retryable by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        results.forEach { (permission, granted) -> requests.recordResult(permission, permission in retryable, granted) }
        retryable = arrayListOf()
        onResult(results)
    }
    return { needed ->
        retryable = needed.filterTo(arrayListOf(), requests::showsRationale)
        launcher.launch(needed.toTypedArray())
    }
}

private fun openAppDetailsSettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

/** 打开系统「通知使用权」列表；Android 没有可供本应用直接勾选的接口。 */
private fun openNotificationAccessSettings(context: Context): Boolean = try {
    context.startActivity(
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    true
} catch (_: android.content.ActivityNotFoundException) {
    false
}

/**
 * 由 manifest 权限名反查权限卡片 id，用于多权限申请的逐项结果归属。
 *
 * 只处理本项目实际会申请的权限；未知权限返回 null（不制造假状态）。
 */
private fun manifestPermissionToEntryId(permission: String): String? = when (permission) {
    Manifest.permission.POST_NOTIFICATIONS -> "notifications"
    Manifest.permission.RECORD_AUDIO -> "microphone"
    Manifest.permission.READ_SMS -> "sms"
    Manifest.permission.READ_CALL_LOG -> "call_log"
    else -> null
}

/**
 * 转场期间显示的品牌标识。
 *
 * 只画「信号缝线 + 字标 + 一句说明」这三样登录页本来就有的东西，
 * 不复制登录表单——表单属于既有 Remote 连接页，引导流程不重复实现。
 * 它由 [ButtonRevealTransition] 裁剪在扩展面内，所以视觉上是随展开一起长出来的。
 */
@Composable
private fun RevealLandingMark() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        com.openandroidintelligence.conversation.components.SignalStitch(
            modifier = Modifier.height(Dimensions.BrandMark),
        )
        Spacer(modifier = Modifier.height(Dimensions.SpaceCompact))
        Text(
            text = "Open Android Intelligence",
            style = com.openandroidintelligence.conversation.theme.AppTextStyles.BrandWordmark,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(Dimensions.SpaceTiny))
        Text(
            text = stringResource(UiR.string.conn_onboarding_welcome_connect_title),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
