package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.resources.R as UiR

/** 工具卡的显示状态及其读屏状态文字。 */
internal enum class ToolCallDisplayStatus(val description: Int) {
    RUNNING(UiR.string.conv_tool_status_running),
    INTERRUPTED(UiR.string.conv_tool_status_interrupted),
    NO_RESULT(UiR.string.conv_tool_status_no_result),
    FAILED(UiR.string.conv_tool_status_failed),
    INVOCATION_ONLY(UiR.string.conv_tool_status_invocation_only),
    COMPLETED(UiR.string.conv_tool_status_completed),
    SUCCESS(UiR.string.conv_md_exec_success),
}

internal fun TimelineBlock.ToolCallBlock.displayStatus(isStreaming: Boolean): ToolCallDisplayStatus {
    if (isRunningForDisplay(isStreaming)) return ToolCallDisplayStatus.RUNNING
    return when (executionStatus) {
        NativeExecutionStatus.UNKNOWN -> ToolCallDisplayStatus.NO_RESULT
        NativeExecutionStatus.FAILED -> ToolCallDisplayStatus.FAILED
        // 此处已排除流式运行，旧格式未闭合的工具块应显示为中断。
        null -> when {
            isRunning -> ToolCallDisplayStatus.INTERRUPTED
            !isSuccess -> ToolCallDisplayStatus.FAILED
            else -> finishedDisplayStatus()
        }
        else -> finishedDisplayStatus()
    }
}

private fun TimelineBlock.ToolCallBlock.finishedDisplayStatus(): ToolCallDisplayStatus = when {
    // 只有调用事实且没有摘要或输出时，显示「已调用」。
    invocationOnly && summary.isNullOrBlank() && output.isNullOrBlank() -> ToolCallDisplayStatus.INVOCATION_ONLY
    executionStatus == NativeExecutionStatus.COMPLETED -> ToolCallDisplayStatus.COMPLETED
    else -> ToolCallDisplayStatus.SUCCESS
}

/** 摘要与详情共用真实结果，通用成功或失败提示由状态文字提供。 */
@Composable
internal fun TimelineBlock.ToolCallBlock.toolResultSummary(): String? {
    val success = stringResource(UiR.string.conv_md_exec_success)
    val failure = stringResource(UiR.string.conv_md_exec_failed)
    return summary?.trim()?.takeIf { it.isNotEmpty() && it != success && it != failure }
}

/** 卡片常驻的摘要行，折叠时仍可读到工具、状态和真实结果。 */
@Composable
internal fun MarkdownToolCallSummary(
    block: TimelineBlock.ToolCallBlock,
    status: ToolCallDisplayStatus,
    durationMillis: Long?,
    chevronRotation: Float,
    reduceMotion: Boolean,
) {
    val appearance = status.appearance()
    val description = stringResource(status.description)
    val badge = toolBadgeText(
        toolName = block.toolName,
        defaultToolName = stringResource(UiR.string.conv_md_default_tool_name),
        defaultToolCallTag = stringResource(UiR.string.conv_tool_call_tag),
    )
    val text = status.summaryText(block, description)
    val running = status == ToolCallDisplayStatus.RUNNING
    // 工具结束后才显示实际观测到的耗时。
    val durationSuffix = if (!running && durationMillis != null) " · ${formatExecutionDuration(durationMillis)}" else ""

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Icon(appearance.icon, description, tint = appearance.tint, modifier = Modifier.size(Dimensions.SmallIcon))
        Text(
            text = badge,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ToolCallSummaryStatus(text + durationSuffix, appearance.tint, running, reduceMotion, Modifier.weight(1f))
        Icon(
            imageVector = Icons.Default.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(Dimensions.SmallIcon).rotate(chevronRotation),
        )
    }
}

@Composable
private fun ToolCallSummaryStatus(
    text: String,
    tint: Color,
    running: Boolean,
    reduceMotion: Boolean,
    modifier: Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        Text(
            text = text,
            style = AppTextStyles.Thought,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (running) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
        )
        if (running) TypingDots(reduced = reduceMotion)
    }
}

@Composable
private fun ToolCallDisplayStatus.summaryText(block: TimelineBlock.ToolCallBlock, description: String): String = when (this) {
    ToolCallDisplayStatus.INTERRUPTED -> stringResource(UiR.string.conv_tool_status_interrupted_unknown)
    ToolCallDisplayStatus.FAILED, ToolCallDisplayStatus.SUCCESS -> block.toolResultSummary() ?: description
    else -> description
}

private data class ToolCallStatusAppearance(val icon: ImageVector, val tint: Color)

@Composable
private fun ToolCallDisplayStatus.appearance(): ToolCallStatusAppearance {
    val colors = MaterialTheme.colorScheme
    val stateColors = LocalAppStateColors.current
    return when (this) {
        ToolCallDisplayStatus.RUNNING -> ToolCallStatusAppearance(Icons.Default.PlayArrow, colors.primary)
        ToolCallDisplayStatus.INTERRUPTED, ToolCallDisplayStatus.NO_RESULT ->
            ToolCallStatusAppearance(Icons.Default.Warning, stateColors.warning)
        ToolCallDisplayStatus.FAILED -> ToolCallStatusAppearance(Icons.Default.Cancel, colors.error)
        ToolCallDisplayStatus.INVOCATION_ONLY -> ToolCallStatusAppearance(Icons.Default.Check, colors.onSurfaceVariant)
        ToolCallDisplayStatus.COMPLETED, ToolCallDisplayStatus.SUCCESS ->
            ToolCallStatusAppearance(Icons.Default.CheckCircle, stateColors.success)
    }
}

/** 工具名称徽标将空名和占位名归一为默认标签，其余统一加方括号。 */
private fun toolBadgeText(toolName: String, defaultToolName: String, defaultToolCallTag: String): String = when {
    toolName.isBlank() || toolName.equals("tool_call", ignoreCase = true) || toolName == defaultToolName -> defaultToolCallTag
    toolName.startsWith("[") && toolName.endsWith("]") -> toolName
    else -> "[$toolName]"
}
