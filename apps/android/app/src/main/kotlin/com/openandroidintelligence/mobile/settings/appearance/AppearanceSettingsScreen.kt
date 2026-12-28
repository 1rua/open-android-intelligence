package com.openandroidintelligence.mobile.settings.appearance

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.ui.platform.LocalDensity
import com.openandroidintelligence.design.adaptive.currentAdaptiveLayout
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrightnessAuto
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.Stable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.components.SettingsSegmentedList
import com.openandroidintelligence.conversation.components.SettingsSwitchItem
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.ThemePalette
import com.openandroidintelligence.conversation.theme.supportsDynamicColor
import com.openandroidintelligence.mobile.AppearanceSettings
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.SettingsUiState
import com.openandroidintelligence.mobile.ThemePreference
import com.openandroidintelligence.mobile.settings.SectionLabel
import com.openandroidintelligence.mobile.settings.SettingsAdaptiveSingleChoiceSelector
import com.openandroidintelligence.mobile.settings.SettingsPageColumn
import com.openandroidintelligence.mobile.settings.SettingsPageScaffold
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CancellationException

/** 设置与引导共用外观编辑器；实际状态及写入均仍由 AppearancePreferences 拥有。 */
@Composable
internal fun AppearanceSettingsScreen(
    uiState: SettingsUiState,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    onSetTheme: (ThemePreference) -> Unit,
    onSetDynamicColor: (Boolean) -> Unit,
    onSetDynamicIconColor: (Boolean) -> Unit,
    onSetPalette: (ThemePalette) -> Unit,
    onSetReduceMotion: (Boolean) -> Unit,
    onStreamingHapticFeedbackChange: (Boolean) -> Unit,
) {
    SettingsPageScaffold(title = stringResource(UiR.string.settings_title_appearance), presentation = presentation, onBack = onBack) { padding ->
        SettingsPageColumn(contentPadding = padding) {
            AppearanceEditorContent(
                settings = uiState.appearance,
                onSetTheme = onSetTheme,
                onSetDynamicColor = onSetDynamicColor,
                onSetDynamicIconColor = onSetDynamicIconColor,
                onSetPalette = onSetPalette,
                onSetReduceMotion = onSetReduceMotion,
                onStreamingHapticFeedbackChange = onStreamingHapticFeedbackChange,
            )
        }
    }
}

/** showAdvanced=false 隐藏引导原来没有的图标和动效设置。
 * allowPaletteWhileDynamic 保留引导可选色板、并由 selectPalette 关闭动态取色的行为。
 */
@Composable
internal fun AppearanceEditorContent(
    settings: AppearanceSettings,
    onSetTheme: (ThemePreference) -> Unit,
    onSetDynamicColor: (Boolean) -> Unit,
    onSetPalette: (ThemePalette) -> Unit,
    onSetDynamicIconColor: ((Boolean) -> Unit)? = null,
    onSetReduceMotion: ((Boolean) -> Unit)? = null,
    onStreamingHapticFeedbackChange: ((Boolean) -> Unit)? = null,
    showAdvanced: Boolean = true,
    allowPaletteWhileDynamic: Boolean = false,
) {
    require(
        !showAdvanced ||
            (onSetDynamicIconColor != null && onSetReduceMotion != null && onStreamingHapticFeedbackChange != null),
    )
    val feedback = remember { AppearanceFeedback() }
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceMedium)) {
        SectionLabel(stringResource(UiR.string.settings_section_theme_mode))
        ThemeSelector(
            selected = settings.theme,
        ) { theme -> feedback.save("theme") { onSetTheme(theme) } }
        if ("theme" in feedback.failures) AppearanceSaveFailure()
        SectionLabel(stringResource(UiR.string.settings_section_theme_color))
        // 引导以前只在支持动态色的设备上显示开关。设置页保留原有入口。
        if (showAdvanced || supportsDynamicColor()) {
            SettingsSegmentedList(1) {
                SettingsSwitchItem(
                    headline = stringResource(UiR.string.settings_color_dynamic),
                    supporting = if (showAdvanced) "主题色由壁纸提取；关闭后使用预设色板" else "从当前壁纸提取配色",
                    checked = settings.dynamicColor,
                    onCheckedChange = { value -> feedback.save("color") { onSetDynamicColor(value) } },
                )
            }
            if ("color" in feedback.failures) AppearanceSaveFailure()
        }
        PaletteGroup(settings, showAdvanced, allowPaletteWhileDynamic, feedback, onSetPalette)
        if (showAdvanced) {
            AppearanceExtras(
                settings, feedback, checkNotNull(onSetDynamicIconColor),
                checkNotNull(onSetReduceMotion), checkNotNull(onStreamingHapticFeedbackChange),
            )
        }
    }
}

