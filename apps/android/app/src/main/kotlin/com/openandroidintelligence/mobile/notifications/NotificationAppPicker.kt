package com.openandroidintelligence.mobile.notifications

import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.graphics.drawable.toBitmap
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.motion.AppTransitions
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.settings.SettingsCardDivider
import com.openandroidintelligence.mobile.settings.SettingsPillTextField
import com.openandroidintelligence.mobile.settings.SettingsTonalPillButton
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

private const val PICKER_SCRIM_ALPHA = 0.24f
private val PickerInlineToolbarMinWidth = 290.dp

/** 从系统应用目录筛选，每次更改直接更新当前选择；开关采用平滑垂直过渡动画。 */
@Composable
internal fun NotificationAppPicker(
    apps: List<InstalledNotificationApp>?,
    loadFailed: Boolean,
    selectedPackages: Set<String>,
    enabled: Boolean,
    saveFailed: Boolean,
    presentation: SettingsPresentation,
    onSelectionChanged: (Set<String>) -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val installed = remember(apps) { apps.orEmpty().mapTo(linkedSetOf()) { it.packageId } }
    val candidates = remember(apps, installed, selectedPackages) {
        apps.orEmpty() + selectedPackages.filterNot(installed::contains)
            .map { InstalledNotificationApp(packageId = it, label = it) }
    }
    val filtered = remember(candidates, query) { candidates.filter { it.matches(query.trim()) } }
    val visibleState = remember { MutableTransitionState(false).apply { targetState = true } }
    var closeRequested by remember { mutableStateOf(false) }
    LaunchedEffect(closeRequested, visibleState.isIdle, visibleState.currentState) {
        if (closeRequested && visibleState.isIdle && !visibleState.currentState) onClose()
    }
    val requestClose: () -> Unit = {
        if (enabled && !closeRequested) {
            closeRequested = true
            visibleState.targetState = false
        }
    }
    val interactive = enabled && !closeRequested
    val view = PickerView(apps != null, loadFailed, filtered, installed, selectedPackages, interactive, saveFailed)
    val actions = PickerActions(onSelectionChanged, onRetry, requestClose)
    val sidebar = presentation == SettingsPresentation.SIDEBAR
    val parentDensity = LocalDensity.current
    Dialog(
        onDismissRequest = requestClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        CompositionLocalProvider(LocalDensity provides parentDensity) {
            PickerDialogHost(visibleState, sidebar) {
                PickerContent(view, actions, query, { query = it }, sidebar = sidebar)
            }
        }
    }
}

@Composable
private fun PickerDialogHost(
    visibleState: MutableTransitionState<Boolean>,
    sidebar: Boolean,
    content: @Composable () -> Unit,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    ConfigurePickerWindow(sidebar)
    val scrimAlpha by animateFloatAsState(
        targetValue = if (!sidebar && visibleState.targetState) PICKER_SCRIM_ALPHA else 0f,
        animationSpec = MotionSpecs.effectsDefault(reduced),
        label = "notification-picker-scrim",
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(if (scrimAlpha > 0.001f) Modifier.background(MaterialTheme.colorScheme.scrim.copy(alpha = scrimAlpha)) else Modifier),
    ) {
        AnimatedVisibility(
            visibleState = visibleState,
            enter = AppTransitions.verticalSheetEnter(reduced),
            exit = AppTransitions.verticalSheetExit(reduced),
            modifier = Modifier.fillMaxSize().testTag("notification-app-picker-sheet"),
        ) {
            if (sidebar) {
                SidebarPickerSurface(content)
            } else {
                Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.TopCenter) { content() }
                }
            }
        }
    }
}

@Composable
private fun ConfigurePickerWindow(sidebar: Boolean) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    val drawerWidth = with(LocalDensity.current) { Dimensions.DrawerWidth.roundToPx() }
    SideEffect {
        window?.setWindowAnimations(0)
        window?.setBackgroundDrawableResource(android.R.color.transparent)
        window?.setDimAmount(0f)
        if (sidebar) {
            window?.setGravity(Gravity.START or Gravity.TOP)
            window?.setLayout(drawerWidth, WindowManager.LayoutParams.MATCH_PARENT)
        }
    }
}

private data class PickerView(
    val loaded: Boolean,
    val failed: Boolean,
    val filtered: List<InstalledNotificationApp>,
    val installed: Set<String>,
    val selected: Set<String>,
    val enabled: Boolean,
    val saveFailed: Boolean,
)

