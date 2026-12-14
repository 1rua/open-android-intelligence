package com.openandroidintelligence.conversation.components

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

/** 后端切换按钮在单选项和离线时保留标签与禁用语义。 */
@Composable
fun SwitcherTriggerCard(
    label: String,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    modifier: Modifier = Modifier,
    canExpand: Boolean = true,
    emphasized: Boolean = true,
    containerColor: Color = if (expanded) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
    labelColor: Color = if (expanded) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
    leading: (@Composable () -> Unit)? = null,
    chevron: @Composable () -> Unit = { SwitcherChevron(expanded, labelColor) },
) {
    FilledTonalButton(
        onClick = onToggleExpand,
        enabled = canExpand,
        modifier = modifier.heightIn(min = Dimensions.MinimumTouchTarget),
        shapes = ButtonDefaults.shapes(),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = containerColor,
            disabledContainerColor = containerColor,
        ),
        contentPadding = PaddingValues(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            leading?.invoke()
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (emphasized) FontWeight.Medium else FontWeight.Normal,
                color = labelColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (canExpand) chevron()
        }
    }
}

/** 两处共用展开箭头，调用方可按菜单位置决定旋转方向。 */
@Composable
internal fun SwitcherChevron(
    expanded: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
    rotation: Float = rememberExpandChevronRotation(expanded),
) {
    Icon(
        imageVector = Icons.Default.ExpandMore,
        contentDescription = stringResource(if (expanded) UiR.string.drawer_collapse_cd else UiR.string.drawer_expand_cd),
        tint = tint,
        modifier = modifier.size(Dimensions.SmallIcon).graphicsLayer { rotationZ = rotation },
    )
}

/** 切换列表的圆角底板和选项间距。 */
@Composable
fun SwitcherMenuCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Dimensions.SpaceSmall),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
            content = content,
        )
    }
}
