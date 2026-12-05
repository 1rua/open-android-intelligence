package com.openandroidintelligence.mobile.push

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.SettingsPresentation

/** 在同一测试容器挂载两个生产配置组件，覆盖共享保存状态。 */
@Composable
internal fun PushSectionsTestContent(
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
        NotificationPushSection(configuration, directory, settings.saving, settings.save, presentation,
            saveFailed = settings.failedControl == PushSettingsControl.NOTIFICATION_SECTION,
            appPickerSaveFailed = settings.failedControl == PushSettingsControl.NOTIFICATION_APPS,
        )
        SmsPushSection(configuration, directory, settings.saving, settings.save,
            saveFailed = settings.failedControl == PushSettingsControl.SMS_SECTION,
        )
    }
}
