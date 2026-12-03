package com.openandroidintelligence.conversation.workbench

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openandroidintelligence.conversation.components.M3ExpandableExpressiveCard
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 工具调用卡片（规格 §4.2）。
 *
 * 摘要栏始终可见：状态图标 + 等宽 `[toolName]` + 状态文字 + 可选耗时 + chevron。
 * - 默认收起（含运行中态），点击后展开命令/参数与输出/错误输出，并记住用户展开选择；
 * - 新出现的实时工具卡片播放一次垂直展开和淡入，减少动态时只淡入；
 *   历史加载、滚动回收及随父卡展开的工具卡首帧完整挂载；
 * - 当回合结束确实未收到工具结果（[NativeExecutionStatus.UNKNOWN]）时，显式标注「未返回结果」。
 *
 * @param isStreaming 所属消息是否仍在流式输出，用于区分「执行中」与「执行已中断」。
 * @param timingKey 宿主提供的耗时观察 key；为 null 时不显示耗时。
 * @param revealKey 工具卡片入场追踪与展开态记忆 key，默认沿用 [timingKey]。
 * @param animateEntrance 显式指定是否播放本次入场显现；为 null 时自动交由 [LocalToolCardRevealTracker] 决策。
 * @param observeTiming 过程卡已在外层观察步骤耗时时传入 false。
 */
@Composable
fun MarkdownToolCallView(
    block: TimelineBlock.ToolCallBlock,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    timingKey: String? = null,
    revealKey: String? = timingKey,
    animateEntrance: Boolean? = null,
    observeTiming: Boolean = true,
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val status = block.displayStatus(isStreaming)
    // 列表复用与状态刷新时，按工具卡身份记住用户的展开选择。
    var expanded by rememberSaveable(revealKey) { mutableStateOf(false) }
    val shouldAnimateEntrance = rememberToolCardEntrance(revealKey, animateEntrance)
    if (observeTiming) ObserveExecutionTiming(timingKey, status == ToolCallDisplayStatus.RUNNING)
    val durationMillis = timingKey?.let { LocalExecutionTiming.current?.durationOf(it) }
    val chevronRotation = rememberExpandChevronRotation(
        expanded = expanded,
        reduced = reduceMotion,
        label = "tool-call-chevron",
    )

    ExecutionCardEntrance(
        cardKey = revealKey,
        animateEntrance = shouldAnimateEntrance,
        modifier = modifier.fillMaxWidth(),
    ) {
        M3ExpandableExpressiveCard(
            expanded = expanded,
            onExpandedChange = { expanded = it },
            modifier = Modifier.fillMaxWidth(),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
            collapsedCornerRadius = AppRadius.Compact,
            expandedCornerRadius = AppRadius.Medium,
            pressedCornerRadius = AppRadius.Medium,
            toggleClickLabel = stringResource(
                if (expanded) UiR.string.conv_tool_action_collapse_label else UiR.string.conv_tool_action_expand_label,
            ),
            toggleStateDescription = stringResource(
                if (expanded) UiR.string.conv_assistant_state_expanded else UiR.string.conv_assistant_state_collapsed,
            ),
            header = {
                MarkdownToolCallSummary(block, status, durationMillis, chevronRotation, reduceMotion)
            },
            expandedContent = { ToolCallDetails(block, status) },
        )
    }
}

@Composable
private fun rememberToolCardEntrance(revealKey: String?, animateEntrance: Boolean?): Boolean {
    val tracker = LocalToolCardRevealTracker.current
    return remember(tracker, revealKey, animateEntrance) {
        // 随父卡展开时也消费资格，避免父卡展开完成后补播子卡入场。
        val pending = revealKey?.let { tracker?.consumeEntranceAnimation(it) } == true
        animateEntrance ?: pending
    }
}

/**
 * 展开后的详情：命令/参数 → 摘要 → 输出/错误输出。
 *
 * 没有输出时按真实状态明确标注「未返回结果」/「此调用未附带返回值」/「无输出」，
 * 而不是留一片空白让用户猜是否还在加载。
 */
@Composable
private fun ToolCallDetails(block: TimelineBlock.ToolCallBlock, status: ToolCallDisplayStatus) {
    val summary = block.toolResultSummary()
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(Dimensions.StrokeHairline)
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = Dimensions.SpaceCompact,
                    end = Dimensions.SpaceCompact,
                    bottom = Dimensions.SpaceCompact,
                ),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            ToolCallCommand(block)
            if (summary != null) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            ToolCallOutput(block, status)
        }
    }
}

