package com.openandroidintelligence.conversation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import com.openandroidintelligence.conversation.theme.Dimensions

private val LocalSegmentShapes = staticCompositionLocalOf<ListItemShapes?> { null }

private val SettingsSectionCardDefaultPadding = PaddingValues(
    horizontal = Dimensions.SpaceMedium,
    vertical = Dimensions.SpaceSmall,
)

/** 设置条目的语义色调，决定前置图标容器与图标取哪个 M3 角色。 */
enum class SettingsTone {
    /** 普通条目：中性容器 + onSurfaceVariant 图标。 */
    NEUTRAL,

    /** 强调条目：primaryContainer 容器 + onPrimaryContainer 图标。 */
    PRIMARY,

    /** 危险条目：errorContainer 容器 + onErrorContainer 图标。 */
    DANGER,
}

/** 动态条目由官方形状工厂按实际索引和总数决定首尾圆角。 */
@Composable
fun SettingsSegmentedList(
    count: Int,
    modifier: Modifier = Modifier,
    item: @Composable (Int) -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        repeat(count) { index ->
            val shapes = ListItemDefaults.segmentedShapes(index, count)
            CompositionLocalProvider(LocalSegmentShapes provides shapes) { item(index) }
        }
    }
}

/** 固定行也通过同一分组布局呈现，避免在页面重复维护总数和索引。 */
@Composable
fun SettingsSegmentedList(vararg rows: @Composable () -> Unit) {
    SettingsSegmentedList(rows.size) { index -> rows[index]() }
}

/** 卡片承载表单、提示和自定义布局，成组列表独立使用 [SettingsSegmentedList]。 */
@Composable
fun SettingsSectionCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    contentPadding: PaddingValues = SettingsSectionCardDefaultPadding,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(modifier = Modifier.padding(contentPadding), content = content)
    }
}

/**
 * 卡片标题，用于多张分组卡之间的层级区分。
 *
 * 规格 §5.3：分组标题用 `labelMedium` + `onSurfaceVariant`，不再用主色抢
 * 条目本身的强调层级；行尾仍保留一个可选的 trailing 槽位。
 */
@Composable
fun SettingsCardHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        ProvideTextStyle(MaterialTheme.typography.labelMedium) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                Text(title, modifier = Modifier.weight(1f, fill = false))
            }
        }
        trailing?.invoke()
    }
}

/** 省略 selected 为普通动作，显式传入 true/false 则公开单选项状态。 */
@Composable
fun SettingsListItem(
    headline: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    icon: ImageVector? = null,
    tone: SettingsTone = SettingsTone.NEUTRAL,
    selected: Boolean? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val row = modifier.fillMaxWidth().heightIn(min = Dimensions.MinimumTouchTarget)
    val label: @Composable () -> Unit = { Text(headline) }
    val detail: (@Composable () -> Unit)? = supporting?.let { { Text(it) } }
    val leading: (@Composable () -> Unit)? = icon?.let { { SettingsIconBadge(it, tone = tone, enabled = enabled) } }
    val shapes = LocalSegmentShapes.current
    if (shapes == null) {
        StandardSettingsItem(row, enabled, selected, onClick, leading, trailing, detail, label)
    } else {
        SegmentedSettingsItem(row, shapes, enabled, selected, onClick, leading, trailing, detail, label)
    }
}

@Composable
private fun StandardSettingsItem(
    modifier: Modifier,
    enabled: Boolean,
    selected: Boolean?,
    onClick: (() -> Unit)?,
    leading: (@Composable () -> Unit)?,
    trailing: (@Composable () -> Unit)?,
    detail: (@Composable () -> Unit)?,
    label: @Composable () -> Unit,
) {
    when {
        onClick == null -> ListItem(
            modifier = modifier, enabled = enabled, leadingContent = leading,
            trailingContent = trailing, supportingContent = detail, content = label,
        )
        selected != null -> ListItem(
            selected = selected, onClick = onClick, modifier = modifier, enabled = enabled,
            leadingContent = leading, trailingContent = trailing, supportingContent = detail, content = label,
        )
        else -> ListItem(
            onClick = onClick, modifier = modifier.semantics { role = Role.Button }, enabled = enabled,
            leadingContent = leading, trailingContent = trailing, supportingContent = detail, content = label,
        )
    }
}

