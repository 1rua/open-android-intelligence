package com.openandroidintelligence.conversation.workbench

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import com.openandroidintelligence.design.adaptive.LocalSettingsDetailHost
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.motion.AppTransitions
import com.openandroidintelligence.conversation.motion.FullscreenPredictiveSlideOverlay
import com.openandroidintelligence.conversation.motion.NavPageTransitionRole
import com.openandroidintelligence.conversation.motion.PredictiveOverlayBackController
import com.openandroidintelligence.conversation.motion.ProvideSharedVisibilityScope
import com.openandroidintelligence.conversation.motion.navPageTransitionDecoration
import com.openandroidintelligence.conversation.motion.rememberPredictiveOverlayBackController
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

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
            sidebarPanel = sidebarPanel,
            sidebarInsets = sidebarInsets,
            reduceMotion = reduceMotion,
            savedSidebarState = savedSidebarState,
            drawerContent = drawerContent,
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
            drawerContent = drawerContent,
            movableMain = movableMain,
            movableSettings = movableSettings,
            dismissPhoneSettings = dismissPhoneSettings,
        )
    }
}

@Composable
private fun WorkbenchTabletLayout(
    sidebarPanel: SidebarPanel,
    sidebarInsets: WindowInsets,
    reduceMotion: Boolean,
    savedSidebarState: SaveableStateHolder,
    drawerContent: @Composable () -> Unit,
    movableMain: @Composable () -> Unit,
    movableSettings: @Composable (() -> Unit) -> Unit,
    onCloseSettings: () -> Unit,
) {
    val sidebarTransitionRoles = remember { mutableMapOf<SidebarPanel, NavPageTransitionRole>() }
    val detail = remember { mutableStateOf(false) }
    val update = remember { { visible: Boolean -> detail.value = visible } }
    Box(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.width(Dimensions.DrawerWidth))
            VerticalDivider()
            Box(Modifier.weight(1f)) { movableMain() }
        }
        val width = if (detail.value && sidebarPanel == SidebarPanel.SETTINGS) Modifier.fillMaxWidth()
            else Modifier.width(Dimensions.DrawerWidth)
        Box(
            width.fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .clipToBounds()
                .windowInsetsPadding(sidebarInsets),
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
                            SidebarPanel.CONVERSATIONS -> savedSidebarState.SaveableStateProvider(panel) { drawerContent() }
                            SidebarPanel.SETTINGS -> CompositionLocalProvider(LocalSettingsDetailHost provides update) {
                                movableSettings(onCloseSettings)
                            }
                        }
                    }
                }
            }
        }
    }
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
    val latestPhoneDrawerContent by rememberUpdatedState(drawerContent)
    val movablePhoneDrawer = remember { movableContentOf { latestPhoneDrawerContent() } }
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
                    ModalDrawerSheet(
                        modifier = Modifier.width(Dimensions.DrawerWidth).testTag("workbench-drawer"),
                        windowInsets = sidebarInsets,
                    ) { movablePhoneDrawer() }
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
            shape = RoundedCornerShape(topStart = AppRadius.Card, topEnd = AppRadius.Card),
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
    if (showRenameDialog) {
        WorkbenchRenameThreadDialog(
            renameDraft = renameDraft,
            onRenameDraftChange = onRenameDraftChange,
            onConfirm = {
                val trimmed = renameDraft.trim()
                if (trimmed.isNotEmpty()) controller.renameActiveThread(trimmed)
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
        shape = RoundedCornerShape(AppRadius.Card),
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
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(UiR.string.common_action_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(UiR.string.common_action_cancel)) } },
    )
}
