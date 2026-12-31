package com.openandroidintelligence.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.data.remote.DRAFT_PERMISSION_UNAVAILABLE_CODE
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemoteSessionException
import com.openandroidintelligence.conversation.data.remote.discardFailedDraftPermission
import com.openandroidintelligence.conversation.data.remote.hasFailedDraftPermission
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** 用户确认失效权限时，只能编辑当前工作台已绑定会话的设置。 */
private data class DraftPermissionRecovery(val id: String, val navigation: Long, val preset: String) {
    fun owns(runtime: RemoteRuntime, controller: WorkbenchController, repository: RemoteConversationRepository): Boolean {
        val state = controller.state.value
        return runtime.ownsDraftRecovery(controller, repository) && runtime.activeThreadRef?.get() == id &&
            state.timelineRequestEpoch == navigation && state.failedDraftPermission() == this
    }
}

private fun WorkbenchUiState.failedDraftPermission(): DraftPermissionRecovery? {
    val id = activeThreadId ?: return null
    if (isDraftSession || !isOnline || !hasRecoverableSubmissions) return null
    val preset = pendingDeliveries.asReversed().firstNotNullOfOrNull {
        if (it.conversationId.value == id && it.state == PendingDeliveryState.FAILED) {
            it.failure.unavailablePreset(it.errorCode)
        } else null
    } ?: (timeline as? Loadable.Ready)?.value?.asReversed()?.firstNotNullOfOrNull {
        // 同一轮多个回执可能合并成一条诊断，原预选拒绝原因仍能证明正文未派发。
        it.failure.unavailablePreset(it.submissionFailureCode, mergedDiagnostic = it.failureDiagnostic)
    } ?: return null
    return DraftPermissionRecovery(id, timelineRequestEpoch, preset)
}

private fun ConversationFailure?.unavailablePreset(deliveryCode: String?, mergedDiagnostic: Boolean = false): String? =
    if ((deliveryCode == "REMOTE_SUBMISSION_NOT_SENT" || mergedDiagnostic && deliveryCode == null) &&
        this?.origin == ConversationFailureOrigin.LOCAL &&
        code == DRAFT_PERMISSION_UNAVAILABLE_CODE
    ) details else null

@Composable
internal fun RemoteWorkbenchDraftPermissionRecovery(runtime: RemoteRuntime, controller: WorkbenchController) {
    val recovery by remember(controller) {
        controller.state.map { it.failedDraftPermission() }.distinctUntilChanged()
    }.collectAsState(initial = null)
    val target = recovery ?: return
    val repository = runtime.repository ?: return
    key(repository, target) {
        DraftPermissionRecoveryAction(runtime, target, checkAvailable = {
            target.owns(runtime, controller, repository) && repository.hasFailedDraftPermission(target.id, target.preset)
        }, onDiscard = {
            repository.discardFailedDraftPermission(target.id, target.preset) {
                target.owns(runtime, controller, repository)
            }
        })
    }
}

@Composable
private fun DraftPermissionRecoveryAction(
    runtime: RemoteRuntime,
    target: DraftPermissionRecovery,
    checkAvailable: suspend () -> Boolean,
    onDiscard: suspend () -> Boolean,
) {
    var visible by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf(false) }
    LaunchedEffect(runtime) {
        // 旧失败回执会留在时间线，手动改选收到确认后以原预选是否仍存在为准。
        runtime.quickControlState.map { it.snapshot.permission }.distinctUntilChanged().collect { permission ->
            if (permission?.busy != true) {
                visible = permissionRecoveryAttempt(checkAvailable) ?: true
                if (!visible) dialog = false
            }
        }
    }
    if (!visible) return
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(stringResource(UiR.string.conv_draft_permission_recovery_notice, target.preset))
            TextButton(onClick = { dialog = true }) { Text(stringResource(UiR.string.conv_draft_permission_recovery_action)) }
        }
    }
    if (dialog) {
        DraftPermissionConfirmation(target.preset, dismiss = { dialog = false }) {
            val changed = permissionRecoveryAttempt(onDiscard)
            // 改选回执和旧弹窗点击可能在同一帧交错。只在仍有待处理预选时保留错误。
            val cleared = changed == true || changed == false && permissionRecoveryAttempt(checkAvailable) == false
            if (cleared) {
                dialog = false
                visible = false
            }
            cleared
        }
    }
}

@Composable
private fun DraftPermissionConfirmation(preset: String, dismiss: () -> Unit, discard: suspend () -> Boolean) {
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(stringResource(UiR.string.conv_draft_permission_recovery_action)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Text(stringResource(UiR.string.conv_draft_permission_recovery_confirmation, preset))
                if (error) {
                    Text(
                        stringResource(UiR.string.conv_draft_permission_recovery_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = dismiss) { Text(stringResource(UiR.string.common_action_cancel)) } },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try {
                        error = !discard()
                    } finally {
                        busy = false
                    }
                }
            }) { Text(stringResource(UiR.string.conv_draft_permission_recovery_confirm)) }
        },
    )
}

private suspend fun permissionRecoveryAttempt(action: suspend () -> Boolean): Boolean? = try {
    action()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: RemoteSessionException) {
    // 已知的本地写入失败使用显式对话框错误，预选仍留在原发送记录。
    if (failure.code != "LOCAL_SAVE_FAILED") throw failure
    null
}
