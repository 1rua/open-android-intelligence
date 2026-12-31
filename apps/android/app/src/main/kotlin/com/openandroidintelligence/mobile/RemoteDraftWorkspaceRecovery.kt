package com.openandroidintelligence.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.components.rejectedWorkspacePath
import com.openandroidintelligence.conversation.data.remote.AcpSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.state.WorkbenchCheckpoint
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.design.components.AppLoadingIndicator
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.loadCheckpoint
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** 切回同名目录或会话时，上一条连接的恢复操作仍然失效。 */
internal fun RemoteRuntime.ownsDraftRecovery(owner: WorkbenchController, repo: RemoteConversationRepository): Boolean =
    controller.value === owner && repository === repo && channel === repo.carrier.channel &&
        hotRepository?.isOnline == true && !hasPendingNetworkLoss() && owner.state.value.isOnline &&
        agentConnection.value.canRecoverDraft

private val AgentConnectionState.canRecoverDraft: Boolean
    get() = phase == AgentConnectionPhase.CONNECTED && dataLossStartedAtMs == null

// 欢迎页、重开的未绑定原稿和显式新建页都允许首发，只有尚未绑定的输入才可以换目录。
private val WorkbenchUiState.canMoveFirstMessage: Boolean
    get() = activeThreadId == null && !creatingThread && isOnline

/** 仅在用户明确同意后复制原文。来源草稿及其附件仍归原工作区。 */
internal class RejectedDraft(
    private val source: WorkbenchController,
    private val repository: RemoteConversationRepository,
    private val version: Long,
    private val navigation: Long,
    private val text: String,
) {
    val directory get() = repository.workspace.path

    fun isCurrent(runtime: RemoteRuntime): Boolean {
        val state = source.state.value
        return runtime.ownsDraftRecovery(source, repository) && state.canMoveFirstMessage &&
            state.draftVersion == version && state.timelineRequestEpoch == navigation
    }

    fun copyTextTo(target: WorkbenchController) {
        val state = target.state.value
        if (state.isDraftSession && state.draft.isEmpty() && state.attachments.isEmpty()) {
            target.editDraftAtVersion(text, state.draftVersion)
        }
    }
}

private const val DRAFT_CONFLICT = "WORKSPACE_DRAFT_CONFLICT"

/** 在退出原工作区之前检查目标的本地编辑、待确认创建和未发送的手选项。 */
internal fun RemoteRuntime.checkRecoveryDestination(key: EndpointKey, mirror: EncryptedConversationMirror) {
    val cached = channel?.let { workspaceMetadata.existing(key, it.scope) }
    if (cached?.hasReservedDraft == true || mirror.loadCheckpoint(includeTimeline = false)?.hasLocalDraft() == true) {
        throw RemoteRpcException(DRAFT_CONFLICT)
    }
}

private fun WorkbenchCheckpoint.hasLocalDraft(): Boolean {
    if (pendingConversationCreation != null || hasDraftSubmission()) return true
    if (threadId == null && (draft.isNotEmpty() || attachments.isNotEmpty())) return true
    return composerDrafts.any { it.threadId == null && (it.text.isNotEmpty() || it.attachments.isNotEmpty()) }
}

// 未绑定会话的首发可能还没有创建号，也可能只保留在待校验或失败原稿列表里。
private fun WorkbenchCheckpoint.hasDraftSubmission(): Boolean =
    submission?.let { it.conversationId == null || it.creationClientId != null } == true ||
        pendingSubmissions.any { it.conversationId == null } ||
        failedDraftCreations.any { it.submission.conversationId == null }

internal fun RemoteRuntime.rejectedDraft(controller: WorkbenchController, state: WorkbenchUiState): RejectedDraft? {
    if (!state.canMoveFirstMessage || !rejectedWorkspacePath(state.notice)) return null
    val repo = repository ?: return null
    if (repo.carrier !is AcpSessionCarrier) return null
    return RejectedDraft(controller, repo, state.draftVersion, state.timelineRequestEpoch, state.draft)
        .takeIf { it.isCurrent(this) }
}

