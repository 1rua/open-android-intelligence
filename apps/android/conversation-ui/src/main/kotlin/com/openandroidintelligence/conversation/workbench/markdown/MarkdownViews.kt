package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.AppTypography
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 当前引用块嵌套深度。段落/引用文本据此切换为从属色与斜体，
 * 嵌套列表也据此降低文字对比度，避免多级引用一片同色。
 */
internal val LocalMarkdownQuoteDepth = compositionLocalOf { 0 }

/**
 * 是否处于「紧凑 Markdown」上下文（思维链正文、执行过程叙述）。
 *
 * 为 true 时段落/标题/列表/代码块与块间距统一收一档：
 * - 正文走 [AppTextStyles.Thought]，颜色降为从属色；
 * - 块间距从 8dp 收到 4dp，代码块字号与内边距同步收紧。
 *
 * 普通正文（`MarkdownDocumentView` 默认调用方）不受影响。
 */
val LocalMarkdownCompact = compositionLocalOf { false }

/**
 * 完整 Markdown 文档渲染器：根据 AST 节点分发渲染至具体组件，
 * 颜色与圆角一律取自 MaterialTheme 语义角色与形状令牌。
 */
@Composable
fun MarkdownDocumentView(
    blocks: List<TimelineBlock>,
    isStreaming: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = defaultMarkdownColors()
    val compact = LocalMarkdownCompact.current
    val visibleBlocks = remember(blocks) { filterVisibleMarkdownBlocks(blocks) }
    ProvideMarkdownDetailsState {
        MarkdownBlockColumn(visibleBlocks, isStreaming, colors, pathPrefix = "b", compact = compact, modifier = modifier)
    }
}

/** 单块渲染入口：文档与引用块共用，引用块递归调用即可呈现多级嵌套。 */
@Composable
internal fun MarkdownBlockView(
    block: TimelineBlock,
    isStreaming: Boolean,
    colors: MarkdownColors,
) {
    val trace = LocalStreamingMarkdownDocument.current?.trace?.blocks?.get(block)
    CompositionLocalProvider(
        LocalMarkdownBlockSource provides trace?.source,
        LocalMarkdownLeafSource provides trace?.leaves?.lastOrNull(),
    ) {
        when (block) {
            is TimelineBlock.Heading -> MarkdownHeadingView(block, isStreaming, colors)
            is TimelineBlock.Paragraph -> MarkdownParagraphView(block, isStreaming, colors)
            is TimelineBlock.CodeBlock -> MarkdownCodeBlock(block, isStreaming = isStreaming)
            is TimelineBlock.ThematicBreak -> MarkdownThematicBreakView()
            is TimelineBlock.ThoughtBlock -> MarkdownThoughtBlockView(block, isStreaming = isStreaming)
            is TimelineBlock.ToolCallBlock -> MarkdownToolCallView(block)
            else -> MarkdownStructuredBlockView(block, isStreaming, colors)
        }
    }
}

@Composable
private fun MarkdownStructuredBlockView(block: TimelineBlock, isStreaming: Boolean, colors: MarkdownColors) {
    when (block) {
        is TimelineBlock.Blockquote -> MarkdownBlockquoteView(block, isStreaming, colors)
        is TimelineBlock.DetailsBlock -> MarkdownDetailsBlockView(block, isStreaming, colors)
        is TimelineBlock.ListBlock -> MarkdownListView(block, isStreaming, colors)
        is TimelineBlock.Table -> MarkdownTableView(block, isStreaming, colors)
        is TimelineBlock.MathBlock -> MarkdownMathBlockView(block, isStreaming = isStreaming)
        else -> error("Unhandled TimelineBlock: ${block::class.simpleName}")
    }
}

@Composable
fun MarkdownHeadingView(
    block: TimelineBlock.Heading,
    isStreaming: Boolean,
    colors: MarkdownColors,
    modifier: Modifier = Modifier,
) {
    val level = block.level.coerceIn(1, 6)
    val compact = LocalMarkdownCompact.current
    // 紧凑上下文收一档字号并取消 H1 分隔线：执行过程里的标题只是层级提示，不该抢正文。
    val type = MaterialTheme.typography
    val style = when (level + if (compact) 1 else 0) {
        1 -> type.titleLarge
        2 -> type.titleMedium
        3 -> type.titleSmall
        4 -> type.labelLarge
        else -> type.labelMedium
    }
    val color = if (level <= 2) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary
    Column(modifier = modifier.padding(top = Dimensions.SpaceTiny, bottom = Dimensions.StrokeMedium)) {
        MarkdownInlineText(
            text = block.text,
            colors = colors,
            isStreaming = isStreaming,
            modifier = Modifier.semantics { heading() },
            style = style,
            color = color,
        )
        if (level == 1 && !compact) {
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant,
                thickness = 1.dp,
                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
            )
        }
    }
}

@Composable
fun MarkdownParagraphView(
    block: TimelineBlock.Paragraph,
    isStreaming: Boolean,
    colors: MarkdownColors,
    modifier: Modifier = Modifier,
) {
    val quoteDepth = LocalMarkdownQuoteDepth.current
    val compact = LocalMarkdownCompact.current
    // 引用内的正文降一级：字号收一档、斜体 + 从属色，与级联引用条一起表达层级。
    // 紧凑上下文（思维链/过程叙述）再收一档，并统一用从属色。
    val style = when {
        compact -> AppTextStyles.Thought
        quoteDepth > 0 -> MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic)
        else -> MaterialTheme.typography.bodyLarge
    }
    val color = if (compact || quoteDepth > 0) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    MarkdownInlineText(
        text = block.text,
        colors = colors,
        isStreaming = isStreaming,
        modifier = modifier,
        style = style,
        color = color,
    )
}

