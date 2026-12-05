package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.conversation.components.SwitcherMenuCard
import com.openandroidintelligence.conversation.components.SwitcherOptionCard
import com.openandroidintelligence.conversation.components.SwitcherTriggerCard
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
internal fun CapabilityAuthorizationModeCard(
    group: BuiltInDeviceCapability,
    policy: CapabilityPolicy,
    enabled: Boolean,
    onPolicyChange: (CapabilityPolicy) -> Unit,
) {
    var expanded by rememberSaveable(group) { mutableStateOf(false) }
    val routeKey = group.routeKey
    Column(Modifier.fillMaxWidth()) {
        SwitcherTriggerCard(
            label = stringResource(policy.mode.labelRes()),
            expanded = expanded,
            onToggleExpand = { expanded = !expanded },
            modifier = Modifier.fillMaxWidth().testTag("capability-mode-card:$routeKey"),
        )
        ExpandableRegion(expanded, modifier = Modifier.fillMaxWidth()) {
            CapabilityAuthorizationModeMenu(group, policy, enabled, onPolicyChange)
        }
    }
}

@Composable
private fun CapabilityAuthorizationModeMenu(
    group: BuiltInDeviceCapability,
    policy: CapabilityPolicy,
    enabled: Boolean,
    onPolicyChange: (CapabilityPolicy) -> Unit,
) {
    SwitcherMenuCard(
        Modifier.fillMaxWidth()
            .padding(top = Dimensions.SpaceSmall)
            .selectableGroup()
            .testTag("capability-mode-options:${group.routeKey}"),
    ) {
        group.modes.forEach { mode ->
            CapabilityAuthorizationModeOption(
                mode = mode,
                selected = policy.mode == mode,
                enabled = enabled,
                testTag = "capability-mode:${group.routeKey}:${mode.name}",
            ) {
                onPolicyChange(policy.copy(mode = mode))
            }
        }
    }
}

@Composable
private fun CapabilityAuthorizationModeOption(
    mode: CapabilityAuthorizationMode,
    selected: Boolean,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    SwitcherOptionCard(
        selected = selected,
        interaction = Modifier.selectable(selected, enabled, Role.RadioButton, onClick).testTag(testTag),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(mode.labelRes()),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    selected -> colors.onSecondaryContainer
                    enabled -> colors.onSurface
                    else -> colors.onSurfaceVariant
                },
            )
            Text(
                text = stringResource(mode.descriptionRes()),
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
            )
        }
        if (selected) {
            Icon(Icons.Default.Check, contentDescription = null, tint = colors.primary, modifier = Modifier.size(Dimensions.SmallIcon))
        }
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
