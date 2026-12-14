package com.openandroidintelligence.conversation.workbench

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.ui.resources.R as UiR
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.ApprovalRequest
import com.openandroidintelligence.conversation.model.ApprovalSeverity
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.ApprovalCountdown
import com.openandroidintelligence.conversation.state.countdownAt
import com.openandroidintelligence.conversation.state.isSettled
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlinx.coroutines.delay

/** 测试使用这些标签定位审批卡及按钮。 */
object ApprovalCardTags {
    const val ROOT = "approval_card"
    const val COUNTDOWN = "approval_countdown"
    const val OUTCOME = "approval_outcome"
    const val UNSUPPORTED_HINT = "approval_unsupported_hint"
    const val UNSUPPORTED_HINT_DISMISS = "approval_unsupported_hint_dismiss"
    fun button(choice: ApprovalChoice): String = "approval_button_${choice.name}"
}

/** 倒计时标记以秒显示，每秒刷新一次。 */
const val APPROVAL_COUNTDOWN_TICK_MILLIS = 1_000L

/**
 * 绘制命令审批卡（协议 §7.2），只显示可用的选项。
 * 提交时锁定按钮组，由按下的选项在原位显示进度，网关确认后再呈现结论。
 * 倒计时以网关给出的申请时间和超时为准，重进会话不会重置。
 */
@Composable
fun ApprovalCard(
    state: ApprovalCardState,
    onDecide: (ApprovalChoice) -> Unit,
    modifier: Modifier = Modifier,
    /** 允许测试注入时钟以推进倒计时。 */
    clock: () -> Long = { System.currentTimeMillis() },
) {
    val request = state.request
    val now = rememberApprovalClock(state, clock)
    // 正文只观察是否过期，避免每次计时都重组整个卡片。
    val windowClosed = remember(request) { derivedStateOf { request.countdownAt(now.longValue).expired } }
    val reduceMotion = LocalMotionPolicy.current.isReduced
    // 重进会话时若已有结论，直接显示，无需补播淡入。
    val settledWhenFirstDrawn = remember(request) { state.isSettled }

    Surface(
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth().testTag(ApprovalCardTags.ROOT),
    ) {
        Column(
            modifier = Modifier.padding(Dimensions.SpaceMedium),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
        ) {
            CardHeader(
                request = request,
                settled = state.isSettled,
                textOnly = state is ApprovalCardState.TextOnly,
                countdown = { request.countdownAt(now.longValue) },
            )
            CommandPreview(request.command)
            ApprovalReason(request.reason)
            when (state) {
                is ApprovalCardState.Waiting, is ApprovalCardState.Submitting ->
                    PendingApprovalActions(state, windowClosed.value, onDecide)
                is ApprovalCardState.TextOnly -> ApprovalCommandFallback(state.commands)
                is ApprovalCardState.Resolved -> ApprovalConclusion(state.outcome, settledWhenFirstDrawn, reduceMotion)
            }
        }
    }
}

@Composable
private fun rememberApprovalClock(state: ApprovalCardState, clock: () -> Long): LongState {
    val now = remember { mutableLongStateOf(clock()) }
    LaunchedEffect(state) {
        if (state.isSettled || state is ApprovalCardState.TextOnly) return@LaunchedEffect
        while (true) {
            val tick = clock()
            now.longValue = tick
            // 窗口关闭后标记保持在超时状态，停止计时。
            if (state.request.countdownAt(tick).expired) return@LaunchedEffect
            delay(APPROVAL_COUNTDOWN_TICK_MILLIS)
        }
    }
    return now
}

