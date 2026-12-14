package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

/** 语言名与复制操作独立于代码滚动区，超长语言名不能挤掉复制按钮。 */
@Composable
fun MarkdownCodeBlock(
    block: TimelineBlock.CodeBlock,
    isStreaming: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val compact = LocalMarkdownCompact.current
    val inset = if (compact) Dimensions.SpaceSmall else Dimensions.SpaceCompact
    OutlinedCard(
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest),
        modifier = modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceTiny),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(horizontal = inset),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = block.language,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            ConversationCopyButton(
                text = block.code,
                copyLabel = stringResource(UiR.string.common_action_copy),
                copiedLabel = stringResource(UiR.string.common_copied),
                description = stringResource(UiR.string.conv_md_action_copy_code_cd),
                feedbackMillis = null,
                feedbackKey = if (isStreaming) block.language else block.code,
            )
        }
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(inset)) {
            CodeBlockBody(block.code, compact)
        }
    }
}

/** 光标由正文容器绘制，代码原文与来源偏移保持一一对应。 */
@Composable
private fun CodeBlockBody(code: String, compact: Boolean) {
    val source = LocalMarkdownLeafSource.current
    val offsets = remember(code, source) {
        source?.offsets?.takeIf { it.size == code.length } ?: IntArray(code.length) { it }
    }
    val (modifier, onLayout) = streamingTextModifier(text = code, sourceOffsets = offsets, modifier = Modifier)
    SelectionContainer {
        Text(
            text = code,
            modifier = modifier,
            onTextLayout = onLayout,
            style = if (compact) AppTextStyles.Mono else MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
