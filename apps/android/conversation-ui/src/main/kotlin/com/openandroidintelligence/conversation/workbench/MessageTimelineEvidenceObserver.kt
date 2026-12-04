package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.ui.resources.R as UiR

private data class TimelineEvidenceSnapshot(
    val entry: TimelineEntry,
    val stepCount: Int,
    val hasContent: Boolean,
    val streaming: Boolean,
    val unknownStep: Boolean,
)

private fun extractEvidenceSnapshot(item: TimelineDisplayItem): TimelineEvidenceSnapshot? {
    val entry = when (item) {
        is TimelineDisplayItem.Single -> item.entry
        is TimelineDisplayItem.Execution -> item.run.finalEntry
        is TimelineDisplayItem.Question -> return null
    }
    val steps = (item as? TimelineDisplayItem.Execution)?.run?.steps.orEmpty()
    val hasContent = entry.text.isNotBlank() || entry.attachments.isNotEmpty() || steps.isNotEmpty()
    val streaming = (item as? TimelineDisplayItem.Execution)?.run?.isStreaming ?: entry.isStreaming
    val unknownStep = steps.filterIsInstance<ExecutionStep.ToolCall>()
        .any { it.block.executionStatus == NativeExecutionStatus.UNKNOWN }
    return TimelineEvidenceSnapshot(entry, steps.size, hasContent, streaming, unknownStep)
}

private fun pendingEvidencePhases(snapshot: TimelineEvidenceSnapshot, observed: Int): List<Pair<Int, String>> {
    if (!snapshot.hasContent) return emptyList()
    return buildList {
        if ((observed and 1) == 0) add(1 to "first_visible")
        val settled = !snapshot.streaming && !snapshot.entry.pendingAcceptance && !snapshot.unknownStep
        if (settled && (observed and 2) == 0) add(2 to "non_streaming_visible")
    }
}

/** 在协议证据开关打开时，观察首帧可见与非流式可见的组合应用和帧提交时机。 */
@Composable
internal fun ObserveTimelineDisplayEvidence(item: TimelineDisplayItem, evidenceOwner: Any?) {
    if (!GatewayLog.protocolEvidenceEnabled) return
    val snapshot = extractEvidenceSnapshot(item) ?: return
    val entry = snapshot.entry
    var observed by rememberSaveable(evidenceOwner, item.key, entry.clientMessageId, entry.generationId) {
        mutableIntStateOf(0)
    }
    val view = LocalView.current
    val frameCallbacks = remember(view, evidenceOwner, item.key, entry.clientMessageId, entry.generationId) {
        mutableSetOf<Runnable>()
    }
    DisposableEffect(view, evidenceOwner, item.key, entry.clientMessageId, entry.generationId) {
        val observer = view.viewTreeObserver
        onDispose {
            if (observer.isAlive) frameCallbacks.toList().forEach(observer::unregisterFrameCommitCallback)
            frameCallbacks.clear()
        }
    }
    SideEffect {
        pendingEvidencePhases(snapshot, observed).forEach { (bit, phase) ->
            recordComposeAndFrameEvidence(view, frameCallbacks, entry, phase, snapshot.stepCount)
            observed = observed or bit
        }
    }
}

private fun recordComposeAndFrameEvidence(
    view: android.view.View,
    frameCallbacks: MutableSet<Runnable>,
    entry: TimelineEntry,
    phase: String,
    stepCount: Int,
) {
    GatewayLog.protocolEvidence(
        "T9.compose_applied",
        mapOf(
            "messageId" to entry.key,
            "clientMessageId" to entry.clientMessageId?.value,
            "generationId" to entry.generationId,
            "phase" to phase,
            "stepCount" to stepCount,
        ),
    )
    if (!GatewayLog.protocolEvidenceEnabled || !view.isHardwareAccelerated) return
    val observer = view.viewTreeObserver
    lateinit var callback: Runnable
    callback = Runnable {
        frameCallbacks.remove(callback)
        GatewayLog.protocolEvidence(
            "T10.frame_committed",
            mapOf(
                "messageId" to entry.key,
                "clientMessageId" to entry.clientMessageId?.value,
                "generationId" to entry.generationId,
                "phase" to phase,
            ),
        )
    }
    frameCallbacks.add(callback)
    observer.registerFrameCommitCallback(callback)
}

/** 失败诊断详情弹窗，提供完整文本查看与一键复制。 */
@Composable
internal fun ConversationFailureDetailsDialog(
    copyText: String,
    copyLabel: String,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AppRadius.Card),
        title = { Text(stringResource(UiR.string.conv_failure_details)) },
        text = {
            SelectionContainer(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Text(copyText, modifier = Modifier.testTag("conversation-failure-full-text"))
            }
        },
        confirmButton = { TextButton(onClick = onCopy) { Text(copyLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(UiR.string.conv_failure_close)) } },
    )
}

/** 条件渲染轮次文件变动卡片。 */
@Composable
internal fun TimelineTurnFileChangesSlot(
    turnFileChanges: TurnFileChangeSummary?,
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)?,
) {
    val visible = turnFileChanges?.takeIf { it.files.isNotEmpty() } ?: return
    if (onOpenFileDiff == null) return
    TurnFileChangesCard(summary = visible, onOpenDiff = onOpenFileDiff, modifier = Modifier.fillMaxWidth())
}

/** 判断助手消息条是否存在应挂载气泡的正文、过程或活跃流式内容。 */
internal fun hasVisibleAssistantEntryContent(
    entry: TimelineEntry,
    presentations: StreamingPresentationRegistry?,
): Boolean {
    val streamingBubbleActive = entry.isStreaming &&
        (presentations == null || presentations.frameFor(entry)?.active == true)
    return entry.text.isNotBlank() ||
        entry.reasoning.isNotEmpty() ||
        entry.executionSteps.isNotEmpty() ||
        entry.timelineSteps.isNotEmpty() ||
        streamingBubbleActive
}

/** 判断执行段是否存在应展示元数据的可见内容。 */
internal fun hasVisibleExecutionTurnContent(
    run: AssistantExecutionRun,
    hasTurnFileChanges: Boolean,
): Boolean = run.steps.isNotEmpty() ||
    (run.hasFinalAnswer && run.finalBlocks.isNotEmpty()) ||
    run.finalEntry.attachments.isNotEmpty() ||
    hasTurnFileChanges ||
    run.isStreaming