@Composable
private fun ApprovalReason(reason: String) {
    if (reason.isBlank()) return
    Text(
        text = reason,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 卡片无法提交时，保留原命令预览，同时给出网关提供的手工回复命令。 */
@Composable
private fun ApprovalCommandFallback(commands: List<String>) {
    Text(
        text = "审批卡当前无法显示或提交。命令仍在等待审批，尚未执行；请手动输入以下命令之一。",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    commands.forEach { command ->
        Surface(
            shape = RoundedCornerShape(AppRadius.Small),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = command,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.padding(Dimensions.SpaceSmall),
            )
        }
    }
}

@Composable
private fun PendingApprovalActions(
    state: ApprovalCardState,
    windowClosed: Boolean,
    onDecide: (ApprovalChoice) -> Unit,
) {
    val waiting = state is ApprovalCardState.Waiting
    val submitting = (state as? ApprovalCardState.Submitting)?.choice
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
        // 已提交但仍在等待网关时，也要显示窗口关闭，避免继续显示为可处理。
        if (windowClosed) OutcomeRow(ApprovalOutcome.TIMED_OUT, awaitingGateway = true)
        // 等待和提交共用同一个按钮组，按下的选项在原位置切换为进度指示。
        ApprovalOptionGroup(
            options = state.request.options,
            submitting = submitting,
            enabled = waiting && !windowClosed,
            onDecide = if (waiting) onDecide else { _: ApprovalChoice -> },
        )
    }
}

/** 网关刚确认时只让结论淡入，卡片本身留在原位。 */
@Composable
private fun ApprovalConclusion(outcome: ApprovalOutcome, visibleOnFirstDraw: Boolean, reduceMotion: Boolean) {
    AnimatedVisibility(
        visibleState = remember { MutableTransitionState(visibleOnFirstDraw).apply { targetState = true } },
        enter = fadeIn(MotionSpecs.fade(reduceMotion)),
        exit = fadeOut(MotionSpecs.fade(reduceMotion)),
    ) {
        OutcomeRow(outcome, awaitingGateway = false)
    }
}

@Composable
private fun CardHeader(
    request: ApprovalRequest,
    settled: Boolean,
    textOnly: Boolean,
    /** 倒计时延迟到 [CountdownBadge] 内读取，每秒只重组标记。 */
    countdown: () -> ApprovalCountdown,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.Warning,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
        Spacer(Modifier.width(Dimensions.SpaceSmall))
        Text(
            text = if (textOnly) "审批卡不可用，命令仍在等待" else "命令需要你的批准",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f, fill = false),
        )
        Spacer(Modifier.width(Dimensions.SpaceSmall))
        if (!settled && !textOnly) {
            CountdownBadge(countdown)
        }
    }
    if (request.severity == ApprovalSeverity.CRITICAL) {
        Text(
            text = "高危操作",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun CountdownBadge(countdown: () -> ApprovalCountdown) {
    val current = countdown()
    Surface(
        shape = RoundedCornerShape(AppRadius.Small),
        color = if (current.expired) {
            MaterialTheme.colorScheme.surfaceVariant
        } else {
            MaterialTheme.colorScheme.secondaryContainer
        },
        contentColor = if (current.expired) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            MaterialTheme.colorScheme.onSecondaryContainer
        },
        modifier = Modifier.testTag(ApprovalCardTags.COUNTDOWN),
    ) {
        Text(
            // 等宽数字使倒计时更新时保持稳定。
            text = if (current.expired) "已超时" else "⏱️ ${current.remainingSeconds}s",
            style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceTiny),
            maxLines = 1,
        )
    }
}

@Composable
private fun CommandPreview(command: String) {
    if (command.isBlank()) return
    Surface(
        shape = RoundedCornerShape(AppRadius.Small),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = command,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(Dimensions.SpaceSmall),
            maxLines = 6,
        )
    }
}

/** 网关给出的结论，已处理的卡片保留结论行。 */
@Composable
private fun OutcomeRow(outcome: ApprovalOutcome, awaitingGateway: Boolean) {
    val (icon, tint, text) = when (outcome) {
        ApprovalOutcome.ALLOWED_ONCE -> Triple(Icons.Default.Check, MaterialTheme.colorScheme.primary, "已允许这一次执行")
        ApprovalOutcome.ALLOWED_SESSION -> Triple(Icons.Default.Check, MaterialTheme.colorScheme.primary, "已在本次会话内允许")
        ApprovalOutcome.ALLOWED_ALWAYS -> Triple(Icons.Default.Check, MaterialTheme.colorScheme.primary, "已添加到白名单")
        ApprovalOutcome.DENIED -> Triple(Icons.Default.Close, MaterialTheme.colorScheme.error, "已拒绝，命令不会执行")
        ApprovalOutcome.TIMED_OUT -> Triple(
            Icons.Default.Schedule,
            MaterialTheme.colorScheme.onSurfaceVariant,
            // 协议 §7.2 规定，窗口过期后未获批准的命令不会再执行。
            if (awaitingGateway) "审批已超时，命令不会再执行" else "审批已超时，命令没有执行",
        )
        ApprovalOutcome.WITHDRAWN -> Triple(Icons.Default.Close, MaterialTheme.colorScheme.onSurfaceVariant, "审批已撤回，命令没有执行")
        ApprovalOutcome.UNKNOWN -> Triple(Icons.Default.Schedule, MaterialTheme.colorScheme.onSurfaceVariant, stringResource(UiR.string.conv_approval_outcome_unknown))
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AppRadius.Small))
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceTiny)
            .testTag(ApprovalCardTags.OUTCOME),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(Dimensions.SmallIcon))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 无法使用审批卡时，提示用户用文本命令回复。 */
@Composable
fun ApprovalUnsupportedHint(onDismiss: (() -> Unit)? = null, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceTiny)
            .testTag(ApprovalCardTags.UNSUPPORTED_HINT),
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(start = Dimensions.SpaceSmall, top = Dimensions.SpaceTiny, bottom = Dimensions.SpaceTiny),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
            Text(
                text = stringResource(UiR.string.conv_approval_unsupported_gateway),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            if (onDismiss != null) {
                TextButton(onClick = onDismiss, modifier = Modifier.testTag(ApprovalCardTags.UNSUPPORTED_HINT_DISMISS)) {
                    Text("知道了", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

/** 网关未提供选项标签时，沿用手机端的内置文案。 */
fun choiceLabel(choice: ApprovalChoice): String = when (choice) {
    ApprovalChoice.ONCE -> "允许一次"
    ApprovalChoice.SESSION -> "本次会话允许"
    ApprovalChoice.ALWAYS -> "添加到白名单"
    ApprovalChoice.DENY -> "拒绝"
    ApprovalChoice.UNKNOWN -> "未知"
}