@Composable
private fun SegmentedSettingsItem(
    modifier: Modifier,
    shapes: ListItemShapes,
    enabled: Boolean,
    selected: Boolean?,
    onClick: (() -> Unit)?,
    leading: (@Composable () -> Unit)?,
    trailing: (@Composable () -> Unit)?,
    detail: (@Composable () -> Unit)?,
    label: @Composable () -> Unit,
) {
    when {
        onClick == null -> SegmentedListItem(
            shapes = shapes, modifier = modifier, enabled = enabled, leadingContent = leading,
            trailingContent = trailing, supportingContent = detail, content = label,
        )
        selected != null -> SegmentedListItem(
            selected = selected, onClick = onClick, shapes = shapes, modifier = modifier, enabled = enabled,
            leadingContent = leading, trailingContent = trailing, supportingContent = detail, content = label,
        )
        else -> SegmentedListItem(
            onClick = onClick, shapes = shapes, modifier = modifier.semantics { role = Role.Button }, enabled = enabled,
            leadingContent = leading, trailingContent = trailing, supportingContent = detail, content = label,
        )
    }
}

/** 整行持有唯一的切换操作，开关只读并共享官方按压交互源。 */
@Composable
fun SettingsSwitchItem(
    headline: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    icon: ImageVector? = null,
    tone: SettingsTone = SettingsTone.NEUTRAL,
    enabled: Boolean = true,
) {
    val source = remember { MutableInteractionSource() }
    val row = modifier.fillMaxWidth().heightIn(min = Dimensions.MinimumTouchTarget).semantics { role = Role.Switch }
    val detail: (@Composable () -> Unit)? = supporting?.let { message ->
        { Text(message, color = if (tone == SettingsTone.DANGER) MaterialTheme.colorScheme.error else Color.Unspecified) }
    }
    val leading: (@Composable () -> Unit)? = icon?.let { { SettingsIconBadge(it, tone = tone, enabled = enabled) } }
    val trailing: @Composable () -> Unit = {
        // 行已经提供波纹和焦点环，只读拇指只接收按压形变，避免两层波纹重叠。
        CompositionLocalProvider(LocalRippleConfiguration provides null) {
            Switch(checked = checked, onCheckedChange = null, enabled = enabled, interactionSource = source)
        }
    }
    val shapes = LocalSegmentShapes.current
    if (shapes == null) {
        ListItem(
            checked = checked, onCheckedChange = onCheckedChange, modifier = row, enabled = enabled,
            interactionSource = source, leadingContent = leading, trailingContent = trailing, supportingContent = detail,
        ) { Text(headline) }
    } else {
        SegmentedListItem(
            checked = checked, onCheckedChange = onCheckedChange, shapes = shapes, modifier = row, enabled = enabled,
            interactionSource = source, leadingContent = leading, trailingContent = trailing, supportingContent = detail,
        ) { Text(headline) }
    }
}

/** 跳转型条目：行尾固定 chevron 箭头。 */
@Composable
fun SettingsNavigationItem(
    headline: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    icon: ImageVector? = null,
    tone: SettingsTone = SettingsTone.NEUTRAL,
    enabled: Boolean = true,
    selected: Boolean? = null,
) {
    SettingsListItem(
        headline = headline,
        modifier = modifier.semantics { role = Role.Button },
        selected = selected,
        supporting = supporting,
        icon = icon,
        tone = tone,
        enabled = enabled,
        onClick = onClick,
        trailing = {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
        },
    )
}

/**
 * 前置图标容器：32dp 圆形底衬 + 18dp 图标，颜色取自 M3 容器角色。
 * 遵循现代开源项目（如 rikka-hub）与 Material 3 精致紧凑规范。
 * 图标置于底衬中心，形成层级分明的视觉符号。
 */
@Composable
fun SettingsIconBadge(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tone: SettingsTone = SettingsTone.NEUTRAL,
    size: Dp = Dimensions.LeadingIconContainer,
    enabled: Boolean = true,
) {
    val (container, content) = when (tone) {
        SettingsTone.NEUTRAL -> MaterialTheme.colorScheme.surfaceContainerHighest to
            MaterialTheme.colorScheme.onSurfaceVariant
        SettingsTone.PRIMARY -> MaterialTheme.colorScheme.primaryContainer to
            MaterialTheme.colorScheme.onPrimaryContainer
        SettingsTone.DANGER -> MaterialTheme.colorScheme.errorContainer to
            MaterialTheme.colorScheme.onErrorContainer
    }
    Box(
        modifier = modifier
            .size(size)
            .then(if (enabled) Modifier else Modifier.alpha(0.38f))
            .background(color = container, shape = CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = content,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
    }
}
