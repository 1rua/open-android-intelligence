package com.openandroidintelligence.mobile.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonColors
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.design.adaptive.currentAdaptiveLayout
import com.openandroidintelligence.mobile.SettingsPresentation

/** 侧栏宿主已处理系统栏，避免二次填充。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsPageScaffold(
    title: String,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    closeSemantics: Boolean = false,
    backDescription: String = "返回",
    content: @Composable (PaddingValues) -> Unit,
) {
    // 列表项使用官方 surface，间隙露出这一层背景。
    val color = MaterialTheme.colorScheme.surfaceContainerLow
    Scaffold(
        modifier = modifier.fillMaxSize().imePadding(),
        containerColor = color,
        contentWindowInsets = if (presentation == SettingsPresentation.SIDEBAR) WindowInsets(0, 0, 0, 0) else WindowInsets.systemBars,
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    // 抽屉打开时优先聚焦返回按钮，避免自动选中表单输入框并滚动到光标。
                    val focus = if (presentation == SettingsPresentation.SIDEBAR) {
                        Modifier.focusProperties { canFocus = true }
                    } else Modifier
                    IconButton(onClick = onBack, modifier = focus, shapes = IconButtonDefaults.shapes()) {
                        if (closeSemantics) Icon(Icons.Default.Close, "关闭设置")
                        else Icon(Icons.AutoMirrored.Filled.ArrowBack, backDescription)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = color),
                windowInsets = if (presentation == SettingsPresentation.SIDEBAR) WindowInsets(0, 0, 0, 0) else TopAppBarDefaults.windowInsets,
            )
        },
        content = content,
    )
}

@Composable
internal fun SettingsPageColumn(
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val layoutDirection = LocalLayoutDirection.current
    val startPadding = contentPadding.calculateStartPadding(layoutDirection)
    val endPadding = contentPadding.calculateEndPadding(layoutDirection)
    val topPadding = contentPadding.calculateTopPadding()
    val bottomPadding = contentPadding.calculateBottomPadding()
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(start = startPadding, top = topPadding, end = endPadding)
            .consumeWindowInsets(contentPadding)
            .verticalScroll(scrollState),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = Dimensions.ReadingWidth)
                .fillMaxWidth()
                .padding(
                    start = Dimensions.SpaceMedium,
                    top = Dimensions.SpaceSmall,
                    end = Dimensions.SpaceMedium,
                    bottom = Dimensions.SpaceSmall + bottomPadding,
                ),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceMedium),
            content = content,
        )
    }
}

/** 按面板实际内容宽度排布单选项，长标签和大字在空间不足时切换为分组列表。 */
@Composable
internal fun <T> SettingsAdaptiveSingleChoiceSelector(
    options: List<T>,
    selected: T,
    labelOf: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    itemModifier: (T) -> Modifier = { Modifier },
    selectionIcon: ((T) -> ImageVector)? = null,
    colors: ToggleButtonColors = if (selectionIcon == null) {
        ToggleButtonDefaults.colors()
    } else {
        ToggleButtonDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    },
) {
    val labels = options.map { labelOf(it) }
    val required = segmentedRowWidth(labels, selectionIcon != null)
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // 系统栏、卡片与折叠铰链的边距已由父级扣除。无界插槽才需采用官方建议的面板宽度。
        val available = if (constraints.hasBoundedWidth) maxWidth else currentAdaptiveLayout().directive.defaultPanePreferredWidth
        if (available < required) {
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                options.forEachIndexed { index, option ->
                    SegmentedListItem(
                        selected = selected == option,
                        onClick = { onSelect(option) },
                        modifier = itemModifier(option),
                        enabled = enabled,
                        shapes = ListItemDefaults.segmentedShapes(index, options.size),
                        leadingContent = { RadioButton(selected = selected == option, onClick = null, enabled = enabled) },
                    ) { Text(labels[index]) }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                options.forEachIndexed { index, option ->
                    val active = selected == option
                    val weight = if (selectionIcon == null) 1f else choiceWeight(active, available, options.size)
                    ConnectedChoice(
                        labels[index], index, options.lastIndex, active, enabled, selectionIcon?.invoke(option),
                        colors, itemModifier(option).weight(weight), onSelect = { onSelect(option) },
                    )
                }
            }
        }
    }
}

