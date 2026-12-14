package com.openandroidintelligence.mobile.notifications

import android.util.Log
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.role
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.openandroidintelligence.conversation.components.SettingsNavigationItem
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ImmediateNotificationAppPickerEntry(
    packageIds: Set<String>,
    enabled: Boolean,
    presentation: SettingsPresentation,
    saveFailed: Boolean = false,
    compactSurface: Boolean = false,
    onChange: (Set<String>) -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val headline = stringResource(UiR.string.capability_action_select_apps)
    val count = stringResource(UiR.string.capability_notification_select_apps, packageIds.size)
    val supporting = if (saveFailed) "$count\n${stringResource(UiR.string.settings_audit_failed)}" else count
    if (compactSurface) {
        InlineAppPickerEntrySurface(headline, supporting, enabled, saveFailed) { open = true }
    } else {
        SettingsNavigationItem(
            headline = headline,
            supporting = supporting,
            enabled = enabled,
            onClick = { open = true },
            modifier = Modifier.testTag("notification-select-apps"),
        )
    }
    if (open) ImmediateNotificationAppPicker(packageIds, enabled, presentation, saveFailed, onChange) { open = false }
}

@Composable
private fun InlineAppPickerEntrySurface(
    headline: String,
    supporting: String,
    enabled: Boolean,
    saveFailed: Boolean,
    onClick: () -> Unit,
) {
    ListItem(
        onClick = onClick,
        enabled = enabled,
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
        shapes = ListItemDefaults.segmentedShapes(0, 1),
        leadingContent = { Icon(Icons.Outlined.Apps, null, tint = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.testTag("notification-select-apps").semantics {
            role = Role.Button
            if (saveFailed) liveRegion = LiveRegionMode.Polite
        },
        supportingContent = {
            Text(supporting, color = if (saveFailed) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified)
        },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
    ) { Text(headline) }
}

@Composable
private fun ImmediateNotificationAppPicker(
    packageIds: Set<String>, enabled: Boolean, presentation: SettingsPresentation,
    saveFailed: Boolean,
    onChange: (Set<String>) -> Unit, onClose: () -> Unit,
) {
    val manager = LocalContext.current.applicationContext.packageManager
    var apps by remember(manager) { mutableStateOf(InstalledNotificationAppCache.current()) }
    var failed by remember(manager) { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(manager, reload) {
        try {
            apps = withContext(Dispatchers.IO) { cachedInstalledNotificationApps(manager) }
            failed = false
        } catch (failure: SecurityException) {
            Log.w("NotificationAppPicker", "无法读取已安装应用", failure)
            failed = apps == null
        }
    }
    NotificationAppPicker(
        apps = apps,
        loadFailed = failed,
        selectedPackages = packageIds,
        enabled = enabled,
        saveFailed = saveFailed,
        presentation = presentation,
        onSelectionChanged = onChange,
        onRetry = { reload++ },
        onClose = onClose,
    )
}
