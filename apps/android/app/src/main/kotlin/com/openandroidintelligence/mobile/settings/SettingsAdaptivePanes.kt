package com.openandroidintelligence.mobile.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffold
import androidx.compose.material3.adaptive.layout.PaneAdaptedValue
import androidx.compose.material3.adaptive.layout.ThreePaneScaffoldValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.Dimensions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import com.openandroidintelligence.design.adaptive.LocalSettingsDetailHost
import com.openandroidintelligence.design.adaptive.currentAdaptiveLayout
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.SettingsRoutes
import com.openandroidintelligence.ui.resources.R as UiR

/** 导航栈固定在同一插槽内，折叠时仅切换分类列表的可见性。 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
internal fun SettingsAdaptivePanes(
    route: String?,
    list: @Composable () -> Unit,
    navigation: @Composable () -> Unit,
) {
    val inDetail = route != null && route != SettingsRoutes.OVERVIEW
    val host = LocalSettingsDetailHost.current
    SideEffect { host?.invoke(inDetail) }
    DisposableEffect(host) { onDispose { host?.invoke(false) } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val window = currentAdaptiveLayout(maxWidth, maxHeight)
        val showList = inDetail && window.supportsSideBySide
        // 先按宿主宽度分栏，再仅给临近系统栏的外侧留白，铰链仍使用窗口坐标。
        val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        val insetDetail = inDetail && host != null
        val start = safe.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)
        val end = if (showList) safe.only(WindowInsetsSides.Vertical + WindowInsetsSides.End) else safe
        val hidden = PaneAdaptedValue.Hidden
        val expanded = PaneAdaptedValue.Expanded
        ListDetailPaneScaffold(
            directive = window.directive,
            value = ThreePaneScaffoldValue(expanded, if (showList) expanded else hidden, hidden),
            listPane = {
                if (showList) {
                    val pane = if (insetDetail) Modifier.windowInsetsPadding(start) else Modifier
                    Box(pane.fillMaxSize().testTag("settings-categories")) { list() }
                }
            },
            detailPane = {
                val pane = if (insetDetail) Modifier.windowInsetsPadding(end) else Modifier
                Box(pane.fillMaxSize().testTag("settings-navigation")) { navigation() }
            },
        )
    }
}

@Composable
internal fun SettingsOverview(
    presentation: SettingsPresentation,
    onClose: () -> Unit,
    onCategory: (String) -> Unit,
    route: String? = null,
) {
    if (route == null && presentation == SettingsPresentation.SCREEN) {
        FullSettingsOverview(onClose, onCategory)
        return
    }
    SettingsPageScaffold(
        stringResource(UiR.string.settings_title), presentation, onClose, closeSemantics = true,
    ) { padding ->
        SettingsPageColumn(padding) { CategoryGroups(route, onCategory, Dimensions.MinimumTouchTarget) }
    }
}

/** 手机总览用可折叠的大标题。空间充足时增加行内留白，横屏和大字仍能滚动到最后一项。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FullSettingsOverview(onBack: () -> Unit, onCategory: (String) -> Unit) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val background = MaterialTheme.colorScheme.surfaceContainerLow
    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scroll.nestedScrollConnection),
        containerColor = background,
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(UiR.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(UiR.string.common_action_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = background, scrolledContainerColor = background),
                scrollBehavior = scroll,
            )
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            val space = Dimensions.SpaceLarge
            val count = SettingsCategory.entries.size - if (BuildConfig.ALLOW_PHONE_CONTROL) 0 else 1
            val gaps = ListItemDefaults.SegmentedGap * (count - 3)
            val height = ((maxHeight - space * 3 - Dimensions.SpaceMedium - gaps) / count)
                .coerceIn(Dimensions.MinimumTouchTarget, 112.dp)
            Column(
                modifier = Modifier.widthIn(max = Dimensions.ReadingWidth).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = Dimensions.ScreenHorizontal).padding(top = Dimensions.SpaceSmall, bottom = space),
                verticalArrangement = Arrangement.spacedBy(space),
            ) { CategoryGroups(null, onCategory, height) }
        }
    }
}

@Composable
private fun CategoryGroups(route: String?, onCategory: (String) -> Unit, height: Dp) {
    CategoryGroup(SettingsCategory.APPEARANCE, SettingsCategory.CONNECTION, route, onCategory, height)
    val capabilities = SettingsCategory.CAPABILITIES.takeIf { BuildConfig.ALLOW_PHONE_CONTROL }
    CategoryGroup(SettingsCategory.NOTIFICATIONS, capabilities, route, onCategory, height)
    CategoryGroup(SettingsCategory.SECURITY, SettingsCategory.ADVANCED, route, onCategory, height)
}

/** 相邻入口共享组内间距，跳转详情时仍由同一个导航栈保存选中项。 */
@Composable
private fun CategoryGroup(
    first: SettingsCategory,
    second: SettingsCategory?,
    route: String?,
    onCategory: (String) -> Unit,
    height: Dp,
) {
    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        val categories = listOfNotNull(first, second)
        categories.forEachIndexed { index, category ->
            val active = route == category.route || (route != null && settingsOwner(route) == category.route)
            val shape = ListItemDefaults.segmentedShapes(index, categories.size)
            val target = Modifier.fillMaxWidth().heightIn(min = height).semantics { role = Role.Button }
            val title = @Composable { Text(stringResource(category.labelRes), style = MaterialTheme.typography.titleMedium) }
            val description = @Composable {
                Text(stringResource(category.summaryRes), style = if (route == null) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall)
            }
            val symbol = @Composable { CategorySymbol(category, active) }
            if (route == null) {
                SegmentedListItem(
                    onClick = { onCategory(category.route) }, shapes = shape, modifier = target,
                    leadingContent = symbol, supportingContent = description,
                    trailingContent = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) },
                ) { title() }
            } else {
                SegmentedListItem(
                    selected = active, onClick = { onCategory(category.route) }, shapes = shape, modifier = target,
                    leadingContent = symbol, supportingContent = description,
                ) { title() }
            }
        }
    }
}

