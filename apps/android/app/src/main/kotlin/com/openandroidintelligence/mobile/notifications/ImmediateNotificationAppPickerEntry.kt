package com.openandroidintelligence.mobile.notifications

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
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
    onChange: (Set<String>) -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    SettingsNavigationItem(
        headline = stringResource(UiR.string.capability_action_select_apps),
        supporting = stringResource(UiR.string.capability_notification_select_apps, packageIds.size),
        enabled = enabled,
        onClick = { open = true },
        modifier = Modifier.testTag("notification-select-apps"),
    )
    if (open) ImmediateNotificationAppPicker(packageIds, enabled, presentation, onChange) { open = false }
}

@Composable
private fun ImmediateNotificationAppPicker(
    packageIds: Set<String>, enabled: Boolean, presentation: SettingsPresentation,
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
    val selection = packageIds.toList()
    NotificationAppPicker(
        apps = apps, loadFailed = failed, savedPackages = selection, selectedPackages = selection,
        rejection = null, onSelectionChanged = { onChange(it.toSet()) }, onRetry = { reload++ },
        onReloadSelection = { reload++ }, onCancel = onClose, onSave = null, saving = !enabled, presentation = presentation,
    )
}
