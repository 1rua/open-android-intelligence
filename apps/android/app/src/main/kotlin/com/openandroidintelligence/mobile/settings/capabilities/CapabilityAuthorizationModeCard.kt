package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import com.openandroidintelligence.mobile.settings.SettingsAdaptiveSingleChoiceSelector
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 授权模式适配所在面板宽度。仅有只读模式时静态展示说明。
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
        SettingsAdaptiveSingleChoiceSelector(
            options = group.modes,
            selected = policy.mode,
            enabled = enabled,
            labelOf = { stringResource(it.labelRes()) },
            selectionIcon = { it.selectionIcon() },
            onSelect = { mode -> if (mode != policy.mode) onPolicyChange(policy.copy(mode = mode)) },
            modifier = Modifier.testTag("capability-mode-options:${group.routeKey}"),
            itemModifier = { mode -> Modifier.testTag("capability-mode:${group.routeKey}:${mode.name}") },
        )
        Text(
            text = stringResource(policy.mode.descriptionRes()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("capability-mode-desc:${group.routeKey}"),
        )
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
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
        ) {
            Text(
                text = stringResource(mode.labelRes()),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceTiny)
                    .testTag("capability-mode:${group.routeKey}:${mode.name}"),
            )
        }
        Text(
            text = stringResource(mode.descriptionRes()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).testTag("capability-mode-desc:${group.routeKey}"),
        )
    }
}

private fun CapabilityAuthorizationMode.selectionIcon() = when (this) {
    CapabilityAuthorizationMode.READ_ONLY -> Icons.Outlined.Visibility
    CapabilityAuthorizationMode.MANUAL -> Icons.Outlined.TouchApp
    CapabilityAuthorizationMode.AUTOMATIC -> Icons.Outlined.AutoAwesome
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
