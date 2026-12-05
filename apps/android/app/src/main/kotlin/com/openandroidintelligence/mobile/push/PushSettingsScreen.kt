package com.openandroidintelligence.mobile.push

import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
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
import com.openandroidintelligence.conversation.components.SettingsListItem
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

internal sealed interface PushConfigurationLoad {
    data object Loading : PushConfigurationLoad
    data object Unavailable : PushConfigurationLoad
    data class Ready(val configuration: PushConfiguration) : PushConfigurationLoad
}

internal data class PushSettingsState(
    val load: PushConfigurationLoad,
    val saving: Boolean,
    val save: (PushConfiguration) -> Unit,
    val failedControl: PushSettingsControl?,
)

internal enum class PushSettingsControl { NOTIFICATION_SECTION, NOTIFICATION_APPS, SMS_SECTION }

@Composable
internal fun rememberPushSettings(runtime: DevicePushRuntime?): PushSettingsState {
    var load by remember(runtime) {
        mutableStateOf<PushConfigurationLoad>(if (runtime == null) PushConfigurationLoad.Unavailable else PushConfigurationLoad.Loading)
    }
    var saving by remember(runtime) { mutableStateOf(false) }
    var failedControl by remember(runtime) { mutableStateOf<PushSettingsControl?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(runtime) { if (runtime != null) load = readPushConfiguration(runtime) }
    val save: (PushConfiguration) -> Unit = save@{ next ->
        if (runtime == null) return@save
        val current = (load as? PushConfigurationLoad.Ready)?.configuration ?: return@save
        if (saving || next == current) return@save
        val control = editedControl(current, next)
        failedControl = null
        saving = true
        scope.launch {
            try {
                load = writePushConfiguration(runtime, current, next).fold(
                    onSuccess = { PushConfigurationLoad.Ready(it) },
                    onFailure = { failure ->
                        Log.w("PushSettings", "主动推送设置写入失败", failure)
                        // 重新检查账本。仍可读取时保留实际配置，否则收起所有编辑入口。
                        readPushConfiguration(runtime).also { if (it is PushConfigurationLoad.Ready) failedControl = control }
                    },
                )
            } finally {
                saving = false
            }
        }
    }
    return PushSettingsState(load, saving, save, failedControl)
}

private fun editedControl(current: PushConfiguration, next: PushConfiguration): PushSettingsControl = when {
    next.sms != current.sms -> PushSettingsControl.SMS_SECTION
    next.notifications.scope.packageIds != current.notifications.scope.packageIds -> PushSettingsControl.NOTIFICATION_APPS
    else -> PushSettingsControl.NOTIFICATION_SECTION
}

private suspend fun writePushConfiguration(
    runtime: DevicePushRuntime,
    current: PushConfiguration,
    next: PushConfiguration,
): Result<PushConfiguration> = try {
    Result.success(withContext(Dispatchers.IO) { runtime.configure(next, current).configuration })
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IOException) {
    Result.failure(failure)
} catch (failure: IllegalStateException) {
    Result.failure(failure)
} catch (failure: IllegalArgumentException) {
    Result.failure(failure)
} catch (failure: SecurityException) {
    Result.failure(failure)
}

private suspend fun readPushConfiguration(runtime: DevicePushRuntime): PushConfigurationLoad = try {
    PushConfigurationLoad.Ready(withContext(Dispatchers.IO) { runtime.snapshot().configuration })
} catch (failure: PushStateUnavailable) {
    Log.w("PushSettings", "主动推送设置读取失败", failure)
    PushConfigurationLoad.Unavailable
}

@Composable
internal fun PushConfigurationSection(
    kind: PushKind,
    settings: PushSettingsState,
    directory: PushTargetDirectory?,
    presentation: SettingsPresentation = SettingsPresentation.SCREEN,
) {
    val loaded = settings.load as? PushConfigurationLoad.Ready
    if (loaded == null) {
        PushConfigurationStatusRow(kind, loading = settings.load == PushConfigurationLoad.Loading)
        return
    }
    when (kind) {
        PushKind.NOTIFICATION -> NotificationPushSection(
            loaded.configuration, directory, settings.saving, settings.save, presentation,
            saveFailed = settings.failedControl == PushSettingsControl.NOTIFICATION_SECTION,
            appPickerSaveFailed = settings.failedControl == PushSettingsControl.NOTIFICATION_APPS,
        )
        PushKind.SMS -> SmsPushSection(
            loaded.configuration, directory, settings.saving, settings.save,
            saveFailed = settings.failedControl == PushSettingsControl.SMS_SECTION,
        )
    }
}

@Composable
private fun PushConfigurationStatusRow(kind: PushKind, loading: Boolean) {
    SettingsSectionCard {
        SettingsListItem(
            headline = stringResource(kind.titleRes),
            supporting = if (loading) null else stringResource(UiR.string.capability_app_unavailable),
            trailing = if (loading) {
                { CircularProgressIndicator(modifier = Modifier.size(Dimensions.Progress)) }
            } else null,
        )
    }
}

private val PushKind.titleRes: Int
    get() = when (this) {
        PushKind.NOTIFICATION -> UiR.string.capability_notification_push
        PushKind.SMS -> UiR.string.capability_sms_push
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
    PushSection(PushKind.NOTIFICATION.titleRes, "push-notification", notification.enabled, editable, saveFailed, modifier,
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
    PushSection(PushKind.SMS.titleRes, "push-sms", sms.enabled, editable, saveFailed, modifier,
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
