package com.openandroidintelligence.conversation.workbench

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced

/** 抽屉会话行的错峰淡入与微幅上浮修饰符。 */
@Composable
internal fun rememberDrawerRowEntranceModifier(
    entranceIndex: Int,
    entranceVisible: Boolean,
    enterRiseDp: Float,
): Modifier {
    val reduced = LocalMotionPolicy.current.isReduced
    val entranceSpec = MotionSpecs.staggerEnter<Float>(entranceIndex, reduced)
    val alpha by animateFloatAsState(
        targetValue = if (entranceVisible) 1f else 0f,
        animationSpec = entranceSpec,
        label = "drawer-row-alpha",
    )
    val rise by animateFloatAsState(
        targetValue = if (entranceVisible || reduced) 0f else enterRiseDp,
        animationSpec = entranceSpec,
        label = "drawer-row-rise",
    )
    val risePx = with(LocalDensity.current) { rise.dp.toPx() }
    return Modifier.graphicsLayer {
        this.alpha = alpha
        translationY = risePx
    }
}

/** 根据选中状态生成抽屉会话行的容器与文案配色。 */
@Composable
internal fun conversationRowColors(selected: Boolean): ListItemColors = ListItemDefaults.colors(
    containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
    headlineColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
    supportingColor = if (selected) {
        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.78f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    },
    leadingIconColor = if (selected) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    },
)

@Composable
internal fun ConversationBrowserRowHeadline(title: String, selected: Boolean) {
    Text(
        text = title,
        style = MaterialTheme.typography.bodyLarge,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun ConversationBrowserRowSupporting(details: List<String>) {
    Text(
        text = details.joinToString(" · "),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun ConversationBrowserRowDragIcon() {
    Icon(
        imageVector = Icons.Default.DragHandle,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(Dimensions.SmallIcon),
    )
}