/** 选中项为图标让出宽度。只在同一行内分配剩余空间，按钮组总尺寸保持不变。 */
@Composable
private fun choiceWeight(active: Boolean, available: Dp, count: Int): Float {
    val height = ToggleButtonDefaults.size.height
    val icon = ButtonDefaults.iconSizeFor(height) + ButtonDefaults.iconSpacingFor(height)
    val gaps = ButtonGroupDefaults.ConnectedSpaceBetween * (count - 1)
    val textSlot = (available - gaps - icon) / count
    val target = if (active) 1f + icon / textSlot else 1f
    val reduced = LocalMotionPolicy.current.isReduced
    return animateFloatAsState(target, MotionSpecs.spatialFast(reduced), label = "selected-option-width")
        .value.coerceAtLeast(0.1f)
}

/** 首、中、末形状与按压回弹由官方连接式按钮处理。 */
@Composable
private fun ConnectedChoice(
    label: String, index: Int, last: Int, active: Boolean, enabled: Boolean, icon: ImageVector?,
    colors: ToggleButtonColors, modifier: Modifier, onSelect: () -> Unit,
) {
    val shapes = when (index) {
        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
        last -> ButtonGroupDefaults.connectedTrailingButtonShapes()
        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
    }
    ToggleButton(
        checked = active,
        onCheckedChange = { onSelect() },
        modifier = modifier.heightIn(min = Dimensions.MinimumTouchTarget).semantics {
            role = Role.RadioButton
            selected = active
        },
        enabled = enabled,
        shapes = shapes,
        colors = colors,
        contentPadding = if (icon == null) ToggleButtonDefaults.contentPaddingFor(ToggleButtonDefaults.size, hasStartIcon = active)
            else PaddingValues(horizontal = Dimensions.SpaceSmall),
        icon = if (icon == null && active) { { Icon(Icons.Default.Check, contentDescription = null) } } else null,
    ) {
        if (icon != null) ChoiceIcon(icon, active)
        Text(label)
    }
}

/** 图标与所在分段同步以 MD3 弹簧回弹进出，避免切换瞬间挤压长标签。 */
@Composable
private fun ChoiceIcon(icon: ImageVector, active: Boolean) {
    val reduced = LocalMotionPolicy.current.isReduced
    val height = ToggleButtonDefaults.size.height
    val spring = MotionSpecs.spatialFast<Float>(reduced)
    AnimatedVisibility(
        visible = active,
        enter = expandHorizontally(MotionSpecs.spatialFast(reduced)) +
            scaleIn(spring, initialScale = 0.6f) +
            fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
        exit = shrinkHorizontally(MotionSpecs.spatialFast(reduced)) +
            scaleOut(spring, targetScale = 0.6f) +
            fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
    ) {
        Icon(icon, null, Modifier.padding(end = ButtonDefaults.iconSpacingFor(height)).size(ButtonDefaults.iconSizeFor(height)))
    }
}

/** 预留选中图标和官方间隙，避免大字或长标签挤出面板。 */
@Composable
private fun segmentedRowWidth(labels: List<String>, flexible: Boolean): Dp {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val size = ToggleButtonDefaults.size
    val padding = ToggleButtonDefaults.contentPaddingFor(size, hasStartIcon = true)
    val edges = padding.calculateStartPadding(direction) + padding.calculateEndPadding(direction)
    val measure = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge
    val textWidth = labels.maxOfOrNull { measure.measure(it, style, softWrap = false).size.width } ?: 0
    val label = with(density) { textWidth.toDp() }
    val icon = ButtonDefaults.iconSizeFor(size.height) + ButtonDefaults.iconSpacingFor(size.height)
    val gaps = ButtonGroupDefaults.ConnectedSpaceBetween * (labels.size - 1).coerceAtLeast(0)
    // 选中项借用行内空间，图标只占一份。等宽组则要为每个位置都预留图标。
    if (flexible) {
        val slot = maxOf(label, Dimensions.MinimumTouchTarget) + Dimensions.SpaceSmall * 2
        return slot * labels.size + icon + gaps
    }
    return maxOf(label + edges + icon, Dimensions.MinimumTouchTarget) * labels.size + gaps
}

@Composable
internal fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = Dimensions.SpaceMedium, top = Dimensions.SpaceSmall),
    )
}
