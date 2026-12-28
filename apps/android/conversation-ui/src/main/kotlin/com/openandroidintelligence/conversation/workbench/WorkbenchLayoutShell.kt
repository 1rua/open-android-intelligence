package com.openandroidintelligence.conversation.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.layout.AnimatedPane
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffold
import androidx.compose.material3.adaptive.layout.MutableThreePaneScaffoldState
import androidx.compose.material3.adaptive.layout.PaneAdaptedValue
import androidx.compose.material3.adaptive.layout.ThreePaneScaffoldValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.openandroidintelligence.conversation.motion.AppTransitions
import com.openandroidintelligence.conversation.motion.FullscreenPredictiveSlideOverlay
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.motion.NavPageTransitionRole
import com.openandroidintelligence.conversation.motion.PredictiveOverlayBackController
import com.openandroidintelligence.conversation.motion.ProvideSharedVisibilityScope
import com.openandroidintelligence.conversation.motion.navPageTransitionDecoration
import com.openandroidintelligence.conversation.motion.rememberPredictiveOverlayBackController
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.design.adaptive.LocalSettingsDetailHost
import com.openandroidintelligence.design.adaptive.currentAdaptiveLayout
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.launch

/** 会话栏的显隐由宿主管理。窄窗抽屉拥有独立开关，设置详情借用侧栏时保持原状态。 */
internal val LocalConversationSidebar = compositionLocalOf<MutableState<Boolean>?> { null }

/** 响应式容器壳：平板端常驻侧栏原地切换，手机端侧栏抽屉与全屏预测返回设置分层承载。 */
@Composable
internal fun WorkbenchResponsiveShell(
    expanded: Boolean,
    drawer: DrawerState,
    settingsOpen: Boolean,
    sidebarPanel: SidebarPanel,
    reduceMotion: Boolean,
    dismissPhoneSettings: () -> Unit,
    onSettingsOpenChange: (Boolean) -> Unit,
    drawerContent: @Composable () -> Unit,
    mainContent: @Composable () -> Unit,
    settingsPanel: (@Composable (onClose: () -> Unit) -> Unit)?,
) {
    val sidebarInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)
    val savedSidebarState = rememberSaveableStateHolder()
    val savedDrawer = rememberDrawerContent(drawerContent)
    val sidebarVisible = rememberSaveable { mutableStateOf(true) }
    val latestMainContent by rememberUpdatedState(mainContent)
    val movableMain = remember { movableContentOf { latestMainContent() } }
    val latestSettingsPanel by rememberUpdatedState(settingsPanel)
    val movableSettings = remember {
        movableContentOf<() -> Unit> { onClose ->
            savedSidebarState.SaveableStateProvider(SidebarPanel.SETTINGS) {
                latestSettingsPanel?.invoke(onClose)
            }
        }
    }
    // 在 if (expanded) 之前稳定注册覆盖层返回处理器，避免从宽屏折叠到窄屏时压在子页返回之上。
    val phoneOverlayController = rememberPredictiveOverlayBackController(
        overlayOpen = settingsOpen,
        enabled = !expanded && settingsOpen,
        reduced = reduceMotion,
        onDismiss = dismissPhoneSettings,
    )
    if (expanded) {
        WorkbenchTabletLayout(
            sidebarPanel = sidebarPanel, visible = sidebarVisible,
            sidebarInsets = sidebarInsets,
            reduceMotion = reduceMotion,
            drawerContent = savedDrawer,
            movableMain = movableMain,
            movableSettings = movableSettings,
            onCloseSettings = { onSettingsOpenChange(false) },
        )
    } else {
        WorkbenchPhoneLayout(
            drawer = drawer,
            settingsOpen = settingsOpen,
            sidebarInsets = sidebarInsets,
            reduceMotion = reduceMotion,
            phoneOverlayController = phoneOverlayController,
            drawerContent = savedDrawer,
            movableMain = movableMain,
            movableSettings = movableSettings,
            dismissPhoneSettings = dismissPhoneSettings,
        )
    }
}

