package com.openandroidintelligence.mobile.settings.capabilities

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.notifications.ImmediateNotificationAppPickerEntry
import com.openandroidintelligence.mobile.settings.SettingsCardDivider
import com.openandroidintelligence.mobile.phone.ObservableNotificationSelection
import com.openandroidintelligence.mobile.phone.NotificationPolicyUpdate
import com.openandroidintelligence.mobile.phone.NotificationPolicyUpdateOutcome
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 通知卡片 1 内联的读取范围区，用轻分割线与模式说明区隔，避免卡片套娃。 */
@Composable
internal fun NotificationReadScopeInlineSection(presentation: SettingsPresentation, policy: ObservableNotificationSelection) {
    SettingsCardDivider()
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        Text(
            text = stringResource(UiR.string.capability_notification_read_scope),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        NotificationReadScopeEntry(presentation, policy)
    }
}

@Composable
private fun NotificationReadScopeEntry(presentation: SettingsPresentation, policy: ObservableNotificationSelection) {
    val current by remember(policy) { policy.observe() }.collectAsState(initial = policy.snapshot())
    val scope = rememberCoroutineScope()
    val selected = current.packageIds.toSet()
    var saving by remember(policy) { mutableStateOf(false) }
    var saveFailed by remember(policy) { mutableStateOf(false) }
    ImmediateNotificationAppPickerEntry(selected, current.installed && !saving, presentation, saveFailed, true) { next ->
        if (saving) return@ImmediateNotificationAppPickerEntry
        val added = next - selected
        val removed = selected - next
        saving = true
        saveFailed = false
        scope.launch {
            try {
                saveFailed = withContext(Dispatchers.IO) { !policy.savePackageChanges(added, removed) }
            } finally {
                saving = false
            }
        }
    }
}

private fun ObservableNotificationSelection.savePackageChanges(added: Set<String>, removed: Set<String>): Boolean {
    // 权限同步和其他白名单操作可推进版本。每次重试只重放本次选择产生的增删。
    try {
        repeat(3) {
            val current = snapshot()
            if (!current.installed) return false
            val persisted = current.packageIds.toSet()
            val next = (persisted - removed) + added
            if (next == persisted) return true
            val request = NotificationPolicyUpdate(current.revision, packageIds = next.sorted())
            when (val result = update(request)) {
                is NotificationPolicyUpdateOutcome.Accepted -> return true
                is NotificationPolicyUpdateOutcome.Rejected -> if (result.reason != "REVISION_STALE") return false
            }
        }
    } catch (failure: IOException) {
        Log.w("DeviceCapabilitySettings", "通知范围写入失败（${failure.javaClass.simpleName}）")
    } catch (failure: SecurityException) {
        Log.w("DeviceCapabilitySettings", "通知范围写入失败（${failure.javaClass.simpleName}）")
    }
    return false
}
