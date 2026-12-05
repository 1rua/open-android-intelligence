package com.openandroidintelligence.mobile.settings.capabilities

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.mobile.DevicePushComposition
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.notifications.ImmediateNotificationAppPickerEntry
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.push.NotificationPushSection
import com.openandroidintelligence.mobile.push.PushConfiguration
import com.openandroidintelligence.mobile.push.PushSettingsControl
import com.openandroidintelligence.mobile.push.SmsPushSection
import com.openandroidintelligence.mobile.push.rememberPushSettings
import com.openandroidintelligence.mobile.settings.SectionLabel
import com.openandroidintelligence.notification.control.NotificationControlRegistry
import com.openandroidintelligence.notification.control.NotificationPolicyPort
import com.openandroidintelligence.notification.control.NotificationPolicyUpdate
import com.openandroidintelligence.notification.control.NotificationPolicyUpdateOutcome
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BuiltInCapabilityConfiguration(
    group: BuiltInDeviceCapability,
    presentation: SettingsPresentation,
    push: DevicePushComposition?,
) {
    when (group) {
        BuiltInDeviceCapability.NOTIFICATION -> {
            NotificationReadConfiguration(presentation)
            BuiltInPushConfiguration(group, presentation, push)
        }
        BuiltInDeviceCapability.SMS -> BuiltInPushConfiguration(group, presentation, push)
        BuiltInDeviceCapability.SCREEN, BuiltInDeviceCapability.CALL -> Unit
    }
}

/** 内建通知与声明通知读取原语的插件共用同一份读取白名单。 */
@Composable
internal fun NotificationReadConfiguration(presentation: SettingsPresentation) {
    val policy = NotificationControlRegistry.policyPort()
    val current by remember(policy) { policy.observe() }.collectAsState(initial = policy.snapshot())
    val scope = rememberCoroutineScope()
    val selected = current.packageIds.toSet()
    var saving by remember(policy) { mutableStateOf(false) }
    var saveFailed by remember(policy) { mutableStateOf(false) }
    SectionLabel(stringResource(UiR.string.capability_notification_read_scope))
    SettingsSectionCard {
        ImmediateNotificationAppPickerEntry(selected, current.installed && !saving, presentation, saveFailed) { next ->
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
    group: BuiltInDeviceCapability,
    presentation: SettingsPresentation,
    push: DevicePushComposition?,
) {
    val settings = rememberPushSettings(push?.runtime)
    val directory = push?.targetDirectory
    // 配置未加载时仍渲染入口，等读到真实配置后才允许编辑。
    val current = settings.configuration ?: PushConfiguration()
    val editingBlocked = settings.saving || settings.configuration == null
    when (group) {
        BuiltInDeviceCapability.NOTIFICATION -> NotificationPushSection(
            current, directory, editingBlocked, settings.save, presentation,
            saveFailed = settings.failedControl == PushSettingsControl.NOTIFICATION_SECTION,
            appPickerSaveFailed = settings.failedControl == PushSettingsControl.NOTIFICATION_APPS,
        )
        BuiltInDeviceCapability.SMS -> SmsPushSection(
            current, directory, editingBlocked, settings.save,
            saveFailed = settings.failedControl == PushSettingsControl.SMS_SECTION,
        )
        BuiltInDeviceCapability.SCREEN, BuiltInDeviceCapability.CALL -> Unit
    }
}
