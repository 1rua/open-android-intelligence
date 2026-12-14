package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.Dimensions

/**
 * 计算表格各列的统一规范宽度。
 * 遍历表头和所有行，基于文本长度与视觉预估，并限制在 [minWidth] 与 [maxWidth] 之间，
 * 确保同一列在表头和所有数据行中保持严格等宽对齐。
 */
internal fun calculateTableColumnWidths(
    headers: List<String>,
    rows: List<List<String>>,
    minWidth: Dp,
    maxWidth: Dp,
    density: Density,
): List<Dp> {
    if (headers.isEmpty()) return emptyList()

    return headers.indices.map { colIdx ->
        val headerText = headers.getOrElse(colIdx) { "" }
        val cellTexts = rows.map { it.getOrElse(colIdx) { "" } }
        val allTextsInCol = listOf(headerText) + cellTexts

        // 估算该列单行所需字符宽度：汉字/表情约按 2 字符计算，字母数字符号约按 1 字符计算
        val maxCharLength = allTextsInCol.maxOfOrNull { text ->
            var length = 0.0
            for (ch in text) {
                length += if (ch.code > 127) 1.8 else 1.0
            }
            length
        } ?: 0.0

        // 估算字符宽度时跟随系统缩放，宽表格整体横向滚动。
        val estimatedWidth = Dimensions.SpaceMedium + (maxCharLength * 8.5 * density.fontScale).dp
        estimatedWidth.coerceIn(minWidth, maxWidth)
    }
}

@Composable
fun MarkdownTableView(
    block: TimelineBlock.Table,
    isStreaming: Boolean,
    colors: MarkdownColors,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val widths = remember(block.headers, block.rows, density) {
        calculateTableColumnWidths(block.headers, block.rows, 84.dp, 280.dp, density)
    }
    val sources = LocalStreamingMarkdownDocument.current?.trace?.blocks?.get(block)?.leaves.orEmpty()
    val rowStarts = remember(block.headers.size, block.rows) {
        var offset = block.headers.size
        block.rows.map { cells -> offset.also { offset += cells.size } }
    }
    OutlinedCard(
        modifier = modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceTiny),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Column(Modifier.width(IntrinsicSize.Max)) {
                TableLine(block, colors, widths, block.headers, sources, sourceStart = 0, row = -1, streaming = false)
                block.rows.forEachIndexed { index, cells ->
                    HorizontalDivider()
                    TableLine(
                        block, colors, widths, cells, sources, rowStarts[index], index,
                        streaming = isStreaming && index == block.rows.lastIndex,
                    )
                }
            }
        }
    }
}

@Composable
private fun TableLine(
    table: TimelineBlock.Table,
    colors: MarkdownColors,
    widths: List<Dp>,
    cells: List<String>,
    sources: List<MarkdownSourceText>,
    sourceStart: Int,
    row: Int,
    streaming: Boolean,
) {
    val scheme = MaterialTheme.colorScheme
    val background = when {
        row < 0 -> scheme.surfaceContainerHigh
        row % 2 == 0 -> scheme.surfaceContainerLowest
        else -> scheme.surfaceContainerLow
    }
    Row(Modifier.fillMaxWidth().background(background).height(IntrinsicSize.Min)) {
        table.headers.indices.forEach { column ->
            val source = sources.getOrNull(sourceStart + column)?.takeIf { column < cells.size }
            CompositionLocalProvider(LocalMarkdownLeafSource provides source) {
                TableCell(
                    text = cells.getOrElse(column) { "" },
                    colors = colors,
                    alignment = table.alignments.getOrElse(column) { TableAlignment.LEFT },
                    width = widths[column],
                    header = row < 0,
                    streaming = streaming && column == table.headers.lastIndex,
                )
            }
            if (column < table.headers.lastIndex) VerticalDivider()
        }
    }
}

@Composable
private fun TableCell(
    text: String, colors: MarkdownColors, alignment: TableAlignment, width: Dp, header: Boolean, streaming: Boolean,
) {
    val align = when (alignment) {
        TableAlignment.LEFT -> TextAlign.Start
        TableAlignment.CENTER -> TextAlign.Center
        TableAlignment.RIGHT -> TextAlign.End
    }
    Box(
        modifier = Modifier.width(width).padding(Dimensions.SpaceSmall),
        contentAlignment = Alignment.Center,
    ) {
        MarkdownInlineText(
            text = text,
            colors = colors,
            isStreaming = streaming,
            style = if (header) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodySmall,
            textAlign = align,
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
