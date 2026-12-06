package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.settings.SettingsStatusPill
import com.openandroidintelligence.mobile.settings.isCompactSettingsSelector
import com.openandroidintelligence.ui.resources.R as UiR

private val StackedModeOptionShape = RoundedCornerShape(AppRadius.Card)

/**
 * 能力授权模式区：多模式能力在足够宽度下渲染紧凑分段胶囊按钮，窄屏或大字下自动降级为
 * 纵向全宽单选胶囊避免截断；仅支持只读的能力静态展示模式与说明，不显示假下拉箭头。
 */
@Composable
internal fun CapabilityAuthorizationModeCard(
    group: BuiltInDeviceCapability,
    policy: CapabilityPolicy,
    enabled: Boolean,
    presentation: SettingsPresentation = SettingsPresentation.SCREEN,
    onPolicyChange: (CapabilityPolicy) -> Unit,
) {
    if (group.modes.size <= 1) {
        ReadOnlyCapabilityModeSummary(group, policy.mode)
        return
    }
    val stacked = isCompactSettingsSelector(presentation = presentation)
    Column(
        modifier = Modifier.fillMaxWidth().testTag("capability-mode-card:${group.routeKey}"),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        if (stacked) {
            StackedModeSelector(group, policy, enabled, onPolicyChange)
        } else {
            MultiModeSegmentedRow(group, policy, enabled, onPolicyChange)
        }
        Text(
            text = stringResource(policy.mode.descriptionRes()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("capability-mode-desc:${group.routeKey}"),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MultiModeSegmentedRow(
    group: BuiltInDeviceCapability,
    policy: CapabilityPolicy,
    enabled: Boolean,
    onPolicyChange: (CapabilityPolicy) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val buttonColors = SegmentedButtonDefaults.colors(
        activeContainerColor = colors.secondaryContainer,
        activeContentColor = colors.onSecondaryContainer,
        activeBorderColor = colors.outline,
        inactiveContainerColor = Color.Transparent,
        inactiveContentColor = colors.onSurface,
        inactiveBorderColor = colors.outline,
        disabledActiveContainerColor = colors.secondaryContainer.copy(alpha = 0.5f),
        disabledActiveContentColor = colors.onSecondaryContainer.copy(alpha = 0.6f),
        disabledActiveBorderColor = colors.outlineVariant,
        disabledInactiveContainerColor = Color.Transparent,
        disabledInactiveContentColor = colors.onSurfaceVariant,
        disabledInactiveBorderColor = colors.outlineVariant,
    )
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier.fillMaxWidth().testTag("capability-mode-options:${group.routeKey}"),
    ) {
        group.modes.forEachIndexed { index, mode ->
            val selected = policy.mode == mode
            SegmentedButton(
                selected = selected,
                onClick = { if (!selected) onPolicyChange(policy.copy(mode = mode)) },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index, group.modes.size),
                colors = buttonColors,
                modifier = Modifier.testTag("capability-mode:${group.routeKey}:${mode.name}"),
                label = {
                    Text(
                        text = stringResource(mode.labelRes()),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

@Composable
private fun StackedModeSelector(
    group: BuiltInDeviceCapability,
    policy: CapabilityPolicy,
    enabled: Boolean,
    onPolicyChange: (CapabilityPolicy) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().selectableGroup().testTag("capability-mode-options:${group.routeKey}"),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        group.modes.forEach { mode ->
            StackedModeOptionRow(
                label = stringResource(mode.labelRes()),
                selected = policy.mode == mode,
                enabled = enabled,
                testTag = "capability-mode:${group.routeKey}:${mode.name}",
                onClick = { if (policy.mode != mode) onPolicyChange(policy.copy(mode = mode)) },
            )
        }
    }
}

private data class StackedModeColors(val container: Color, val content: Color, val border: Color)

@Composable
private fun stackedModeColors(selected: Boolean, enabled: Boolean): StackedModeColors {
    val colors = MaterialTheme.colorScheme
    if (selected) {
        return if (enabled) {
            StackedModeColors(colors.secondaryContainer, colors.onSecondaryContainer, colors.outline)
        } else {
            StackedModeColors(
                colors.secondaryContainer.copy(alpha = 0.5f),
                colors.onSecondaryContainer.copy(alpha = 0.6f),
                colors.outlineVariant,
            )
        }
    }
    return if (enabled) {
        StackedModeColors(Color.Transparent, colors.onSurface, colors.outline)
    } else {
        StackedModeColors(Color.Transparent, colors.onSurfaceVariant, colors.outlineVariant)
    }
}

@Composable
private fun StackedModeOptionRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    val colors = stackedModeColors(selected, enabled)
    Surface(
        shape = StackedModeOptionShape,
        color = colors.container,
        border = BorderStroke(Dimensions.StrokeHairline, colors.border),
        modifier = Modifier
            .fillMaxWidth()
            .clip(StackedModeOptionShape)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .testTag(testTag),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = Dimensions.MinimumTouchTarget)
                .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceSmall),
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = colors.content,
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = colors.content,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ReadOnlyCapabilityModeSummary(
    group: BuiltInDeviceCapability,
    mode: CapabilityAuthorizationMode,
) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("capability-mode-card:${group.routeKey}"),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingsStatusPill(
            text = stringResource(mode.labelRes()),
            modifier = Modifier.testTag("capability-mode:${group.routeKey}:${mode.name}"),
        )
        Text(
            text = stringResource(mode.descriptionRes()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).testTag("capability-mode-desc:${group.routeKey}"),
        )
    }
}

private fun CapabilityAuthorizationMode.labelRes(): Int = when (this) {
    CapabilityAuthorizationMode.READ_ONLY -> UiR.string.capability_mode_read_only
    CapabilityAuthorizationMode.MANUAL -> UiR.string.capability_mode_manual
    CapabilityAuthorizationMode.AUTOMATIC -> UiR.string.capability_mode_automatic
}

private fun CapabilityAuthorizationMode.descriptionRes(): Int = when (this) {
    CapabilityAuthorizationMode.READ_ONLY -> UiR.string.capability_mode_read_only_desc
    CapabilityAuthorizationMode.MANUAL -> UiR.string.capability_mode_manual_desc
    CapabilityAuthorizationMode.AUTOMATIC -> UiR.string.capability_mode_automatic_desc
}