@Composable
private fun ToolCallCommand(block: TimelineBlock.ToolCallBlock) {
    if (block.command.isBlank()) return
    val isShellCommand = block.toolName.lowercase() in listOf(
        "bash", "sh", "shell", "adb", "adb_shell", "terminal", "cmd",
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        ToolCallDetailLabel(
            if (isShellCommand) UiR.string.conv_tool_section_command else UiR.string.conv_tool_section_arguments,
            modifier = Modifier.weight(1f),
        )
        CopyCommandAction(command = block.command)
    }
    CodeSurface(text = block.command, fontSizeSp = 12.5f, lineHeightSp = null, maxHeight = false)
    if (block.command.endsWith("...")) {
        ToolCallDetailLabel(UiR.string.conv_tool_params_truncated)
    }
}

@Composable
private fun ToolCallOutput(block: TimelineBlock.ToolCallBlock, status: ToolCallDisplayStatus) {
    val output = block.output
    if (output.isNullOrBlank()) {
        if (status != ToolCallDisplayStatus.RUNNING) {
            ToolCallDetailLabel(
                when {
                    status == ToolCallDisplayStatus.NO_RESULT || status == ToolCallDisplayStatus.INTERRUPTED ->
                        UiR.string.conv_tool_status_no_result
                    block.invocationOnly -> UiR.string.conv_tool_invocation_no_return
                    else -> UiR.string.conv_tool_no_output
                },
            )
        }
        return
    }
    ToolCallDetailLabel(
        if (block.isSuccess) UiR.string.conv_tool_section_output else UiR.string.conv_tool_section_error_output,
    )
    CodeSurface(text = output, fontSizeSp = 11.5f, lineHeightSp = 16f, maxHeight = true)
}

@Composable
private fun ToolCallDetailLabel(label: Int, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(label),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/**
 * 只读代码块：等宽、可选中；[maxHeight] 时限制高度并同时支持纵向与横向滚动，
 * 完整保留文本、不截断。
 */
@Composable
private fun CodeSurface(
    text: String,
    fontSizeSp: Float,
    lineHeightSp: Float?,
    maxHeight: Boolean,
) {
    var surfaceModifier = Modifier.fillMaxWidth()
    if (maxHeight) {
        surfaceModifier = surfaceModifier.heightIn(max = Dimensions.CommandMenuHeight)
    }
    surfaceModifier = surfaceModifier
        .clip(RoundedCornerShape(AppRadius.Small))
        .background(MaterialTheme.colorScheme.surfaceContainerLowest)
    if (maxHeight) {
        surfaceModifier = surfaceModifier.verticalScroll(rememberScrollState())
    }
    surfaceModifier = surfaceModifier
        .horizontalScroll(rememberScrollState())
        .padding(Dimensions.SpaceSmall)

    Box(modifier = surfaceModifier) {
        SelectionContainer {
            Text(
                text = text,
                fontFamily = FontFamily.Monospace,
                fontSize = fontSizeSp.sp,
                lineHeight = (lineHeightSp ?: (fontSizeSp * 1.4f)).sp,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** 复制命令：1.5 秒「已复制」反馈，同时给读屏与 Toast 一个明确结果。 */
@Composable
private fun CopyCommandAction(command: String) {
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current
    val view = LocalView.current
    val coroutineScope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }

    val copyCommandLabel = stringResource(UiR.string.conv_tool_action_copy_command)
    val announcedCopied = stringResource(UiR.string.conv_tool_announced_copied)
    val toastCopied = stringResource(UiR.string.conv_tool_toast_copied)
    val label = stringResource(if (copied) UiR.string.conv_tool_btn_copied else UiR.string.conv_tool_btn_copy)
    val tint = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant

    Row(
        modifier = Modifier
            .defaultMinSize(
                minWidth = Dimensions.MinimumTouchTarget,
                minHeight = Dimensions.MinimumTouchTarget,
            )
            .clip(RoundedCornerShape(AppRadius.ExtraSmall))
            .clickable(role = Role.Button, onClickLabel = copyCommandLabel) {
                clipboardManager.setText(AnnotatedString(command))
                copied = true
                runCatching { view.announceForAccessibility(announcedCopied) }
                runCatching { Toast.makeText(context, toastCopied, Toast.LENGTH_SHORT).show() }
                coroutineScope.launch {
                    delay(1500)
                    copied = false
                }
            }
            .padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceTiny),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        Icon(
            imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(14.dp),
        )
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = tint)
    }
}
