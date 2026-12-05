package com.openandroidintelligence.conversation.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

/** 抽屉和设置共用的切换入口；按压层与圆角卡片同宽。 */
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
    SwitcherRowCard(containerColor, modifier, Modifier.clickable(enabled = canExpand, role = Role.Button, onClick = onToggleExpand)) {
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
    Surface(shape = RoundedCornerShape(AppRadius.Card), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Dimensions.SpaceSmall),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
            content = content,
        )
    }
}

/** 选项共享选中底色和卡片样式，由调用方提供按钮或单选语义。 */
@Composable
fun SwitcherOptionCard(selected: Boolean, interaction: Modifier, content: @Composable RowScope.() -> Unit) {
    SwitcherRowCard(
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        modifier = Modifier.fillMaxWidth(),
        interaction = interaction,
        content = content,
    )
}

@Composable
private fun SwitcherRowCard(
    color: Color,
    modifier: Modifier,
    interaction: Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val shape = RoundedCornerShape(AppRadius.Card)
    // 卡片先裁切，再绘制按压反馈，内边距只作用于内容。
    Surface(shape = shape, color = color, modifier = modifier.clip(shape).then(interaction)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            content = content,
        )
    }
}
