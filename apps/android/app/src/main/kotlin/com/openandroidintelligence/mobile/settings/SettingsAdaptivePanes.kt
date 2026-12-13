package com.openandroidintelligence.mobile.settings

import androidx.compose.foundation.layout.Box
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
import com.openandroidintelligence.conversation.components.SettingsNavigationItem
import com.openandroidintelligence.conversation.components.SettingsSegmentedList
import com.openandroidintelligence.design.adaptive.LocalSettingsDetailHost
import com.openandroidintelligence.design.adaptive.currentAdaptiveLayout
import com.openandroidintelligence.mobile.SettingsPresentation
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
        val hidden = PaneAdaptedValue.Hidden
        val expanded = PaneAdaptedValue.Expanded
        ListDetailPaneScaffold(
            directive = window.directive,
            value = ThreePaneScaffoldValue(expanded, if (showList) expanded else hidden, hidden),
            listPane = {
                if (showList) Box(Modifier.fillMaxSize().testTag("settings-categories")) { list() }
            },
            detailPane = {
                Box(Modifier.fillMaxSize().testTag("settings-navigation")) { navigation() }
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
    SettingsPageScaffold(
        stringResource(UiR.string.settings_title),
        presentation,
        onClose,
        closeSemantics = route != null || presentation == SettingsPresentation.SIDEBAR,
    ) { padding ->
        SettingsPageColumn(padding) {
            SettingsSegmentedList(SettingsCategory.entries.size) { index ->
                val category = SettingsCategory.entries[index]
                SettingsNavigationItem(
                    headline = category.label,
                    supporting = category.summary,
                    selected = route?.let { it == category.route || settingsOwner(it) == category.route },
                    icon = when (category) {
                        SettingsCategory.APPEARANCE -> Icons.Default.Palette
                        SettingsCategory.CONNECTION -> Icons.Default.Hub
                        SettingsCategory.NOTIFICATIONS -> Icons.Default.Notifications
                        SettingsCategory.CAPABILITIES -> Icons.Default.Extension
                        SettingsCategory.SECURITY -> Icons.Default.Security
                        SettingsCategory.ADVANCED -> Icons.Default.Info
                    },
                    onClick = { onCategory(category.route) },
                )
            }
        }
    }
}
