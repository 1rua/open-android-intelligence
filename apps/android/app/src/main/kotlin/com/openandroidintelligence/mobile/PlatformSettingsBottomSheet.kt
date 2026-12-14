package com.openandroidintelligence.mobile

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import com.openandroidintelligence.conversation.motion.FullscreenPredictiveSlideOverlay
import com.openandroidintelligence.conversation.motion.rememberPredictiveOverlayBackController
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.design.adaptive.LocalSettingsDetailHost
import com.openandroidintelligence.design.adaptive.currentAdaptiveLayout
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlinx.coroutines.launch

/** 宽屏登录抽屉由 Material 处理根层返回，常驻工作台侧栏仍由设置页关闭。 */
internal val LocalSettingsDrawerHandlesBack = compositionLocalOf { false }

/**
 * 登录等非工作台页面的设置承载容器：
 * - 紧凑屏/手机端：使用全屏侧滑设置页面（从左向右滑入，translationX = -screenWidth -> 0；向左滑出，0 -> -screenWidth），覆盖全部宽度。
 * - 宽屏/平板端：分类在侧栏展示，进入子页后并排展示两栏。
 */
@Composable
internal fun PlatformSettingsDrawer(
    open: Boolean,
    onDismiss: () -> Unit,
    environment: PlatformSettingsEnvironment,
    runtime: LocalSettingsRuntime? = null,
    onRequestScreenCaptureAuthorization: () -> Unit,
    content: @Composable () -> Unit,
) {
    PlatformSettingsDrawer(
        open = open,
        onDismiss = onDismiss,
        settingsContent = { presentation, onBack ->
            SettingsScreen(
                environment = environment,
                runtime = runtime,
                onBack = onBack,
                presentation = presentation,
                onRequestScreenCaptureAuthorization = onRequestScreenCaptureAuthorization,
                hostOpen = open,
            )
        },
        content = content,
    )
}

/** 同一份设置内容只改变承载位置；导航、未保存表单和滚动状态随内容一起移动。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlatformSettingsDrawer(
    open: Boolean,
    onDismiss: () -> Unit,
    settingsContent: @Composable (presentation: SettingsPresentation, onBack: () -> Unit) -> Unit,
    content: @Composable () -> Unit,
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val currentSettingsContent by rememberUpdatedState(settingsContent)
    val movableSettings = remember {
        movableContentOf<SettingsPresentation, () -> Unit> { presentation, onBack ->
            currentSettingsContent(presentation, onBack)
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val windowMaxWidth = maxWidth
        val expanded = currentAdaptiveLayout(maxWidth, maxHeight).supportsSideBySide
        val phoneOverlayController = rememberPredictiveOverlayBackController(
            overlayOpen = open,
            enabled = !expanded && open,
            reduced = reduceMotion,
            onDismiss = onDismiss,
        )

        val detail = remember { mutableStateOf(false) }
        val update = remember { { visible: Boolean -> detail.value = visible } }
        CompositionLocalProvider(LocalSettingsDetailHost provides if (expanded) update else null) {
            if (expanded) {
                WideSettingsDrawer(
                    open, onDismiss, reduceMotion, windowMaxWidth, detail.value,
                    movableSettings, content,
                )
            } else {
                // 手机/紧凑端：全屏侧滑设置（同步驱动背景视差与手势预测性返回），不留侧栏缝隙或残留可见内容
                FullscreenPredictiveSlideOverlay(
                    controller = phoneOverlayController,
                    reduced = reduceMotion,
                    modifier = Modifier.fillMaxSize(),
                    overlayTestTag = "phone-fullscreen-settings-container",
                    backgroundContent = { content() },
                    overlayContent = { movableSettings(SettingsPresentation.SCREEN, onDismiss) },
                )
            }
        }
    }
}

@Composable
private fun WideSettingsDrawer(
    open: Boolean, onDismiss: () -> Unit, reduceMotion: Boolean, windowWidth: Dp, detail: Boolean,
    movableSettings: @Composable (SettingsPresentation, () -> Unit) -> Unit,
    content: @Composable () -> Unit,
) {
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    SyncSettingsDrawer(drawer, open, reduceMotion, onDismiss)
    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = open,
        drawerContent = {
            // 宿主改变宽度时子页导航可先于新抽屉注册，详情和减少动态模式都不安装抽屉手势处理器。
            val handlesBack = open && !detail && !reduceMotion
            val modifier = Modifier.width(if (detail) windowWidth else Dimensions.DrawerWidth).testTag("platform-settings-drawer")
            val insets = if (detail) WindowInsets(0, 0, 0, 0) else
                WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)
            val settings: @Composable ColumnScope.() -> Unit = {
                if (open || !drawer.isClosed || drawer.isAnimationRunning) {
                    CompositionLocalProvider(LocalSettingsDrawerHandlesBack provides handlesBack) {
                        movableSettings(SettingsPresentation.SIDEBAR) {
                            scope.launch {
                                if (reduceMotion) drawer.snapTo(DrawerValue.Closed) else drawer.close()
                            }
                        }
                    }
                }
            }
            if (handlesBack) {
                ModalDrawerSheet(drawerState = drawer, modifier = modifier, windowInsets = insets, content = settings)
            } else {
                ModalDrawerSheet(modifier = modifier, windowInsets = insets, content = settings)
            }
        },
        content = content,
    )
}

@Composable
private fun SyncSettingsDrawer(drawer: DrawerState, open: Boolean, reduceMotion: Boolean, onDismiss: () -> Unit) {
    val currentDismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(open, reduceMotion) {
        when {
            reduceMotion -> drawer.snapTo(if (open) DrawerValue.Open else DrawerValue.Closed)
            open -> drawer.open()
            else -> drawer.close()
        }
    }
    ObserveDrawerDismissal(drawer, open) { currentDismiss() }
}

@Composable
private fun ObserveDrawerDismissal(drawer: DrawerState, open: Boolean, currentDismiss: () -> Unit) {
    LaunchedEffect(open) {
        if (!open) return@LaunchedEffect
        var wasOpeningOrOpen = false
        snapshotFlow { Triple(drawer.currentValue, drawer.targetValue, drawer.isAnimationRunning) }
            .collect { (current, target, animating) ->
                if (current == DrawerValue.Open || target == DrawerValue.Open) wasOpeningOrOpen = true
                if (wasOpeningOrOpen && current == DrawerValue.Closed && target == DrawerValue.Closed && !animating) {
                    currentDismiss()
                }
            }
    }
}
