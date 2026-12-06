package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.settings.SettingsStatusPill
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 能力授权模式区：多模式能力渲染紧凑分段胶囊按钮配单行说明；
 * 仅支持只读的能力静态展示模式与说明，不显示假下拉箭头。
 */
@Composable
internal fun CapabilityAuthorizationModeCard(
    group: BuiltInDeviceCapability,
    policy: CapabilityPolicy,
    enabled: Boolean,
    onPolicyChange: (CapabilityPolicy) -> Unit,
) {
    if (group.modes.size <= 1) {
        ReadOnlyCapabilityModeSummary(group, policy.mode)
        return
    }
    Column(
        modifier = Modifier.fillMaxWidth().testTag("capability-mode-card:${group.routeKey}"),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        MultiModeSegmentedRow(group, policy, enabled, onPolicyChange)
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
