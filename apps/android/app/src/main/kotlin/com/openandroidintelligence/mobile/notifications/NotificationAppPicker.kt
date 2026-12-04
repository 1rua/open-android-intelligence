package com.openandroidintelligence.mobile.notifications

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import android.view.Gravity
import android.view.WindowManager
import androidx.core.graphics.drawable.toBitmap
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.ui.resources.R as UiR

/** 复用系统应用目录和选择列表，onSave 为空时勾选即时写入。 */
@Composable
internal fun NotificationAppPicker(
    apps: List<InstalledNotificationApp>?,
    loadFailed: Boolean,
    savedPackages: List<String>,
    selectedPackages: List<String>,
    rejection: String?,
    onSelectionChanged: (List<String>) -> Unit,
    onRetry: () -> Unit,
    onReloadSelection: () -> Unit,
    onCancel: () -> Unit,
    onSave: (() -> Unit)?,
    saving: Boolean = false,
    presentation: SettingsPresentation = SettingsPresentation.SCREEN,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val installed = remember(apps) { apps.orEmpty().mapTo(linkedSetOf()) { it.packageId } }
    val candidates = remember(apps, installed, savedPackages, selectedPackages) {
        apps.orEmpty() + (savedPackages + selectedPackages).distinct().filterNot(installed::contains)
            .map { InstalledNotificationApp(packageId = it, label = it) }
    }
    val filtered = remember(candidates, query) { candidates.filter { it.matches(query.trim()) } }
    val view = PickerView(apps != null, loadFailed, candidates, filtered, installed, selectedPackages.toSet(), rejection, saving)
    val actions = PickerActions(onSelectionChanged, onRetry, onReloadSelection, onCancel, onSave)
    val sidebar = presentation == SettingsPresentation.SIDEBAR
    Dialog(onDismissRequest = { if (!saving) onCancel() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        if (sidebar) {
            SidebarPickerSurface { PickerContent(view, actions, query, { query = it }, sidebar = true) }
        } else {
            Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
                Box(contentAlignment = Alignment.TopCenter) { PickerContent(view, actions, query, { query = it }, sidebar = false) }
            }
        }
    }
}

private data class PickerView(
    val loaded: Boolean,
    val failed: Boolean,
    val candidates: List<InstalledNotificationApp>,
    val filtered: List<InstalledNotificationApp>,
    val installed: Set<String>,
    val selected: Set<String>,
    val rejection: String?,
    val saving: Boolean,
)

private data class PickerActions(
    val select: (List<String>) -> Unit,
    val retry: () -> Unit,
    val reload: () -> Unit,
    val close: () -> Unit,
    val save: (() -> Unit)?,
) {
    val staged get() = save != null
}

private fun InstalledNotificationApp.matches(query: String) =
    label.contains(query, ignoreCase = true) || packageId.contains(query, ignoreCase = true)

@Composable
private fun SidebarPickerSurface(content: @Composable () -> Unit) {
    // 窗口宽度与侧栏一致，侧栏外继续由工作台接收交互。
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    val drawerWidth = with(LocalDensity.current) { Dimensions.DrawerWidth.roundToPx() }
    androidx.compose.runtime.SideEffect {
        window?.setDimAmount(0f)
        window?.setGravity(Gravity.START or Gravity.TOP)
        window?.setLayout(drawerWidth, WindowManager.LayoutParams.MATCH_PARENT)
    }
    Box(
        modifier = Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Vertical + WindowInsetsSides.Start))
            .imePadding(),
        contentAlignment = Alignment.TopStart,
    ) {
        Surface(color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.widthIn(max = Dimensions.DrawerWidth).fillMaxSize().testTag("notification-picker-sidebar"), content = content)
    }
}

