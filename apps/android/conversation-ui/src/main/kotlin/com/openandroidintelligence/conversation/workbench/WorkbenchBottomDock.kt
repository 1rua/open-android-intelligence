package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.Dimensions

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
        },
        modifier = Modifier.padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceSmall),
    )
}

private fun handleWorkbenchDraftEdit(
    controller: WorkbenchController,
    newDraft: String,
    expectedEpoch: Long,
    commandPopupDismissed: Boolean,
    onCommandPopupDismissedChange: (Boolean) -> Unit,
) {
    val current = controller.state.value
    if (expectedEpoch != current.draftEpoch) return
    val reopen = (commandPopupDismissed && (newDraft.isEmpty() || !newDraft.startsWith(current.draft))) ||
        (newDraft != current.draft && !newDraft.startsWith("/"))
    if (reopen) onCommandPopupDismissedChange(false)
    controller.editDraft(newDraft, expectedEpoch)
}