private data class PickerActions(
    val select: (Set<String>) -> Unit,
    val retry: () -> Unit,
    val close: () -> Unit,
)

private fun InstalledNotificationApp.matches(query: String) =
    label.contains(query, ignoreCase = true) || packageId.contains(query, ignoreCase = true)

@Composable
private fun SidebarPickerSurface(content: @Composable () -> Unit) {
    // 窗口宽度与侧栏一致，侧栏外继续由工作台接收交互。
    Box(
        modifier = Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Vertical + WindowInsetsSides.Start))
            .imePadding(),
        contentAlignment = Alignment.TopStart,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.widthIn(max = Dimensions.DrawerWidth).fillMaxSize().testTag("notification-picker-sidebar"),
            content = content,
        )
    }
}

@Composable
private fun PickerContent(view: PickerView, actions: PickerActions, query: String, onSearch: (String) -> Unit, sidebar: Boolean) {
    val containerColor = if (sidebar) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surface
    Scaffold(
        modifier = Modifier.widthIn(max = Dimensions.ReadingWidth).fillMaxSize().testTag("notification-app-picker"),
        containerColor = containerColor,
        contentWindowInsets = if (sidebar) WindowInsets(0, 0, 0, 0) else WindowInsets.systemBars,
        topBar = { PickerTopBar(view, actions, sidebar, containerColor) },
    ) { padding -> PickerList(view, actions, query, onSearch, padding, sidebar) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PickerTopBar(view: PickerView, actions: PickerActions, sidebar: Boolean, containerColor: Color) {
    TopAppBar(
        windowInsets = if (sidebar) WindowInsets(0, 0, 0, 0) else TopAppBarDefaults.windowInsets,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = containerColor),
        title = { Text(stringResource(UiR.string.capability_action_select_apps)) },
        navigationIcon = {
            IconButton(onClick = actions.close, enabled = view.enabled) {
                Icon(Icons.Default.Close, contentDescription = stringResource(UiR.string.capability_apps_close))
            }
        },
        actions = {
            if (view.saveFailed) {
                Text(
                    stringResource(UiR.string.settings_audit_failed),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(end = Dimensions.SpaceSmall).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        },
    )
}

@Composable
private fun PickerList(
    view: PickerView,
    actions: PickerActions,
    query: String,
    onSearch: (String) -> Unit,
    padding: PaddingValues,
    sidebar: Boolean,
) {
    LazyColumn(
        contentPadding = PaddingValues(top = Dimensions.SpaceSmall, bottom = Dimensions.SpaceLarge),
        modifier = Modifier
            .padding(padding)
            .consumeWindowInsets(padding)
            .imePadding()
            .padding(horizontal = Dimensions.SpaceMedium)
            .fillMaxSize()
            .testTag("notification-app-list"),
    ) {
        item(key = "notification-picker:search") {
            SettingsPillTextField(
                value = query,
                onValueChange = onSearch,
                placeholder = stringResource(UiR.string.capability_app_search),
                enabled = view.enabled,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                modifier = Modifier.fillMaxWidth().testTag("notification-app-search"),
            )
        }
        item(key = "notification-picker:toolbar") { PickerToolbarRow(view, actions, sidebar) }
        addPickerResults(view, actions)
    }
}

@Composable
private fun PickerToolbarRow(view: PickerView, actions: PickerActions, sidebar: Boolean) {
    val showBulkActions = view.loaded && !view.failed && view.filtered.isNotEmpty()
    val viewportWidth = LocalConfiguration.current.screenWidthDp.dp
    val maxWidth = minOf(viewportWidth, if (sidebar) Dimensions.DrawerWidth else Dimensions.ReadingWidth)
    val availableWidth = (maxWidth - Dimensions.SpaceMedium * 2).coerceAtLeast(0.dp)
    val compactToolbar = availableWidth < PickerInlineToolbarMinWidth * LocalDensity.current.fontScale
    if (compactToolbar) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceCompact),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            PickerSelectionCountText(view.selected.size, maxLines = Int.MAX_VALUE)
            if (showBulkActions) PickerBulkActionPills(view, actions, Modifier.fillMaxWidth())
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceCompact),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PickerSelectionCountText(view.selected.size, maxLines = 1)
            if (showBulkActions) PickerBulkActionPills(view, actions)
        }
    }
}