@Composable
private fun PickerContent(view: PickerView, actions: PickerActions, query: String, onSearch: (String) -> Unit, sidebar: Boolean) {
    Scaffold(
        modifier = Modifier.widthIn(max = Dimensions.ReadingWidth).fillMaxSize().testTag("notification-app-picker"),
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = if (sidebar) WindowInsets(0, 0, 0, 0) else WindowInsets.systemBars,
        topBar = { PickerTopBar(view, actions, sidebar) },
    ) { padding -> PickerList(view, actions, query, onSearch, padding) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PickerTopBar(view: PickerView, actions: PickerActions, sidebar: Boolean) {
    TopAppBar(
        windowInsets = if (sidebar) WindowInsets(0, 0, 0, 0) else androidx.compose.material3.TopAppBarDefaults.windowInsets,
        title = { Text(stringResource(UiR.string.capability_action_select_apps)) },
        navigationIcon = {
            IconButton(onClick = actions.close, enabled = !view.saving) {
                val label = if (actions.staged) "取消选择" else stringResource(UiR.string.common_action_close)
                Icon(Icons.Default.Close, contentDescription = label)
            }
        },
        actions = {
            actions.save?.let { save ->
                TextButton(onClick = save, enabled = !view.saving && view.loaded && !view.failed && view.rejection == null,
                    modifier = Modifier.testTag("notification-app-save")) { Text("保存") }
            }
        },
    )
}

@Composable
private fun PickerList(view: PickerView, actions: PickerActions, query: String, onSearch: (String) -> Unit, padding: PaddingValues) {
    LazyColumn(
        modifier = Modifier.padding(padding).consumeWindowInsets(padding).imePadding()
            .padding(horizontal = Dimensions.ScreenHorizontal).fillMaxSize().testTag("notification-app-list"),
    ) {
        item(key = "notification-picker:summary") { PickerSummary(view.selected.size, actions.staged) }
        if (actions.staged && BuildConfig.FLAVOR == "play") {
            item(key = "notification-picker:visibility-note") {
                Text("此发行版仅显示系统允许查询的已安装应用。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = Dimensions.SpaceSmall))
            }
        }
        item(key = "notification-picker:search") {
            OutlinedTextField(enabled = !view.saving, value = query, onValueChange = onSearch, singleLine = true,
                label = { Text(stringResource(UiR.string.capability_app_search)) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                modifier = Modifier.fillMaxWidth().padding(bottom = Dimensions.SpaceSmall).testTag("notification-app-search"))
        }
        addPickerSelectionActions(view, actions)
        addPickerRejection(view, actions)
        addPickerResults(view, actions, query.isBlank())
    }
}

@Composable
private fun PickerSummary(count: Int, staged: Boolean) {
    Text(
        text = if (staged) "已选 $count 个应用；未选择任何应用时不会采集通知。"
        else stringResource(UiR.string.capability_notification_select_apps, count),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = Dimensions.SpaceSmall),
    )
}

private fun LazyListScope.addPickerSelectionActions(view: PickerView, actions: PickerActions) {
    if (!view.loaded || view.failed || view.candidates.isEmpty()) return
    val targetApps = if (actions.staged && view.filtered.isEmpty()) view.candidates else view.filtered
    val targets = targetApps.mapTo(linkedSetOf()) { it.packageId }
    val allSelected = targets.isNotEmpty() && view.selected.containsAll(targets)
    item(key = "notification-picker:select-all") {
        TextButton(enabled = !view.saving, onClick = {
            actions.select((if (allSelected) view.selected - targets else view.selected + targets).toList())
        }, modifier = Modifier.testTag("notification-app-select-all")) {
            Text(stringResource(if (allSelected) UiR.string.capability_apps_clear_selection else UiR.string.capability_apps_select_all))
        }
    }
    item(key = "notification-picker:invert-selection") {
        TextButton(enabled = !view.saving, onClick = {
            actions.select(((view.selected - targets) + (targets - view.selected)).toList())
        }, modifier = Modifier.testTag("notification-app-invert-selection")) {
            Text(stringResource(UiR.string.capability_apps_invert_selection))
        }
    }
}

private fun LazyListScope.addPickerRejection(view: PickerView, actions: PickerActions) {
    val rejection = view.rejection ?: return
    item(key = "notification-picker:rejection") {
        Text("设置没有保存成功：$rejection", color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = Dimensions.SpaceSmall))
    }
    item(key = "notification-picker:reload-selection") {
        TextButton(onClick = actions.reload, enabled = !view.saving) { Text("重新载入已保存选择") }
    }
}

private fun LazyListScope.addPickerResults(view: PickerView, actions: PickerActions, noSearch: Boolean) {
    when {
        view.failed -> item(key = "notification-picker:failure") {
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                if (actions.staged) Text("无法读取本机应用列表，请重试。", color = MaterialTheme.colorScheme.error)
                TextButton(onClick = actions.retry, enabled = !view.saving) { Text(stringResource(UiR.string.common_action_retry)) }
            }
        }
        !view.loaded -> item(key = "notification-picker:loading") {
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                CircularProgressIndicator(modifier = Modifier.size(Dimensions.Progress))
                if (actions.staged) Text("正在读取本机应用…")
            }
        }
        view.filtered.isEmpty() -> item(key = "notification-picker:empty") {
            val label = when {
                !actions.staged -> stringResource(UiR.string.capability_apps_empty)
                noSearch -> "未找到可选择的已安装应用。"
                else -> "没有匹配的应用。"
            }
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> items(view.filtered, key = { it.packageId }) { app -> PickerAppRow(app, view, actions) }
    }
}

@Composable
private fun PickerAppRow(app: InstalledNotificationApp, view: PickerView, actions: PickerActions) {
    val checked = app.packageId in view.selected
    ListItem(
        headlineContent = { Text(app.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            val description = when {
                app.packageId in view.installed -> app.packageId
                actions.staged -> "未安装或当前不可见，可以保留或取消原有选择"
                else -> stringResource(UiR.string.capability_app_unavailable)
            }
            Text(description)
        },
        leadingContent = { ApplicationIcon(app) },
        trailingContent = { Checkbox(checked = checked, onCheckedChange = null) },
        modifier = Modifier.testTag("notification-app-${app.packageId}")
            .toggleable(checked, enabled = !view.saving, role = Role.Checkbox) { selected ->
                actions.select((if (selected) view.selected + app.packageId else view.selected - app.packageId).toList())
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
