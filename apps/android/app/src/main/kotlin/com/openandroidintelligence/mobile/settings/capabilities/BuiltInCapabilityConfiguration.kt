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
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.DevicePushComposition
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.notifications.ImmediateNotificationAppPickerEntry
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.push.PushConfigurationSection
import com.openandroidintelligence.mobile.push.PushKind
import com.openandroidintelligence.mobile.push.rememberPushSettings
import com.openandroidintelligence.mobile.settings.SectionLabel
import com.openandroidintelligence.mobile.settings.SettingsCardDivider
import com.openandroidintelligence.notification.control.NotificationControlRegistry
import com.openandroidintelligence.notification.control.NotificationPolicyPort
import com.openandroidintelligence.notification.control.NotificationPolicyUpdate
import com.openandroidintelligence.notification.control.NotificationPolicyUpdateOutcome
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 内置能力卡片 2（主动推送）：仅短信与通知详情页展示独立的主动推送卡片。 */
@Composable
internal fun BuiltInCapabilityConfiguration(
    group: BuiltInDeviceCapability,
    presentation: SettingsPresentation,
    push: DevicePushComposition?,
) {
    when (group) {
        BuiltInDeviceCapability.NOTIFICATION -> BuiltInPushConfiguration(PushKind.NOTIFICATION, presentation, push)
        BuiltInDeviceCapability.SMS -> BuiltInPushConfiguration(PushKind.SMS, presentation, push)
        BuiltInDeviceCapability.SCREEN, BuiltInDeviceCapability.CALL -> Unit
    }
}

/** 通知卡片 1 内联的读取范围区，用轻分割线与模式说明区隔，避免卡片套娃。 */
@Composable
internal fun NotificationReadScopeInlineSection(presentation: SettingsPresentation) {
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
        NotificationReadScopeEntry(presentation, compactSurface = true)
    }
}

/** 内建通知与声明通知读取原语的插件共用同一份读取白名单。 */
@Composable
internal fun NotificationReadConfiguration(presentation: SettingsPresentation) {
    SectionLabel(stringResource(UiR.string.capability_notification_read_scope))
    SettingsSectionCard {
        NotificationReadScopeEntry(presentation, compactSurface = false)
    }
}

@Composable
private fun NotificationReadScopeEntry(presentation: SettingsPresentation, compactSurface: Boolean) {
    val policy = NotificationControlRegistry.policyPort()
    val current by remember(policy) { policy.observe() }.collectAsState(initial = policy.snapshot())
    val scope = rememberCoroutineScope()
    val selected = current.packageIds.toSet()
    var saving by remember(policy) { mutableStateOf(false) }
    var saveFailed by remember(policy) { mutableStateOf(false) }
    ImmediateNotificationAppPickerEntry(selected, current.installed && !saving, presentation, saveFailed, compactSurface) { next ->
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

private fun NotificationPolicyPort.savePackageChanges(added: Set<String>, removed: Set<String>): Boolean {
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

@Composable
private fun BuiltInPushConfiguration(
    kind: PushKind,
    presentation: SettingsPresentation,
    push: DevicePushComposition?,
) {
    val settings = rememberPushSettings(push?.runtime)
    PushConfigurationSection(kind, settings, push?.targetDirectory, presentation)
}