/** 只返回本次尝试在原草稿上发生的失败，旧请求不能修改后来页面的提示。 */
internal suspend fun RemoteRuntime.reopenDraft(source: RejectedDraft, path: String): String? {
    var failureCode: String? = null
    launchWorkspaceSelection { ticket, _ ->
        val account = accountRuntime.account.value ?: return@launchWorkspaceSelection
        val carrier = repository?.carrier as? AcpSessionCarrier ?: return@launchWorkspaceSelection
        if (!source.isCurrent(this)) return@launchWorkspaceSelection
        runWorkspaceOperation(onFailure = { failure ->
            if (ticket == switchGeneration.get() && source.isCurrent(this)) failureCode = errorCodeOf(failure)
        }) {
            val workspace = carrier.registerWorkspace(path)
            if (ticket != switchGeneration.get() || !source.isCurrent(this)) return@launchWorkspaceSelection
            if (account != accountRuntime.account.value) return@launchWorkspaceSelection
            if (workspace.path == source.directory) throw RemoteRpcException("WORKSPACE_PATH_DENIED")
            openWorkspaceDraft(account, workspace, ticket, source)
        }
    }.join()
    return failureCode
}

private fun draftRecoveryKey(state: WorkbenchUiState, connection: AgentConnectionState) =
    if (state.canMoveFirstMessage && connection.canRecoverDraft) {
        Triple(state.notice, state.draftVersion, state.timelineRequestEpoch)
    } else null

@Composable
internal fun DraftWorkspaceRecoveryDialog(runtime: RemoteRuntime, current: WorkbenchController) {
    var request by remember(current) { mutableStateOf<RejectedDraft?>(null) }
    LaunchedEffect(runtime, current) {
        // 断线和开始创建都可能只改变发送资格，不能等下一次输入才关闭弹窗。
        current.state.combine(runtime.agentConnection, ::draftRecoveryKey).distinctUntilChanged().collect { draft ->
            if (draft == null || request?.isCurrent(runtime) == false) request = null
            if (draft != null && request == null) {
                request = runtime.rejectedDraft(current, current.state.value)
                if (request != null) current.dismissNotice()
            }
        }
    }
    val source = request ?: return
    val scope = rememberCoroutineScope()
    var pending by remember(source) { mutableStateOf(false) }
    var failure by remember(source) { mutableStateOf<Int?>(null) }
    WorkspacePathDialog(source.directory, pending, failure, { request = null }) { path ->
        pending = true
        failure = null
        scope.launch {
            try {
                val reason = runtime.reopenDraft(source, path)
                if (source !== request) return@launch
                if (reason == null || !source.isCurrent(runtime)) request = null
                else failure = workspaceFailureMessage(reason)
            } finally {
                pending = false
            }
        }
    }
}

private fun workspaceFailureMessage(reason: String) =
    if (reason == DRAFT_CONFLICT) UiR.string.conv_workspace_draft_conflict else UiR.string.conv_workspace_failed

@Composable
private fun WorkspacePathDialog(
    directory: String, pending: Boolean, failure: Int?, dismiss: () -> Unit, select: (String) -> Unit,
) {
    var path by remember(directory) { mutableStateOf(directory) }
    AlertDialog(
        onDismissRequest = { if (!pending) dismiss() },
        title = { Text(stringResource(UiR.string.conv_workspace_change)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                if (pending) WorkspaceRegistrationProgress()
                else Text(stringResource(UiR.string.conv_workspace_path_denied))
                OutlinedTextField(
                    value = path, onValueChange = { path = it }, singleLine = true, enabled = !pending,
                    modifier = Modifier.fillMaxWidth(), isError = failure != null,
                    label = { Text(stringResource(UiR.string.conv_workspace_path)) },
                )
                if (failure != null) {
                    Text(stringResource(failure), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Text(stringResource(UiR.string.conv_workspace_confirm))
            }
        },
        confirmButton = {
            TextButton(onClick = { select(path) }, enabled = !pending && path.isNotBlank() && path != directory) {
                Text(stringResource(UiR.string.conv_workspace_use))
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, enabled = !pending) { Text(stringResource(UiR.string.common_action_cancel)) }
        },
    )
}

/** 电脑只返回登记结果，等待期间不推算完成比例。 */
@Composable
private fun WorkspaceRegistrationProgress() {
    Row(
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        AppLoadingIndicator(Modifier.size(Dimensions.Progress))
        Text(stringResource(UiR.string.conv_workspace_registering), style = MaterialTheme.typography.bodyMedium)
    }
}