@Composable
private fun WorkbenchTabletLayout(
    sidebarPanel: SidebarPanel,
    visible: MutableState<Boolean>,
    sidebarInsets: WindowInsets,
    reduceMotion: Boolean,
    drawerContent: @Composable () -> Unit,
    movableMain: @Composable () -> Unit,
    movableSettings: @Composable (() -> Unit) -> Unit,
    onCloseSettings: () -> Unit,
) {
    val sidebarTransitionRoles = remember { mutableMapOf<SidebarPanel, NavPageTransitionRole>() }
    val detail = remember { mutableStateOf(false) }
    val update = remember { { visible: Boolean -> detail.value = visible } }
    val overlay = detail.value && sidebarPanel == SidebarPanel.SETTINGS
    val sidebar: @Composable () -> Unit = {
        Box(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow)
                // 详情按完整窗口分栏后分别避开系统栏，避免 840dp 临界宽度被提前扣减。
                .clipToBounds().then(if (overlay) Modifier else Modifier.windowInsetsPadding(sidebarInsets)),
        ) {
            AnimatedContent(
                targetState = sidebarPanel,
                transitionSpec = { sidebarPanelTransition(targetState, sidebarTransitionRoles, reduceMotion) },
                modifier = Modifier.fillMaxSize(),
                label = "tablet-sidebar-content",
            ) { panel ->
                ProvideSharedVisibilityScope {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .navPageTransitionDecoration(roleProvider = { sidebarTransitionRoles[panel] }, reduced = reduceMotion),
                    ) {
                        when (panel) {
                            SidebarPanel.CONVERSATIONS -> drawerContent()
                            SidebarPanel.SETTINGS -> CompositionLocalProvider(LocalSettingsDetailHost provides update) {
                                movableSettings(onCloseSettings)
                            }
                        }
                    }
                }
            }
        }
    }
    val currentSidebar by rememberUpdatedState(sidebar)
    val movableSidebar = remember { movableContentOf { currentSidebar() } }
    val controls = visible.takeIf { sidebarPanel == SidebarPanel.CONVERSATIONS }
    CompositionLocalProvider(LocalConversationSidebar provides controls) {
        WorkbenchPanes(overlay, controls?.value != false, reduceMotion, movableSidebar, movableMain)
    }
}

/** 官方布局负责分隔铰链和阅读区间距。设置详情覆盖时保留会话和草稿，只公开前景语义。 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
private fun WorkbenchPanes(
    overlay: Boolean,
    visible: Boolean,
    reduced: Boolean,
    sidebar: @Composable () -> Unit,
    main: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val adaptive = currentAdaptiveLayout(maxWidth, maxHeight)
        val expanded = PaneAdaptedValue.Expanded
        val list = if (visible) expanded else PaneAdaptedValue.Hidden
        val target = ThreePaneScaffoldValue(expanded, list, PaneAdaptedValue.Hidden)
        val panes = remember { MutableThreePaneScaffoldState(target) }
        LaunchedEffect(target, reduced) {
            if (reduced) panes.snapTo(target) else panes.animateTo(target)
        }
        ListDetailPaneScaffold(
            directive = adaptive.directive,
            scaffoldState = panes,
            listPane = {
                AnimatedPane(Modifier.preferredWidth(Dimensions.DrawerWidth).fillMaxHeight()) {
                    if (!overlay) sidebar()
                }
            },
            detailPane = {
                AnimatedPane(boundsAnimationSpec = MotionSpecs.morph(reduced)) {
                    WorkbenchConversationPane(overlay, main)
                }
            },
        )
        if (overlay) sidebar()
    }
}

/** 覆盖详情时保留会话组合与输入内容，同时让键盘和读屏只访问前景。 */
@Composable
private fun WorkbenchConversationPane(covered: Boolean, content: @Composable () -> Unit) {
    val focus = LocalFocusManager.current
    val focused = remember { mutableStateOf(false) }
    LaunchedEffect(covered, focused.value) {
        if (covered && focused.value) focus.clearFocus(force = true)
    }
    val accessibility = if (covered) Modifier.clearAndSetSemantics {} else Modifier
    Box(
        Modifier.fillMaxSize().onFocusChanged { focused.value = it.hasFocus }
            .focusProperties { onEnter = { if (covered) cancelFocusChange() } }
            .focusGroup().then(accessibility),
    ) { content() }
}

private fun sidebarPanelTransition(
    targetState: SidebarPanel,
    roles: MutableMap<SidebarPanel, NavPageTransitionRole>,
    reduceMotion: Boolean,
) = if (targetState == SidebarPanel.SETTINGS) {
    roles[SidebarPanel.SETTINGS] = NavPageTransitionRole.FOREGROUND
    roles[SidebarPanel.CONVERSATIONS] = NavPageTransitionRole.BACKGROUND
    (AppTransitions.navEnter(reduceMotion) togetherWith AppTransitions.navExit(reduceMotion)).apply {
        targetContentZIndex = 1f
    }
} else {
    roles[SidebarPanel.CONVERSATIONS] = NavPageTransitionRole.BACKGROUND
    roles[SidebarPanel.SETTINGS] = NavPageTransitionRole.FOREGROUND
    (AppTransitions.navPopEnter(reduceMotion) togetherWith AppTransitions.navPopExit(reduceMotion)).apply {
        targetContentZIndex = -1f
    }
}

