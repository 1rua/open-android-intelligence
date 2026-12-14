package com.openandroidintelligence.conversation.selection

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntSize
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.design.components.AppLoadingIndicator
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlin.math.roundToInt

@Composable
internal fun SelectionModeToggle(
    freehand: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 顶部/右侧安全区：状态栏、挖孔与横屏侧边都不能压住这个开关（规格 §7）。
    ToggleButton(
        checked = freehand,
        onCheckedChange = { onToggle() },
        modifier = modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.End))
            .padding(Dimensions.SpaceMedium)
            .heightIn(min = Dimensions.MinimumTouchTarget)
            .semantics { role = Role.Switch },
    ) {
        Text(stringResource(if (freehand) UiR.string.conv_selection_btn_rectangle else UiR.string.conv_selection_btn_freehand))
    }
}

@Composable
internal fun CapturingSelectionState(
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.padding(Dimensions.SpaceLarge),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier.padding(Dimensions.SpaceLarge),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            AppLoadingIndicator(Modifier.size(Dimensions.Progress))
            Text(stringResource(UiR.string.conv_selection_loading_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(UiR.string.conv_selection_loading_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                shapes = ButtonDefaults.shapes(),
                onClick = onCancel,
                modifier = Modifier.heightIn(min = Dimensions.MinimumTouchTarget),
            ) {
                Text(stringResource(UiR.string.common_action_cancel))
            }
        }
    }
}

@Composable
internal fun UnavailableSelectionState(
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.padding(Dimensions.SpaceLarge),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier.padding(Dimensions.SpaceLarge),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = Icons.Outlined.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(Dimensions.Progress),
            )
            Text(stringResource(UiR.string.conv_selection_unavailable_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(UiR.string.conv_selection_unavailable_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                shapes = ButtonDefaults.shapes(),
                onClick = onCancel,
                modifier = Modifier.heightIn(min = Dimensions.MinimumTouchTarget),
            ) {
                Text(stringResource(UiR.string.common_action_cancel))
            }
        }
    }
}

@Composable
internal fun SelectionControls(
    selection: SelectionBounds?,
    canvasSize: IntSize,
    validSelection: Boolean,
    freehand: Boolean,
    onSelectionChange: (SelectionBounds) -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(
                // 底部 + 左右安全区：横屏时不会贴到刘海/手势区。
                WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal,
                ),
            )
            .padding(Dimensions.SpaceMedium),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            // 小屏 / 横屏时边界滑块改为两列，减少面板高度、避免把画布挤没。
            val twoColumns = maxWidth >= Dimensions.FormWidth
            Column(
                modifier = Modifier
                    .padding(Dimensions.SpaceMedium)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                SelectionHint(freehand, selection != null)
                if (selection != null && canvasSize != IntSize.Zero) {
                    BoundaryControls(selection, canvasSize, twoColumns, onSelectionChange)
                }
                if (selection != null && !validSelection) {
                    Text(
                        text = stringResource(UiR.string.conv_selection_size_constraint, Dimensions.SpaceLarge.value.roundToInt()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                SelectionActions(validSelection, onConfirm, onCancel)
            }
        }
    }
}

@Composable
private fun SelectionHint(freehand: Boolean, selected: Boolean) {
    Icon(
        imageVector = Icons.Outlined.CropFree,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(Dimensions.Icon),
    )
    Crossfade(
        targetState = freehand,
        animationSpec = MotionSpecs.effectsFast(LocalMotionPolicy.current.isReduced),
        label = "selection-controls-title",
    ) { drawing ->
        val title = when {
            drawing -> UiR.string.conv_selection_hint_freehand_drawing
            selected -> UiR.string.conv_selection_hint_rect_adjust
            else -> UiR.string.conv_selection_hint_rect_drag
        }
        Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
    }
    val description = when {
        freehand -> UiR.string.conv_selection_desc_freehand
        selected -> UiR.string.conv_selection_desc_rect_selected
        else -> UiR.string.conv_selection_desc_rect_unselected
    }
    Text(
        text = stringResource(description),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun BoundaryControls(
    selection: SelectionBounds,
    canvasSize: IntSize,
    twoColumns: Boolean,
    onSelectionChange: (SelectionBounds) -> Unit,
) {
    val width = canvasSize.width.toFloat()
    val height = canvasSize.height.toFloat()
    val left: @Composable () -> Unit = {
        BoundarySlider(stringResource(UiR.string.conv_selection_edge_left), selection.left, width) {
            onSelectionChange(selection.copy(left = it.coerceAtMost(selection.right)))
        }
    }
    val right: @Composable () -> Unit = {
        BoundarySlider(stringResource(UiR.string.conv_selection_edge_right), selection.right, width) {
            onSelectionChange(selection.copy(right = it.coerceAtLeast(selection.left)))
        }
    }
    val top: @Composable () -> Unit = {
        BoundarySlider(stringResource(UiR.string.conv_selection_edge_top), selection.top, height) {
            onSelectionChange(selection.copy(top = it.coerceAtMost(selection.bottom)))
        }
    }
    val bottom: @Composable () -> Unit = {
        BoundarySlider(stringResource(UiR.string.conv_selection_edge_bottom), selection.bottom, height) {
            onSelectionChange(selection.copy(bottom = it.coerceAtLeast(selection.top)))
        }
    }
    if (twoColumns) {
        Row(horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceMedium)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                left()
                top()
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                right()
                bottom()
            }
        }
    } else {
        left()
        right()
        top()
        bottom()
    }
}

@Composable
private fun SelectionActions(validSelection: Boolean, onConfirm: () -> Unit, onCancel: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        OutlinedButton(
            shapes = ButtonDefaults.shapes(),
            onClick = onCancel,
            modifier = Modifier.weight(1f).heightIn(min = Dimensions.MinimumTouchTarget),
        ) {
            Text(stringResource(UiR.string.common_action_cancel))
        }
        Button(
            shapes = ButtonDefaults.shapes(),
            onClick = onConfirm,
            enabled = validSelection,
            modifier = Modifier.weight(1f).heightIn(min = Dimensions.MinimumTouchTarget),
        ) {
            Text(stringResource(UiR.string.conv_selection_action_confirm))
        }
    }
}

@Composable
private fun BoundarySlider(
    label: String,
    value: Float,
    maximum: Float,
    onValueChange: (Float) -> Unit,
) {
    val description = stringResource(UiR.string.conv_selection_slider_cd, label)
    val position = stringResource(UiR.string.conv_selection_slider_state, value.roundToInt())
    val safeMaximum = maximum.coerceAtLeast(1f)
    val slider = remember(safeMaximum) { SliderState(trackRange = 0f..safeMaximum) }
    // 拖动角柄或另一条边时同步更新滑块，选区仍是唯一坐标来源。
    slider.value = value.coerceIn(0f, safeMaximum)
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Slider(
            state = slider,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = Dimensions.MinimumTouchTarget)
                .semantics {
                    contentDescription = description
                    stateDescription = position
                },
        )
    }
}