@Stable
private class AppearanceFeedback {
    var failures by mutableStateOf(emptySet<String>())
        private set

    fun save(control: String, action: () -> Unit) {
        try {
            action()
            failures = failures - control
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            failed(control, failure)
        } catch (failure: SecurityException) {
            failed(control, failure)
        } catch (failure: IllegalArgumentException) {
            failed(control, failure)
        }
    }

    private fun failed(control: String, cause: RuntimeException) {
        android.util.Log.w("Appearance", "外观偏好保存失败 $control", cause)
        failures = failures + control
    }
}

@Composable
private fun PaletteGroup(
    settings: AppearanceSettings,
    showAdvanced: Boolean,
    allowPaletteWhileDynamic: Boolean,
    feedback: AppearanceFeedback,
    onSetPalette: (ThemePalette) -> Unit,
) {
    val surfaceColor = MaterialTheme.colorScheme.surface
    val isDark = remember(surfaceColor) { surfaceColor.luminance() < 0.5f }

    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
        if (!showAdvanced) {
            Text("色彩主题", style = MaterialTheme.typography.titleSmall)
            if (settings.dynamicColor) {
                Text("（已启用动态取色）", style = MaterialTheme.typography.bodySmall)
            }
        }
        PaletteChoices(settings, isDark, showAdvanced, allowPaletteWhileDynamic) { palette ->
            feedback.save("palette") { onSetPalette(palette) }
        }
        if ("palette" in feedback.failures) AppearanceSaveFailure()
        Text(
            text = if (settings.dynamicColor && allowPaletteWhileDynamic) {
                "已开启动态取色；选用预设色板将关闭动态取色。"
            } else if (settings.dynamicColor) {
                "已开启动态取色；关闭开关后可选预设色板。"
            } else {
                "使用预设色板；开启后将改用壁纸配色。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = Dimensions.SpaceSmall),
        )
    }
}

@Composable
private fun AppearanceExtras(
    settings: AppearanceSettings,
    feedback: AppearanceFeedback,
    onSetDynamicIconColor: (Boolean) -> Unit,
    onSetReduceMotion: (Boolean) -> Unit,
    onStreamingHapticFeedbackChange: (Boolean) -> Unit,
) {
    SectionLabel("桌面图标")
    SettingsSegmentedList(1) {
        SettingsSwitchItem(
            headline = "图标动态取色",
            supporting = "跟随桌面主题配色，需在系统桌面开启主题图标",
            checked = settings.dynamicIconColor,
            onCheckedChange = { value -> feedback.save("icon") { onSetDynamicIconColor(value) } },
        )
    }
    if ("icon" in feedback.failures) AppearanceSaveFailure()
    SectionLabel("动效与无障碍")
    SettingsSegmentedList(
        {
            SettingsSwitchItem(
                headline = "减少动画",
                supporting = "减少滑动与缩放过渡；遵循系统动效设置",
                checked = settings.reduceMotion,
                onCheckedChange = { value -> feedback.save("motion") { onSetReduceMotion(value) } },
            )
            if ("motion" in feedback.failures) AppearanceSaveFailure()
        },
        {
            SettingsSwitchItem(
                headline = stringResource(UiR.string.settings_streaming_haptic_feedback),
                supporting = stringResource(UiR.string.settings_streaming_haptic_feedback_description),
                checked = settings.streamingHapticFeedback,
                onCheckedChange = { value -> feedback.save("streamingHapticFeedback") { onStreamingHapticFeedbackChange(value) } },
            )
            if ("streamingHapticFeedback" in feedback.failures) AppearanceSaveFailure()
        },
    )
}