/** 三组沿用主题强调色。选中项使用实色图标底衬，文字与选中语义独立保留。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CategorySymbol(category: SettingsCategory, active: Boolean) {
    val colors = MaterialTheme.colorScheme
    val (icon, shape) = categorySymbol(category)
    val (background, foreground) = when {
        active -> colors.primary to colors.onPrimary
        category == SettingsCategory.APPEARANCE || category == SettingsCategory.CONNECTION ->
            colors.primaryContainer to colors.onPrimaryContainer
        category == SettingsCategory.NOTIFICATIONS || category == SettingsCategory.CAPABILITIES ->
            colors.tertiaryContainer to colors.onTertiaryContainer
        else -> colors.secondaryContainer to colors.onSecondaryContainer
    }
    // Material3 1.5.0 的 RoundedPolygon.toShape() 本身为 @Composable，内部已通过 remember 缓存 Shape，不能再套外层 remember。
    val cachedShape = shape.toShape()
    Box(Modifier.size(44.dp).background(background, cachedShape), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = foreground, modifier = Modifier.size(Dimensions.Icon))
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun categorySymbol(category: SettingsCategory) = when (category) {
    SettingsCategory.APPEARANCE -> Icons.Default.Palette to MaterialShapes.Cookie12Sided
    SettingsCategory.CONNECTION -> Icons.Default.Hub to MaterialShapes.Square
    SettingsCategory.NOTIFICATIONS -> Icons.Default.Notifications to MaterialShapes.Circle
    SettingsCategory.CAPABILITIES -> Icons.Default.Extension to MaterialShapes.Cookie4Sided
    SettingsCategory.SECURITY -> Icons.Default.Security to MaterialShapes.Gem
    SettingsCategory.ADVANCED -> Icons.Default.Info to MaterialShapes.Circle
}
