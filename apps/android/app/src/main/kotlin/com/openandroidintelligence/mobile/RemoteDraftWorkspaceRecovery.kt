package com.openandroidintelligence.mobile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.components.rejectedWorkspacePath
import com.openandroidintelligence.conversation.data.remote.AcpSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.state.WorkbenchCheckpoint
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.loadCheckpoint
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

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
        return runtime.controller.value === source && runtime.repository === repository &&
            runtime.channel === repository.carrier.channel && runtime.hotRepository?.isOnline == true &&
            !runtime.hasPendingNetworkLoss() && state.isDraftSession && !state.creatingThread &&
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
    if (pendingConversationCreation != null || submission?.creationClientId != null) return true
    if (threadId == null && (draft.isNotEmpty() || attachments.isNotEmpty())) return true
    return composerDrafts.any { it.threadId == null && (it.text.isNotEmpty() || it.attachments.isNotEmpty()) }
}

internal fun RemoteRuntime.rejectedDraft(controller: WorkbenchController, state: WorkbenchUiState): RejectedDraft? {
    if (!state.isDraftSession || !rejectedWorkspacePath(state.notice)) return null
    val repo = repository ?: return null
    if (repo.carrier !is AcpSessionCarrier) return null
    return RejectedDraft(controller, repo, state.draftVersion, state.timelineRequestEpoch, state.draft)
        .takeIf { it.isCurrent(this) }
}

internal fun RemoteRuntime.reopenDraft(source: RejectedDraft, path: String): Job =
    launchWorkspaceSelection { ticket, _ ->
        val account = accountRuntime.account.value ?: return@launchWorkspaceSelection
        val carrier = repository?.carrier as? AcpSessionCarrier ?: return@launchWorkspaceSelection
        if (!source.isCurrent(this)) return@launchWorkspaceSelection
        runWorkspaceOperation(onFailure = { failure ->
            if (ticket == switchGeneration.get() && source.isCurrent(this)) fail(failure)
        }) {
            val workspace = carrier.registerWorkspace(path)
            if (ticket != switchGeneration.get() || !source.isCurrent(this)) return@launchWorkspaceSelection
            if (account != accountRuntime.account.value) return@launchWorkspaceSelection
            if (workspace.path == source.directory) throw RemoteRpcException("WORKSPACE_PATH_DENIED")
            openWorkspaceDraft(account, workspace, ticket, source)
        }
    }

@Composable
internal fun DraftWorkspaceRecoveryDialog(runtime: RemoteRuntime, current: WorkbenchController) {
    var request by remember(current) { mutableStateOf<RejectedDraft?>(null) }
    LaunchedEffect(current) {
        current.state.map { Triple(it.notice, it.draftVersion, it.timelineRequestEpoch) }
            .distinctUntilChanged().collect {
                val state = current.state.value
                if (request?.isCurrent(runtime) == false) request = null
                if (rejectedWorkspacePath(state.notice) && request == null) {
                    request = runtime.rejectedDraft(current, state)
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
        scope.launch {
            runtime.reopenDraft(source, path).join()
            if (!source.isCurrent(runtime)) request = null
            failure = if (runtime.agentConnection.value.errorCode == DRAFT_CONFLICT) {
                UiR.string.conv_workspace_draft_conflict
            } else UiR.string.conv_workspace_failed
            pending = false
        }
    }
}

@Composable
private fun WorkspacePathDialog(
    directory: String, pending: Boolean, failure: Int?, dismiss: () -> Unit, select: (String) -> Unit,
) {
    var path by remember(directory) { mutableStateOf(directory) }
    AlertDialog(
        onDismissRequest = { if (!pending) dismiss() },
        title = { Text(stringResource(UiR.string.conv_workspace_change)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(UiR.string.conv_workspace_path_denied))
                OutlinedTextField(
                    value = path, onValueChange = { path = it }, singleLine = true, enabled = !pending,
                    modifier = Modifier.fillMaxWidth(), isError = failure != null,
                    label = { Text(stringResource(UiR.string.conv_workspace_path)) },
                )
                if (failure != null) Text(stringResource(failure))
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
