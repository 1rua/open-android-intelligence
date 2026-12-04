package com.openandroidintelligence.mobile.settings.capabilities

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.notifications.ImmediateNotificationAppPickerEntry
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.push.NotificationPushSection
import com.openandroidintelligence.mobile.push.SmsPushSection
import com.openandroidintelligence.mobile.push.rememberPushSettings
import com.openandroidintelligence.mobile.settings.SectionLabel
import com.openandroidintelligence.notification.control.NotificationControlRegistry
import com.openandroidintelligence.notification.control.NotificationPolicyUpdate
import com.openandroidintelligence.notification.control.NotificationPolicyUpdateOutcome
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BuiltInCapabilityConfiguration(group: BuiltInDeviceCapability, presentation: SettingsPresentation) {
    when (group) {
        BuiltInDeviceCapability.NOTIFICATION -> {
            NotificationReadConfiguration(presentation)
            BuiltInPushConfiguration(group, presentation)
        }
        BuiltInDeviceCapability.SMS -> BuiltInPushConfiguration(group, presentation)
        BuiltInDeviceCapability.SCREEN, BuiltInDeviceCapability.CALL -> Unit
    }
}

/** 内建通知与声明通知读取原语的插件共用同一份读取白名单。 */
@Composable
internal fun NotificationReadConfiguration(presentation: SettingsPresentation) {
    val policy = NotificationControlRegistry.policyPort()
    val current by remember(policy) { policy.observe() }.collectAsState(initial = policy.snapshot())
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    SectionLabel(stringResource(UiR.string.capability_notification_read_scope))
    SettingsSectionCard {
        ImmediateNotificationAppPickerEntry(current.packageIds.toSet(), current.installed && !saving, presentation) { next ->
            if (saving) return@ImmediateNotificationAppPickerEntry
            saving = true
            scope.launch {
                try {
                    val update = NotificationPolicyUpdate(current.revision, packageIds = next.sorted())
                    val outcome = withContext(Dispatchers.IO) { policy.update(update) }
                    if (outcome is NotificationPolicyUpdateOutcome.Rejected) Log.w("DeviceCapabilitySettings", "通知范围写入失败 ${outcome.reason}")
                } finally {
                    saving = false
                }
            }
        }
    }
}

@Composable
private fun BuiltInPushConfiguration(group: BuiltInDeviceCapability, presentation: SettingsPresentation) {
    val app = LocalContext.current.applicationContext as? OpenAndroidIntelligenceApplication
    val push = app?.devicePush ?: return
    val runtime = push.runtime ?: return
    val settings = rememberPushSettings(runtime)
    val current = settings.configuration ?: return
    when (group) {
        BuiltInDeviceCapability.NOTIFICATION -> NotificationPushSection(current, push.targetDirectory, settings.saving, settings.save, presentation)
        BuiltInDeviceCapability.SMS -> SmsPushSection(current, push.targetDirectory, settings.saving, settings.save)
        BuiltInDeviceCapability.SCREEN, BuiltInDeviceCapability.CALL -> Unit
    }
}