@Composable
fun MarkdownBlockquoteView(
    block: TimelineBlock.Blockquote,
    isStreaming: Boolean,
    colors: MarkdownColors,
    modifier: Modifier = Modifier,
) {
    val depth = LocalMarkdownQuoteDepth.current
    // 嵌套越深，引用条越淡，避免多层引用抢正文的视觉焦点。
    val barColor = MaterialTheme.colorScheme.primary.copy(
        alpha = (0.85f - depth * 0.18f).coerceAtLeast(0.4f),
    )

    Row(
        modifier = modifier
            .padding(vertical = 2.dp)
            .height(IntrinsicSize.Min),
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(barColor),
        )
        Spacer(Modifier.width(10.dp))
        CompositionLocalProvider(
            LocalMarkdownQuoteDepth provides depth + 1,
            LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant,
        ) {
            MarkdownBlockColumn(
                blocks = block.blocks,
                isStreaming = isStreaming,
                colors = colors,
                pathPrefix = "${LocalMarkdownBlockPath.current}/q",
                compact = true,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}

/**
 * 统一列表视图：有序 / 无序 / GFM 任务 / 多级嵌套都由 [TimelineBlock.ListBlock] 驱动。
 * 每一级额外缩进 [Dimensions.ListIndent]，标记列固定宽度保证正文左缘对齐。
 */
@Composable
fun MarkdownListView(
    block: TimelineBlock.ListBlock,
    isStreaming: Boolean,
    colors: MarkdownColors,
    modifier: Modifier = Modifier,
) {
    val quoteDepth = LocalMarkdownQuoteDepth.current
    val compact = LocalMarkdownCompact.current
    val baseColor = if (compact || quoteDepth > 0) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val listLeaves = LocalStreamingMarkdownDocument.current?.trace?.blocks?.get(block)?.leaves.orEmpty()

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
        // 标记只在首行居中：多行列表项保持圆点/复选框贴首行，而不是浮在整段中间
        val baseLineHeight = if (compact) AppTextStyles.Thought.lineHeight else MaterialTheme.typography.bodyLarge.lineHeight
        val markerHeight = with(LocalDensity.current) {
            (if (baseLineHeight.isSpecified) baseLineHeight else AppTypography.bodyLarge.lineHeight).toDp()
        }

        block.items.forEachIndexed { index, item ->
            val isLast = isStreaming && index == block.items.lastIndex
            val checked = item.taskState == TaskState.CHECKED
            val itemColor = if (checked) MaterialTheme.colorScheme.onSurfaceVariant else baseColor
            val baseStyle = if (compact) AppTextStyles.Thought else MaterialTheme.typography.bodyLarge

            CompositionLocalProvider(
                LocalMarkdownLeafSource provides listLeaves.getOrNull(index),
            ) {
                Row(
                    modifier = Modifier
                        .padding(start = Dimensions.ListIndent * item.level),
                    verticalAlignment = Alignment.Top,
                ) {
                    ListItemMarker(item = item, height = markerHeight)
                    Spacer(Modifier.width(Dimensions.SpaceSmall))
                    MarkdownInlineText(
                        text = item.text,
                        colors = colors,
                        isStreaming = isLast,
                        modifier = Modifier.weight(1f, fill = false),
                        style = baseStyle.copy(
                            textDecoration = if (checked) TextDecoration.LineThrough else TextDecoration.None,
                        ),
                        color = itemColor,
                    )
                }
            }
        }
    }
}

@Composable
private fun ListItemMarker(item: MarkdownListItem, height: Dp) {
    Box(
        modifier = Modifier
            .width(Dimensions.ListMarkerWidth)
            .heightIn(min = height),
        contentAlignment = Alignment.Center,
    ) {
        when {
            item.taskState != TaskState.NONE -> {
                val checked = item.taskState == TaskState.CHECKED
                Icon(
                    imageVector = if (checked) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank,
                    contentDescription = stringResource(if (checked) UiR.string.conv_md_task_completed else UiR.string.conv_md_task_incomplete),
                    tint = if (checked) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outline
                    },
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
            }

            item.number != null -> Text(
                text = "${item.number}.",
                style = AppTextStyles.Mono.copy(fontWeight = FontWeight.SemiBold),
                color = if (item.level > 0) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.primary
                },
            )

            item.level == 0 -> Box(
                modifier = Modifier
                    .size(Dimensions.SpaceTiny)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
            )

            else -> Box(
                modifier = Modifier
                    .size(Dimensions.SpaceTiny)
                    .clip(CircleShape)
                    .border(Dimensions.StrokeHairline, MaterialTheme.colorScheme.primary, CircleShape),
            )
        }
    }
}

@Composable
fun MarkdownMathBlockView(
    block: TimelineBlock.MathBlock,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
) {
    Box(
        modifier = modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceTiny),
        contentAlignment = Alignment.Center,
    ) { MarkdownMathBlock(latex = block.latex, isStreaming = isStreaming, isComplete = block.isComplete) }
}

@Composable
fun MarkdownThematicBreakView(modifier: Modifier = Modifier) {
    val compact = LocalMarkdownCompact.current
    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        thickness = 1.dp,
        modifier = modifier.padding(
            vertical = if (compact) Dimensions.SpaceTiny else Dimensions.SpaceSmall,
        ),
    )
}
