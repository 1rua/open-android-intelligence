package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.state.FailedDraftCreationSummary
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

/** 主工作台底部输入坞：按垂直顺序承载订阅失败、审批退化提示、快捷控制栏与输入栏。 */
@Composable
internal fun WorkbenchBottomDock(
    config: WorkbenchMainPaneConfig,
    commandPopupDismissed: Boolean,
    onCommandPopupDismissedChange: (Boolean) -> Unit,
    approvalHintDismissed: Boolean,
    onDismissApprovalHint: () -> Unit,
) {
    val state = config.state
    val subscriptionFailure = state.streamFailureDetail?.takeIf { it.conversationId == state.activeThreadId }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .onSizeChanged { size ->
                if (config.bottomDockHeightPx.intValue != size.height) config.bottomDockHeightPx.intValue = size.height
            },
    ) {
        visibleSubscriptionFailure(state, config.showConnectionStatus)?.let { failure ->
            ConversationFailureRow(
                key = "subscription:${failure.conversationId}",
                failure = failure.failure,
                modifier = Modifier.padding(horizontal = Dimensions.SpaceMedium),
                subscription = true,
                sessionNotice = failure.sessionNotice,
                onRetry = if (failure.canRetry) config.controller::retryTimeline else null,
            )
        }
        // 气泡高度有限，订阅故障期间先显示可重试的错误，恢复后再显示审批提示。
        val deferApprovalHint = config.bubbleTitle != null && subscriptionFailure != null
        if (state.isOnline && !state.approvalCardsSupported && !approvalHintDismissed && !deferApprovalHint) {
            ApprovalUnsupportedHint(onDismiss = onDismissApprovalHint)
        }
        config.quickControlState?.let { quickState ->
            SessionQuickControlBar(state = quickState, callbacks = config.quickControlCallbacks)
        }
        WorkbenchDockComposer(config, commandPopupDismissed, onCommandPopupDismissedChange)
    }
}

private fun visibleSubscriptionFailure(state: com.openandroidintelligence.conversation.state.WorkbenchUiState, showConnectionStatus: Boolean) =
    state.streamFailureDetail?.takeIf { it.conversationId == state.activeThreadId &&
        (showConnectionStatus || it.failure.origin != ConversationFailureOrigin.LOCAL_TRANSPORT) }

@Composable
private fun WorkbenchDockComposer(
    config: WorkbenchMainPaneConfig,
    commandPopupDismissed: Boolean,
    onCommandPopupDismissedChange: (Boolean) -> Unit,
) {
    val controller = config.controller
    val state = config.state
    ComposerBar(
        editorKey = controller to state.activeThreadId,
        onPasteImages = config.onPasteImages,
        draft = state.draft,
        draftEpoch = state.draftEpoch,
        onDraftChange = controller::editDraft,
        onDraftEdit = { newDraft, expectedEpoch ->
            handleWorkbenchDraftEdit(controller, newDraft, expectedEpoch, commandPopupDismissed, onCommandPopupDismissedChange)
        },
        onSubmitDraft = controller::submitComposerDraft,
        generation = state.generation,
        canSend = state.canSend,
        onSend = controller::sendDraft,
        onQueue = { controller.sendDraft(MessageDeliveryMode.QUEUE) },
        onSteer = { controller.sendDraft(MessageDeliveryMode.STEER) },
        onStop = controller::stopGeneration,
        onPickCamera = config.onPickCamera,
        onPickGallery = config.onPickGallery,
        onPickDocument = config.onPickDocument,
        onVoiceInput = { config.onVoiceInput?.invoke() },
        recording = config.recording,
        onCancelRecording = config.onCancelRecording,
        onFinishRecording = config.onFinishRecording,
        voiceInputEnabled = config.onVoiceInput != null && controller.canSendVoiceAttachment(state.activeThreadId),
        attachments = state.composerAttachments,
        pendingDeliveries = state.pendingDeliveries,
        onRetryPendingDelivery = controller::retryPendingDeliveries,
        onRemoveAttachment = controller::removeAttachment,
        onRetryAttachment = controller::retryAttachment,
        modelSelector = config.modelSelector,
        localSendRecoveryActive = state.localSendRecoveryActive,
        steeringSupported = state.steeringSupported,
        recoveryContent = {
            DeliveryRows(state.recoveryFailures, controller::retryLocalRecoveryDraft, canRetry = state.canRetryLocalRecovery)
            if (state.activeThreadId == null && state.failedDraftCreations.isNotEmpty()) {
                FailedDraftCreationRows(
                    items = state.failedDraftCreations,
                    canRetry = state.canRetryLocalRecovery,
                    // 仅允许在空白且空闲的新建页取回原稿，避免覆盖草稿或串入正在创建的会话。
                    canRestore = state.canRestoreFailedDraft(),
                    onRestore = controller::restoreFailedDraftCreation,
                    onRetry = controller::retryFailedDraftCreation,
                )
            }
        },
        modifier = Modifier.padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceSmall),
    )
}

private fun com.openandroidintelligence.conversation.state.WorkbenchUiState.canRestoreFailedDraft(): Boolean =
    draft.isEmpty() && editableAttachments.isEmpty() && !managingThreads &&
        composer == ComposerState.EDITING && !creatingThread && !activeDraftBusy

private fun handleWorkbenchDraftEdit(
    controller: WorkbenchController,
    newDraft: String,
    expectedEpoch: Long,
    commandPopupDismissed: Boolean,
    onCommandPopupDismissedChange: (Boolean) -> Unit,
) {
    val current = controller.state.value
    if (expectedEpoch != current.draftEpoch) return
    val reopen = commandPopupDismissed && shouldResetCommandDismissal(current.draft, newDraft)
    if (reopen) onCommandPopupDismissedChange(false)
    controller.editDraft(newDraft, expectedEpoch)
}

@Composable
private fun FailedDraftCreationRows(
    items: List<FailedDraftCreationSummary>,
    canRetry: Boolean,
    canRestore: Boolean,
    onRestore: (String) -> Unit,
    onRetry: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceTiny),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        items.forEach { item ->
            FailedDraftCreationRow(
                item = item,
                canRetry = canRetry,
                canRestore = canRestore,
                onRestore = { onRestore(item.clientMessageId) },
                onRetry = { onRetry(item.clientMessageId) },
            )
        }
    }
}

@Composable
private fun FailedDraftCreationRow(
    item: FailedDraftCreationSummary,
    canRetry: Boolean,
    canRestore: Boolean,
    onRestore: () -> Unit,
    onRetry: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceTiny),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = Icons.Default.Schedule,
                contentDescription = null,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.text.ifBlank {
                        stringResource(UiR.string.conv_composer_delivery_attachments, item.attachmentCount)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(
                        if (item.retrying) UiR.string.conv_composer_delivery_sending
                        else UiR.string.conv_composer_delivery_failed,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            TextButton(onClick = onRestore, enabled = canRestore && !item.retrying) {
                Text(stringResource(UiR.string.conv_composer_delivery_restore))
            }
            if (!item.restoreOnly) TextButton(onClick = onRetry, enabled = canRetry && !item.retrying) {
                Text(stringResource(UiR.string.conv_composer_delivery_retry))
            }
        }
    }
}
