package com.openandroidintelligence.conversation.assistant

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** 展开态高度下界：低于它输入坞与一条消息无法同时可见（规格 §5.5）。 */
private val ExpandedMinHeight = 240.dp

/** 内容层里消息区的期望高度下限：至少让一行对话可读。 */
private val ContentMinHeight = Dimensions.MinimumTouchTarget

/**
 * 展开态助理栏与停靠球共用的唯一视觉身份。
 *
 * [expanded] 由调用方受控。表面始终留在组合中：只有边界、圆角、位置与内容强调在形变，
 * 从不通过 `if (expanded)` 重建子树。内容层永远挂载，因此展开/收起的动画期间不需要
 * 重新测量富文本——形变时它按**展开目标尺寸**布局，再用 `graphicsLayer` 缩放到当前
 * 表面尺寸。
 *
 * @param footer 固定输入坞（不参与滚动，展开态独占 IME inset）。
 * @param overlay 浮层槽位（例如命令菜单）：绝对定位在输入坞上方，不挤压消息区。
 * @param content 可滚动内容（消息区），由调用方承载懒列表。
 */
@Composable
fun AssistantSurface(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onClose: () -> Unit,
    onStartSelection: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = stringResource(UiR.string.conv_assistant_title),
    subtitle: String = stringResource(UiR.string.conv_assistant_subtitle),
    footer: @Composable ColumnScope.() -> Unit = {},
    overlay: @Composable BoxScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit = {},
) {
    var dockOnLeft by rememberSaveable { mutableStateOf(false) }
    var headerHeight by remember { mutableFloatStateOf(0f) }
    var footerHeight by remember { mutableFloatStateOf(0f) }
    // 输入法边距由展开的输入坞独占，避免键盘出现时先缩小面板再位移。
    BoxWithConstraints(
        modifier = modifier
            .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))
            .fillMaxSize(),
    ) {
        val density = LocalDensity.current
        val bounds = with(density) { DockBounds(maxWidth.toPx(), maxHeight.toPx(), geometryMetrics()) }
        val padding = with(density) { (ContentMinHeight + Dimensions.SpaceSmall * 3).toPx() }
        val panel = assistantGeometry(
            true, bounds.width, bounds.height, dockOnLeft, bounds.metrics, headerHeight + footerHeight + padding,
        )
        val target = if (expanded) panel else assistantGeometry(false, bounds.width, bounds.height, dockOnLeft, bounds.metrics)
        AssistantFrame(
            expanded, target, panel,
            Modifier.assistantDock(expanded, target, bounds, onExpandedChange, { dockOnLeft = it }, onClose),
        ) {
            AssistantContents(
                expanded = expanded,
                footerHeight = with(density) { footerHeight.toDp() },
                onFooterMeasured = { footerHeight = it.toFloat() },
                header = {
                    AssistantHeader(
                        title, subtitle, onStartSelection, { onExpandedChange(false) }, onClose,
                        onSizeChanged = { headerHeight = it.toFloat() },
                    )
                },
                content = content,
                footer = footer,
                overlay = overlay,
            )
        }
    }
}

private fun Density.geometryMetrics() = AssistantGeometryMetrics(
    ballSizePx = Dimensions.DockedBall.toPx(),
    dockMarginPx = Dimensions.SpaceSmall.toPx(),
    expandedMarginPx = Dimensions.SpaceMedium.toPx(),
    maxExpandedWidthPx = Dimensions.ReadingWidth.toPx(),
    minimumExpandedHeightPx = ExpandedMinHeight.toPx(),
    preferredExpandedHeightPx = ExpandedMinHeight.toPx(),
)

@Composable
private fun AssistantFrame(
    expanded: Boolean,
    target: AssistantGeometry,
    panel: AssistantGeometry,
    modifier: Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    val density = LocalDensity.current
    val corner by animateDpAsState(
        if (expanded) AppRadius.Bubble else Dimensions.DockedBall / 2,
        MotionSpecs.morph(reduced), label = "assistant-corner-radius",
    )
    val container by animateColorAsState(
        if (expanded) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        MotionSpecs.effectsDefault(reduced), label = "assistant-container-color",
    )
    val width by animateFloatAsState(target.width, MotionSpecs.morph(reduced), label = "assistant-width")
    val height by animateFloatAsState(target.height, MotionSpecs.morph(reduced), label = "assistant-height")
    val contentAlpha by animateFloatAsState(
        if (expanded) 1f else 0f, MotionSpecs.fade(reduced), label = "assistant-content-alpha",
    )
    Surface(
        color = container,
        shape = RoundedCornerShape(corner),
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
        modifier = with(density) { modifier.size(width.toDp(), height.toDp()) },
    ) {
        Box(Modifier.fillMaxSize()) {
            AssistantBall(expanded)
            // 始终按展开尺寸测量，收起时阻断子控件的指针与无障碍焦点。
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .requiredSize(with(density) { panel.width.toDp() }, with(density) { panel.height.toDp() })
                    .graphicsLayer {
                        scaleX = if (panel.width > 0f) width / panel.width else 1f
                        scaleY = if (panel.height > 0f) height / panel.height else 1f
                        alpha = contentAlpha
                    }
                    .then(if (expanded) Modifier else Modifier.blockChildPointers().clearAndSetSemantics {}),
                content = content,
            )
        }
    }
}

