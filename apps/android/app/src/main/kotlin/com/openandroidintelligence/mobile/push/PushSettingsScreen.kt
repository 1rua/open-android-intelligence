package com.openandroidintelligence.mobile.push

import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PushSettingsScreen(
    runtime: DevicePushRuntime,
    directory: PushTargetDirectory?,
    modifier: Modifier = Modifier,
    presentation: SettingsPresentation = SettingsPresentation.SCREEN,
) {
    val settings = rememberPushSettings(runtime)
    val configuration = settings.configuration ?: return
    Column(
        modifier.fillMaxWidth().widthIn(max = Dimensions.ReadingWidth).verticalScroll(rememberScrollState())
            .padding(horizontal = Dimensions.ScreenHorizontal, vertical = Dimensions.SpaceSmall),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        NotificationPushSection(configuration, directory, settings.saving, settings.save, presentation)
        SmsPushSection(configuration, directory, settings.saving, settings.save)
    }
}

internal data class PushSettingsState(
    val configuration: PushConfiguration?,
    val saving: Boolean,
    val save: (PushConfiguration) -> Unit,
)

@Composable
internal fun rememberPushSettings(runtime: DevicePushRuntime): PushSettingsState {
    var configuration by remember(runtime) { mutableStateOf<PushConfiguration?>(null) }
    var saving by remember(runtime) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(runtime) { configuration = readPushConfiguration(runtime) }
    val save: (PushConfiguration) -> Unit = save@{ next ->
        val current = configuration ?: return@save
        if (saving || next == current) return@save
        saving = true
        scope.launch {
            try {
                configuration = withContext(Dispatchers.IO) { runtime.configure(next, current).configuration }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IllegalStateException) {
                Log.w("PushSettings", "主动推送设置写入失败", failure)
                configuration = readPushConfiguration(runtime)
            } catch (failure: IllegalArgumentException) {
                Log.w("PushSettings", "主动推送设置超出存储容量", failure)
            } finally {
                saving = false
            }
        }
    }
    return PushSettingsState(configuration, saving, save)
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
) {
    val notification = config.notifications
    val editable = !saving
    fun update(next: NotificationPushSettings) = onConfigurationChange(config.copy(notifications = next))
    PushSection(UiR.string.capability_notification_push, "push-notification", notification.enabled, editable, modifier,
        onEnabledChange = { update(notification.copy(enabled = it)) },
    ) {
        ImmediateNotificationAppPickerEntry(notification.scope.packageIds, editable, presentation) {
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
) {
    val sms = config.sms
    val editable = !saving
    fun update(next: SmsPushSettings) = onConfigurationChange(config.copy(sms = next))
    PushSection(UiR.string.capability_sms_push, "push-sms", sms.enabled, editable, modifier,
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
    modifier: Modifier,
    onEnabledChange: (Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    SettingsSectionCard(modifier) {
        SettingsSwitchItem(
            headline = stringResource(labelRes),
            checked = enabled,
            enabled = editable,
            onCheckedChange = onEnabledChange,
            modifier = Modifier.testTag("$tag-enabled"),
        )
        if (enabled) {
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) { content() }
        }
    }
}