@Composable
private fun AppearanceSaveFailure() {
    Text(
        "外观设置未能保存，请重试。",
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun ThemeSelector(
    selected: ThemePreference,
    onSelect: (ThemePreference) -> Unit,
) {
    SettingsAdaptiveSingleChoiceSelector(
        options = ThemePreference.entries,
        selected = selected,
        labelOf = { themeLabel(it) },
        onSelect = onSelect,
        // 按主题模式显示对应图标（跟随系统、浅色太阳、深色月亮），复用标准 MD3 弹簧宽度与图标弹入回弹。
        selectionIcon = { themeSelectionIcon(it) },
        colors = ToggleButtonDefaults.colors(),
    )
}

internal fun themeSelectionIcon(option: ThemePreference) = when (option) {
    ThemePreference.SYSTEM -> Icons.Outlined.BrightnessAuto
    ThemePreference.LIGHT -> Icons.Outlined.LightMode
    ThemePreference.DARK -> Icons.Outlined.DarkMode
}

@Composable
private fun themeLabel(option: ThemePreference): String = stringResource(
    when (option) {
        ThemePreference.SYSTEM -> UiR.string.settings_theme_system
        ThemePreference.LIGHT -> UiR.string.settings_theme_light
        ThemePreference.DARK -> UiR.string.settings_theme_dark
    },
)

/** 两列时按行朗读，字体放大或空间不足时回到整行列表。 */
@Composable
private fun PaletteChoices(
    settings: AppearanceSettings,
    isDark: Boolean,
    showAdvanced: Boolean,
    allowPaletteWhileDynamic: Boolean,
    onSetPalette: (ThemePalette) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val window = currentAdaptiveLayout(maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f), maxHeight)
        val columns = if (window.windowInfo.windowSizeClass.minWidthDp > 0) 2 else 1
        val rows = ThemePalette.entries.chunked(columns)
        Column(
            modifier = Modifier.selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
        ) {
            rows.forEachIndexed { index, palettes ->
                Row(
                    modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                ) {
                    palettes.forEach { palette ->
                        PaletteOption(
                            index = index, count = rows.size, palette = palette, isDark = isDark,
                            showIconMatch = !showAdvanced,
                            selected = !settings.dynamicColor && settings.palette == palette,
                            enabled = !settings.dynamicColor || allowPaletteWhileDynamic,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            onSelect = { onSetPalette(palette) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PaletteOption(
    index: Int,
    count: Int,
    modifier: Modifier,
    palette: ThemePalette,
    isDark: Boolean,
    showIconMatch: Boolean,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    val colors = remember(palette, isDark) { if (isDark) palette.darkScheme() else palette.lightScheme() }
    SegmentedListItem(
        selected = selected,
        enabled = enabled,
        onClick = onSelect,
        modifier = modifier,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        leadingContent = {
            Row(horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
                Box(Modifier.size(Dimensions.SpaceCompact).background(colors.primary, CircleShape))
                Box(Modifier.size(Dimensions.SpaceCompact).background(colors.primaryContainer, CircleShape))
                Box(Modifier.size(Dimensions.SpaceCompact).background(colors.tertiary, CircleShape))
            }
        },
        trailingContent = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
        supportingContent = { Text(stringResource(palette.descriptionRes)) },
    ) {
        Column {
            Text(stringResource(palette.labelRes))
            if (showIconMatch && palette == ThemePalette.EMBER) {
                Text("图标同款", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