@Composable
private fun PickerSelectionCountText(count: Int, maxLines: Int) {
    Text(
        text = stringResource(UiR.string.capability_notification_select_apps, count),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines,
        overflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PickerBulkActionPills(view: PickerView, actions: PickerActions, modifier: Modifier = Modifier) {
    val targets = remember(view.filtered) { view.filtered.mapTo(linkedSetOf()) { it.packageId } }
    val allSelected = view.selected.containsAll(targets)
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        SettingsTonalPillButton(
            label = stringResource(if (allSelected) UiR.string.capability_apps_clear_selection else UiR.string.capability_apps_select_all),
            enabled = view.enabled,
            maxLines = Int.MAX_VALUE,
            onClick = { actions.select(if (allSelected) view.selected - targets else view.selected + targets) },
            modifier = Modifier.testTag("notification-app-select-all"),
        )
        SettingsTonalPillButton(
            label = stringResource(UiR.string.capability_apps_invert_selection),
            enabled = view.enabled,
            maxLines = Int.MAX_VALUE,
            onClick = { actions.select((view.selected - targets) + (targets - view.selected)) },
            modifier = Modifier.testTag("notification-app-invert-selection"),
        )
    }
}

private fun LazyListScope.addPickerResults(view: PickerView, actions: PickerActions) {
    when {
        view.failed -> item(key = "notification-picker:failure") {
            SettingsSectionCard(contentPadding = PaddingValues(Dimensions.SpaceMedium)) {
                SettingsTonalPillButton(
                    label = stringResource(UiR.string.capability_apps_retry),
                    onClick = actions.retry,
                    enabled = view.enabled,
                )
            }
        }
        !view.loaded -> item(key = "notification-picker:loading") {
            SettingsSectionCard(contentPadding = PaddingValues(Dimensions.SpaceMedium)) {
                CircularProgressIndicator(modifier = Modifier.size(Dimensions.Progress))
            }
        }
        view.filtered.isEmpty() -> item(key = "notification-picker:empty") {
            SettingsSectionCard(contentPadding = PaddingValues(Dimensions.SpaceMedium)) {
                Text(
                    text = stringResource(UiR.string.capability_apps_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        else -> {
            val lastIndex = view.filtered.lastIndex
            itemsIndexed(view.filtered, key = { _, app -> app.packageId }) { index, app ->
                PickerAppCardRow(app, index, lastIndex, view, actions)
            }
        }
    }
}

/** 保持 LazyColumn 懒加载的同时，按首/中/尾圆角拼接成统一圆角大卡片。 */
private fun pickerItemCardShape(index: Int, lastIndex: Int): Shape = when {
    lastIndex <= 0 -> RoundedCornerShape(AppRadius.Card)
    index == 0 -> RoundedCornerShape(topStart = AppRadius.Card, topEnd = AppRadius.Card)
    index == lastIndex -> RoundedCornerShape(bottomStart = AppRadius.Card, bottomEnd = AppRadius.Card)
    else -> RectangleShape
}

@Composable
private fun PickerAppCardRow(
    app: InstalledNotificationApp,
    index: Int,
    lastIndex: Int,
    view: PickerView,
    actions: PickerActions,
) {
    Surface(
        shape = pickerItemCardShape(index, lastIndex),
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth()) {
            if (index > 0) SettingsCardDivider(Modifier.padding(horizontal = Dimensions.SpaceMedium))
            PickerAppRow(app, view, actions)
        }
    }
}

@Composable
private fun PickerAppRow(app: InstalledNotificationApp, view: PickerView, actions: PickerActions) {
    val checked = app.packageId in view.selected
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = {
            Text(
                text = app.label,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = {
            val description = if (app.packageId in view.installed) app.packageId
            else stringResource(UiR.string.capability_app_unavailable)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingContent = { ApplicationIcon(app) },
        trailingContent = { Checkbox(checked = checked, onCheckedChange = null) },
        modifier = Modifier.testTag("notification-app-${app.packageId}")
            .toggleable(checked, enabled = view.enabled, role = Role.Checkbox) { selected ->
                actions.select(if (selected) view.selected + app.packageId else view.selected - app.packageId)
            },
    )
}

@Composable
private fun ApplicationIcon(app: InstalledNotificationApp) {
    val size = with(LocalDensity.current) { Dimensions.LeadingIconContainer.roundToPx() }
    val bitmap = remember(app.icon, size) { app.icon?.toBitmap(width = size, height = size)?.asImageBitmap() }
    if (bitmap != null) {
        Image(bitmap, contentDescription = null, modifier = Modifier.size(Dimensions.LeadingIconContainer))
    } else {
        Icon(Icons.Default.Apps, contentDescription = null, modifier = Modifier.size(Dimensions.LeadingIconContainer))
    }
}
