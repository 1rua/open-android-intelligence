package com.openandroidintelligence.mobile.push

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.settings.LARGE_FONT_FIELD_SCALE_THRESHOLD
import com.openandroidintelligence.mobile.settings.SettingsPillTextField
import com.openandroidintelligence.mobile.settings.SettingsTonalPillButton
import com.openandroidintelligence.ui.resources.R as UiR

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PushFilterEditor(
    @StringRes labelRes: Int,
    values: Set<String>,
    enabled: Boolean,
    tagPrefix: String,
    onChange: (Set<String>) -> Unit,
    ignoreCase: Boolean = true,
    canAdd: (Set<String>, String) -> Boolean = { _, _ -> true },
) {
    var draft by remember { mutableStateOf("") }
    val entry = draft.trim()
    val duplicate = values.any { it.equals(entry, ignoreCase) }
    val canSubmit = enabled && entry.isNotEmpty() && (duplicate || canAdd(values, entry))
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
        PushFilterInput(labelRes, draft, { draft = it }, enabled, canSubmit, tagPrefix) {
            if (!duplicate) onChange(values + entry)
            draft = ""
        }
        if (values.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
            ) {
                values.forEach { item ->
                    PushFilterChip(item, enabled, "$tagPrefix-chip-$item") { onChange(values - item) }
                }
            }
        }
    }
}

@Composable
private fun PushFilterInput(
    @StringRes labelRes: Int,
    draft: String,
    onDraftChange: (String) -> Unit,
    enabled: Boolean,
    canSubmit: Boolean,
    tagPrefix: String,
    onAdd: () -> Unit,
) {
    val stacked = LocalDensity.current.fontScale > LARGE_FONT_FIELD_SCALE_THRESHOLD
    val placeholder = stringResource(labelRes)
    val addButton = @Composable {
        SettingsTonalPillButton(
            label = stringResource(UiR.string.capability_action_add),
            onClick = onAdd,
            enabled = canSubmit,
            maxLines = if (stacked) Int.MAX_VALUE else 1,
            modifier = Modifier.testTag("$tagPrefix-add"),
        )
    }
    if (stacked) {
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            SettingsPillTextField(
                value = draft, onValueChange = onDraftChange, placeholder = placeholder,
                enabled = enabled, modifier = Modifier.fillMaxWidth().testTag("$tagPrefix-input"),
            )
            addButton()
        }
        return
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingsPillTextField(
            value = draft, onValueChange = onDraftChange, placeholder = placeholder,
            enabled = enabled, modifier = Modifier.weight(1f).testTag("$tagPrefix-input"),
        )
        addButton()
    }
}

@Composable
private fun PushFilterChip(value: String, enabled: Boolean, tag: String, onRemove: () -> Unit) {
    val remove = stringResource(UiR.string.capability_push_remove_filter, value)
    val colors = MaterialTheme.colorScheme
    InputChip(
        selected = false,
        onClick = onRemove,
        label = { Text(value, style = MaterialTheme.typography.labelLarge) },
        enabled = enabled,
        shape = CircleShape,
        border = InputChipDefaults.inputChipBorder(
            enabled = enabled,
            selected = false,
            borderColor = colors.outline,
            disabledBorderColor = colors.outlineVariant,
        ),
        colors = InputChipDefaults.inputChipColors(
            containerColor = colors.surfaceContainerHigh,
            labelColor = colors.onSurface,
            trailingIconColor = colors.onSurfaceVariant,
        ),
        modifier = Modifier.testTag(tag).semantics { onClick(label = remove, action = null) },
        trailingIcon = { Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(InputChipDefaults.IconSize)) },
    )
}
