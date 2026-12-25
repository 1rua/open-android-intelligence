package com.openandroidintelligence.conversation.composer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

/** 只切换本次发送方式；不支持引导时仅展示排队并说明原因，始终由发送键提交当前草稿。 */
@Composable
internal fun BusyDeliveryChoice(
    selectedMode: MessageDeliveryMode,
    onSelect: (MessageDeliveryMode) -> Unit,
    canSteer: Boolean = true,
    steerBlockedByAttachments: Boolean = false,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceTiny),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        if (canSteer) {
            BusyDeliveryModeSelector(selectedMode, onSelect)
            Text(
                text = stringResource(UiR.string.conv_composer_mode_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            BusyQueueOnlyNotice(
                onSelectQueue = { onSelect(MessageDeliveryMode.QUEUE) },
                steerBlockedByAttachments = steerBlockedByAttachments,
            )
        }
    }
}

@Composable
private fun BusyDeliveryModeSelector(
    selectedMode: MessageDeliveryMode,
    onSelect: (MessageDeliveryMode) -> Unit,
) {
    ButtonGroup(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        overflowIndicator = { ButtonGroupDefaults.OverflowIndicator(it) },
    ) {
        for (mode in listOf(MessageDeliveryMode.QUEUE, MessageDeliveryMode.STEER)) {
            customItem(
                buttonGroupContent = {
                    DeliveryModeChip(mode, selectedMode == mode, { onSelect(mode) }, Modifier.weight(1f))
                },
                menuContent = { menu ->
                    DropdownMenuItem(
                        text = { Text(deliveryModeDescription(mode)) },
                        modifier = Modifier.semantics {
                            role = Role.RadioButton
                            selected = selectedMode == mode
                        },
                        onClick = {
                            menu.dismiss()
                            onSelect(mode)
                        },
                    )
                },
            )
        }
    }
}

@Composable
private fun BusyQueueOnlyNotice(
    onSelectQueue: () -> Unit,
    steerBlockedByAttachments: Boolean,
) {
    // 单项排队仍保留 RadioButton 语义，包一层 selectableGroup 供 TalkBack 正确播报单选组。
    Box(modifier = Modifier.selectableGroup()) {
        DeliveryModeChip(
            mode = MessageDeliveryMode.QUEUE,
            active = true,
            onClick = onSelectQueue,
            modifier = Modifier,
        )
    }
    Text(
        text = stringResource(
            if (steerBlockedByAttachments) UiR.string.conv_composer_queue_only_attachments_hint
            else UiR.string.conv_composer_queue_only_hint,
        ),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun DeliveryModeChip(mode: MessageDeliveryMode, active: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val queue = mode == MessageDeliveryMode.QUEUE
    val description = deliveryModeDescription(mode)
    val icon = when {
        active -> Icons.Default.Check
        queue -> Icons.Default.Schedule
        else -> Icons.AutoMirrored.Filled.Send
    }
    FilterChip(
        selected = active,
        onClick = onClick,
        modifier = modifier.heightIn(min = Dimensions.MinimumTouchTarget).semantics {
            contentDescription = description
            role = Role.RadioButton
        },
        shapes = FilterChipDefaults.shapes(),
        label = { Text(stringResource(if (queue) UiR.string.conv_composer_queue_label else UiR.string.conv_composer_steer_label)) },
        leadingIcon = { Icon(icon, null, Modifier.size(FilterChipDefaults.IconSize)) },
    )
}

@Composable
private fun deliveryModeDescription(mode: MessageDeliveryMode): String = stringResource(
    if (mode == MessageDeliveryMode.QUEUE) UiR.string.conv_composer_queue_cd else UiR.string.conv_composer_steer_cd,
)
