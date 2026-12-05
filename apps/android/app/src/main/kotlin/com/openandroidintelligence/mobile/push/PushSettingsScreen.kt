package com.openandroidintelligence.mobile.push

import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.components.SettingsSwitchItem
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.notifications.ImmediateNotificationAppPickerEntry
import com.openandroidintelligence.mobile.sms.SmsScopeSelector
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class PushSettingsState(
    val configuration: PushConfiguration?,
    val saving: Boolean,
    val save: (PushConfiguration) -> Unit,
    val failedControl: PushSettingsControl?,
)

internal enum class PushSettingsControl { NOTIFICATION_SECTION, NOTIFICATION_APPS, SMS_SECTION }

@Composable
internal fun rememberPushSettings(runtime: DevicePushRuntime?): PushSettingsState {
    var configuration by remember(runtime) { mutableStateOf<PushConfiguration?>(null) }
    var saving by remember(runtime) { mutableStateOf(false) }
    var failedControl by remember(runtime) { mutableStateOf<PushSettingsControl?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(runtime) { configuration = runtime?.let { readPushConfiguration(it) } }
    val save: (PushConfiguration) -> Unit = save@{ next ->
        if (runtime == null) return@save
        val current = configuration ?: return@save
        if (saving || next == current) return@save
        val control = editedControl(current, next)
        failedControl = null
        saving = true
        scope.launch {
            try {
                configuration = withContext(Dispatchers.IO) { runtime.configure(next, current).configuration }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IOException) {
                logPushWriteFailure(failure)
                failedControl = control
            } catch (failure: IllegalStateException) {
                logPushWriteFailure(failure)
                failedControl = control
                configuration = readPushConfiguration(runtime)
            } catch (failure: IllegalArgumentException) {
                logPushWriteFailure(failure)
                failedControl = control
            } finally {
                saving = false
            }
        }
    }
    return PushSettingsState(configuration, saving, save, failedControl)
}

private fun editedControl(current: PushConfiguration, next: PushConfiguration): PushSettingsControl = when {
    next.sms != current.sms -> PushSettingsControl.SMS_SECTION
    next.notifications.scope.packageIds != current.notifications.scope.packageIds -> PushSettingsControl.NOTIFICATION_APPS
    else -> PushSettingsControl.NOTIFICATION_SECTION
}

private fun logPushWriteFailure(failure: Exception) {
    Log.w("PushSettings", "主动推送设置写入失败", failure)
}

private suspend fun readPushConfiguration(runtime: DevicePushRuntime): PushConfiguration? = try {
    withContext(Dispatchers.IO) { runtime.snapshot().configuration }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IllegalStateException) {
    Log.w("PushSettings", "主动推送设置读取失败", failure)
    null
}

@Composable
internal fun NotificationPushSection(
    config: PushConfiguration,
    directory: PushTargetDirectory?,
    saving: Boolean,
    onConfigurationChange: (PushConfiguration) -> Unit,
    presentation: SettingsPresentation = SettingsPresentation.SCREEN,
    modifier: Modifier = Modifier,
    saveFailed: Boolean = false,
    appPickerSaveFailed: Boolean = false,
) {
    val notification = config.notifications
    val editable = !saving
    fun update(next: NotificationPushSettings) = onConfigurationChange(config.copy(notifications = next))
    PushSection(UiR.string.capability_notification_push, "push-notification", notification.enabled, editable, saveFailed, modifier,
        onEnabledChange = { update(notification.copy(enabled = it)) },
    ) {
        ImmediateNotificationAppPickerEntry(notification.scope.packageIds, editable, presentation, saveFailed = appPickerSaveFailed) {
            update(notification.copy(scope = notification.scope.copy(packageIds = it)))
        }
        PushFilterEditor(UiR.string.capability_push_keywords, notification.scope.keywords, editable, "push-notification",
            onChange = { update(notification.copy(scope = notification.scope.copy(keywords = it))) },
        )
        PushTargetTree(directory, notification.endpoints, editable) { targets ->
            if (targets.size <= MAX_PUSH_ENDPOINTS) update(notification.copy(endpoints = targets))
        }
    }
}

@Composable
internal fun SmsPushSection(
    config: PushConfiguration,
    directory: PushTargetDirectory?,
    saving: Boolean,
    onConfigurationChange: (PushConfiguration) -> Unit,
    modifier: Modifier = Modifier,
    saveFailed: Boolean = false,
) {
    val sms = config.sms
    val editable = !saving
    fun update(next: SmsPushSettings) = onConfigurationChange(config.copy(sms = next))
    PushSection(UiR.string.capability_sms_push, "push-sms", sms.enabled, editable, saveFailed, modifier,
        onEnabledChange = { update(sms.copy(enabled = it)) },
    ) {
        SmsScopeSelector(sms.scope, editable) { update(sms.copy(scope = it)) }
        PushTargetTree(directory, sms.endpoints, editable) { targets ->
            if (targets.size <= MAX_PUSH_ENDPOINTS) update(sms.copy(endpoints = targets))
        }
    }
}

@Composable
private fun PushSection(
    @StringRes labelRes: Int,
    tag: String,
    enabled: Boolean,
    editable: Boolean,
    saveFailed: Boolean,
    modifier: Modifier,
    onEnabledChange: (Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    SettingsSectionCard(modifier) {
        SettingsSwitchItem(
            headline = stringResource(labelRes),
            checked = enabled,
            enabled = editable,
            supporting = if (saveFailed) stringResource(UiR.string.settings_audit_failed) else null,
            onCheckedChange = onEnabledChange,
            modifier = Modifier.testTag("$tag-enabled"),
        )
        if (enabled) {
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) { content() }
        }
    }
}
