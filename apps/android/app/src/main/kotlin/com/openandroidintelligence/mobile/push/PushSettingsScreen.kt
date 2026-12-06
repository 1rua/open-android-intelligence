package com.openandroidintelligence.mobile.push

import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openandroidintelligence.conversation.components.SettingsSectionCard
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
internal fun rememberPushSettings(runtime: DevicePushRuntime?): PushSettingsState = key(runtime) {
    val available = runtime?.configurationAvailable?.collectAsStateWithLifecycle()?.value == true
    var configuration by remember { mutableStateOf<PushConfiguration?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failedControl by remember { mutableStateOf<PushSettingsControl?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { if (runtime != null) configuration = readPushConfiguration(runtime) }
    val save: (PushConfiguration) -> Unit = save@{ next ->
        if (runtime == null || !runtime.configurationAvailable.value) return@save
        val current = configuration ?: return@save
        if (saving || next == current) return@save
        val control = editedControl(current, next)
        failedControl = null
        saving = true
        scope.launch {
            try {
                configuration = writePushConfiguration(runtime, current, next).getOrElse { failure ->
                    Log.w("PushSettings", "主动推送设置写入失败", failure)
                    // 可重试时显示实际保存的配置和失败提示。
                    readPushConfiguration(runtime).also { if (it != null) failedControl = control }
                }
            } finally {
                saving = false
            }
        }
    }
    PushSettingsState(configurationLoad(runtime, available, configuration), saving, save, failedControl)
}

private fun configurationLoad(
    runtime: DevicePushRuntime?,
    observedAvailable: Boolean,
    configuration: PushConfiguration?,
): PushConfigurationLoad = when {
    // 读取或保存结果可能先于关闭通知抵达页面，渲染前再检查同一状态源。
    !observedAvailable || runtime?.configurationAvailable?.value != true -> PushConfigurationLoad.Unavailable
    configuration == null -> PushConfigurationLoad.Loading
    else -> PushConfigurationLoad.Ready(configuration)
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

private suspend fun readPushConfiguration(runtime: DevicePushRuntime): PushConfiguration? = try {
    withContext(Dispatchers.IO) { runtime.snapshot().configuration }
} catch (failure: PushStateUnavailable) {
    Log.w("PushSettings", "主动推送设置读取失败", failure)
    null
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
    SettingsSectionCard(contentPadding = PaddingValues(Dimensions.SpaceMedium)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
                Text(stringResource(kind.titleRes), style = MaterialTheme.typography.titleLarge)
                if (!loading) {
                    Text(
                        text = stringResource(UiR.string.capability_app_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(Dimensions.Progress))
            }
        }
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
        ImmediateNotificationAppPickerEntry(
            notification.scope.packageIds,
            editable,
            presentation,
            saveFailed = appPickerSaveFailed,
            compactSurface = true,
        ) {
            update(notification.copy(scope = notification.scope.copy(packageIds = it)))
        }
        PushFilterEditor(UiR.string.capability_push_keywords_hint, notification.scope.keywords, editable, "push-notification",
            onChange = { update(notification.copy(scope = notification.scope.copy(keywords = it))) },
        )
        PushTargetTree(directory, notification.endpoints, editable, showTopDivider = true) { targets ->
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
        PushTargetTree(directory, sms.endpoints, editable, showTopDivider = true) { targets ->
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
    SettingsSectionCard(modifier = modifier, contentPadding = PaddingValues(Dimensions.SpaceMedium)) {
        Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact)) {
            PushSectionHeader(labelRes, tag, enabled, editable, saveFailed, onEnabledChange)
            if (enabled) {
                Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact)) { content() }
            }
        }
    }
}

@Composable
private fun PushSectionHeader(
    @StringRes labelRes: Int,
    tag: String,
    enabled: Boolean,
    editable: Boolean,
    saveFailed: Boolean,
    onEnabledChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = enabled,
                enabled = editable,
                role = Role.Switch,
                onValueChange = onEnabledChange,
            )
            .testTag("$tag-enabled"),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
            Text(stringResource(labelRes), style = MaterialTheme.typography.titleLarge)
            if (saveFailed) {
                Text(
                    text = stringResource(UiR.string.settings_audit_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        Switch(checked = enabled, onCheckedChange = null, enabled = editable)
    }
}