@Composable
private fun WorkbenchPhoneLayout(
    drawer: DrawerState,
    settingsOpen: Boolean,
    sidebarInsets: WindowInsets,
    reduceMotion: Boolean,
    phoneOverlayController: PredictiveOverlayBackController,
    drawerContent: @Composable () -> Unit,
    movableMain: @Composable () -> Unit,
    movableSettings: @Composable (() -> Unit) -> Unit,
    dismissPhoneSettings: () -> Unit,
) {
    FullscreenPredictiveSlideOverlay(
        controller = phoneOverlayController,
        reduced = reduceMotion,
        modifier = Modifier.fillMaxSize(),
        overlayTestTag = "phone-fullscreen-settings-container",
        backgroundContent = {
            ModalNavigationDrawer(
                drawerState = drawer,
                gesturesEnabled = !settingsOpen,
                drawerContent = {
                    val modifier = Modifier.width(Dimensions.DrawerWidth).testTag("workbench-drawer")
                        .releaseDrawerFocusWhenClosed(drawer)
                    if (reduceMotion) {
                        val scope = rememberCoroutineScope()
                        BackHandler(enabled = !settingsOpen && drawer.targetValue == DrawerValue.Open) {
                            scope.launch { drawer.snapTo(DrawerValue.Closed) }
                        }
                        ModalDrawerSheet(modifier = modifier, windowInsets = sidebarInsets) { drawerContent() }
                    } else {
                        ModalDrawerSheet(drawerState = drawer, modifier = modifier, windowInsets = sidebarInsets) {
                            drawerContent()
                        }
                    }
                },
            ) { movableMain() }
        },
        overlayContent = { movableSettings(dismissPhoneSettings) },
    )
}

/** 承载主工作台附件库底部面板与重命名弹窗。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkbenchModalOverlays(
    controller: WorkbenchController,
    state: WorkbenchUiState,
    entries: List<TimelineEntry>,
    showAttachmentLibrary: Boolean,
    onDismissAttachmentLibrary: () -> Unit,
    onPickGallery: () -> Unit,
    onPickDocument: () -> Unit,
    onPickCamera: () -> Unit,
    showRenameDialog: Boolean,
    renameDraft: String,
    onRenameDraftChange: (String) -> Unit,
    onDismissRenameDialog: () -> Unit,
) {
    if (showAttachmentLibrary) {
        ModalBottomSheet(
            onDismissRequest = onDismissAttachmentLibrary,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            AttachmentLibraryScreen(
                attachments = state.composerAttachments,
                onPickGallery = onPickGallery,
                onPickDocument = onPickDocument,
                onPickCamera = onPickCamera,
                onRemoveAttachment = controller::removeAttachment,
                onRetryAttachment = controller::retryAttachment,
                onClose = onDismissAttachmentLibrary,
                historical = entries.flatMap { it.attachments }.distinctBy { it.draftId },
                onDownloadHistorical = if (controller.downloadsSupported) controller::downloadAttachment else null,
                onRequestOriginalHistorical = controller::requestOriginalImage,
            )
        }
    }
    val activeController by rememberUpdatedState(controller)
    val targetId = state.activeThreadId
    if (showRenameDialog && targetId != null && state.isOnline && state.conversationRenameSupported) {
        WorkbenchRenameThreadDialog(
            renameDraft = renameDraft,
            onRenameDraftChange = onRenameDraftChange,
            onConfirm = {
                val trimmed = renameDraft.trim()
                // 导航与确认可能发生在同一帧，提交前再核实弹窗打开时的控制器和会话。
                if (activeController === controller && controller.state.value.activeThreadId == targetId && trimmed.isNotEmpty()) {
                    controller.renameThread(targetId, trimmed)
                }
                onDismissRenameDialog()
            },
            onDismiss = onDismissRenameDialog,
        )
    }
}

@Composable
private fun WorkbenchRenameThreadDialog(
    renameDraft: String,
    onRenameDraftChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(UiR.string.conv_workbench_title_rename_dialog)) },
        text = {
            OutlinedTextField(
                value = renameDraft,
                onValueChange = onRenameDraftChange,
                singleLine = true,
                label = { Text(stringResource(UiR.string.conv_workbench_title_rename_label)) },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(onClick = onConfirm, shapes = ButtonDefaults.shapes()) { Text(stringResource(UiR.string.common_action_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(UiR.string.common_action_cancel)) } },
    )
}
