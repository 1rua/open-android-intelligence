package com.openandroidintelligence.mobile.plugins

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.ui.resources.R as UiR

/** 通用授权详情的策略控件，能力标识只用于绑定交互。 */
@Composable
internal fun CapabilityAuthorizationControls(
    pluginId: String,
    capability: String,
    readOnly: Boolean,
    policy: CapabilityPolicy,
    onPolicyChange: (CapabilityPolicy) -> Unit,
    title: String,
    modifier: Modifier = Modifier,
) {
    val identity = "$pluginId:$capability"
    Column(
        modifier = modifier.fillMaxWidth().testTag("capability-policy:$identity"),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        CapabilityPolicySwitch(title, identity, policy.enabled) { onPolicyChange(policy.copy(enabled = it)) }
        Column(Modifier.selectableGroup()) {
            CapabilityAuthorizationMode.entries.forEach { mode ->
                CapabilityPolicyMode(mode, policy.mode == mode, identity) {
                    onPolicyChange(policy.copy(mode = mode))
                }
            }
        }
        if (readOnly) {
            Text(
                stringResource(UiR.string.capability_detail_read_only_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("capability-read-only:$identity"),
            )
        }
        Text(
            stringResource(UiR.string.capability_detail_local_policy_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CapabilityPolicySwitch(title: String, identity: String, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val description = stringResource(UiR.string.capability_detail_switch_description, title)
    val status = if (enabled) UiR.string.capability_detail_policy_on else UiR.string.capability_detail_policy_off
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(stringResource(status), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(
            checked = enabled,
            onCheckedChange = onChange,
            modifier = Modifier.testTag("capability-enabled:$identity").semantics { contentDescription = description },
        )
    }
}

@Composable
private fun CapabilityPolicyMode(mode: CapabilityAuthorizationMode, selected: Boolean, identity: String, onSelect: () -> Unit) {
    val (label, description) = mode.copyResources()
    Row(
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .testTag("capability-mode:$identity:${mode.name}")
            .padding(vertical = Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(description), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun CapabilityAuthorizationMode.copyResources(): Pair<Int, Int> = when (this) {
    CapabilityAuthorizationMode.MANUAL -> UiR.string.capability_detail_mode_manual to UiR.string.capability_detail_mode_manual_desc
    CapabilityAuthorizationMode.READ_ONLY -> UiR.string.capability_detail_mode_read_only to UiR.string.capability_detail_mode_read_only_desc
    CapabilityAuthorizationMode.AUTOMATIC -> UiR.string.capability_detail_mode_automatic to UiR.string.capability_detail_mode_automatic_desc
}