@Composable
private fun AssistantBall(expanded: Boolean) {
    val ballAlpha by animateFloatAsState(
        if (expanded) 0f else 1f, MotionSpecs.fade(LocalMotionPolicy.current.isReduced), label = "assistant-ball-alpha",
    )
    val ballPrimaryColor = MaterialTheme.colorScheme.primary
    val ballAccentColor = MaterialTheme.colorScheme.tertiary
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .alpha(ballAlpha)
            .then(if (expanded) Modifier.clearAndSetSemantics {} else Modifier),
    ) {
        if (ballAlpha <= 0.01f) return@Canvas
        val strokeWidth = Dimensions.StrokeStitch.toPx()
        val diameter = (minOf(size.width, size.height) - Dimensions.SpaceSmall.toPx())
            .coerceAtLeast(strokeWidth * 4f)
        val topLeft = Offset(
            x = (size.width - diameter) / 2f,
            y = (size.height - diameter) / 2f,
        )
        drawArc(
            color = ballPrimaryColor,
            startAngle = 28f,
            sweepAngle = 296f,
            useCenter = false,
            topLeft = topLeft,
            size = Size(diameter, diameter),
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
        )
        drawCircle(
            color = ballAccentColor,
            radius = strokeWidth,
            center = Offset(
                x = topLeft.x + diameter * 0.78f,
                y = topLeft.y + diameter * 0.22f,
            ),
        )
    }
}

@Composable
private fun BoxScope.AssistantContents(
    expanded: Boolean,
    footerHeight: Dp,
    onFooterMeasured: (Int) -> Unit,
    header: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
    footer: @Composable ColumnScope.() -> Unit,
    overlay: @Composable BoxScope.() -> Unit,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    val detailAlpha by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = if (expanded) MotionSpecs.staggerEnter(1, reduced) else MotionSpecs.fade(reduced),
        label = "assistant-detail-alpha",
    )
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceSmall),
    ) {
        header()
        Spacer(Modifier.height(Dimensions.SpaceSmall))
        Column(Modifier.fillMaxWidth().weight(1f).graphicsLayer { alpha = detailAlpha }, content = content)
        Spacer(Modifier.height(footerHeight))
    }

    // 输入坞独立于消息滚动，浮层锚定在它上方。
    val keyboard = if (expanded) Modifier.imePadding() else Modifier
    Column(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .wrapContentHeight(align = Alignment.Bottom, unbounded = true)
            .then(keyboard)
            .onSizeChanged { onFooterMeasured(it.height) }
            .graphicsLayer { alpha = detailAlpha }
            .padding(horizontal = Dimensions.SpaceMedium)
            .padding(bottom = Dimensions.SpaceSmall),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = footer,
    )
    Box(Modifier.fillMaxSize().padding(bottom = footerHeight + Dimensions.SpaceSmall).then(keyboard), content = overlay)
}

@Composable
private fun AssistantTitle(title: String, subtitle: String, modifier: Modifier) {
    Column(modifier) {
        // 标题只给一行：浮窗里放不下长会话标题，换行会把「圈选/收起/关闭」挤成三行头。
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AssistantHeader(
    title: String,
    subtitle: String,
    onStartSelection: () -> Unit,
    onCollapse: () -> Unit,
    onClose: () -> Unit,
    onSizeChanged: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Dimensions.MinimumTouchTarget)
            .onSizeChanged { onSizeChanged(it.height) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AssistantTitle(title, subtitle, Modifier.weight(1f))
        TextButton(
            onClick = onStartSelection,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.heightIn(min = Dimensions.MinimumTouchTarget),
        ) {
            Icon(
                imageVector = Icons.Outlined.CropFree,
                contentDescription = null,
            )
            Spacer(modifier = Modifier.size(Dimensions.SpaceTiny))
            Text(stringResource(UiR.string.conv_assistant_action_select))
        }
        IconButton(
            onClick = onCollapse, shapes = IconButtonDefaults.shapes(),
            modifier = Modifier.size(Dimensions.MinimumTouchTarget),
        ) {
            Icon(
                imageVector = Icons.Outlined.KeyboardArrowDown,
                contentDescription = stringResource(UiR.string.conv_assistant_action_collapse),
            )
        }
        IconButton(
            onClick = onClose, shapes = IconButtonDefaults.shapes(),
            modifier = Modifier.size(Dimensions.MinimumTouchTarget),
        ) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(UiR.string.conv_assistant_action_dismiss),
            )
        }
    }
}

/**
 * 收起态的内容层指针门控（第二道防线）。
 *
 * 第一道防线是表面自己在 **Initial pass** 消费按下与移动（父到子顺序），
 * 实测把这一道去掉后，`AssistantSurfaceInteractionTest` 的触摸用例立即变红。
 * 这一层是冗余的兜底：即使将来有人改了表面手势的消费顺序，内容层也收不到指针。
 * 另外 Compose 的 `graphicsLayer` 缩放会把命中区域映射到当前视觉尺寸，
 * 所以内容层实际可点范围本身也只剩球那么大 —— 两者叠加，点球不会拉起屏幕采集。
 */
private fun Modifier.blockChildPointers(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }
}
