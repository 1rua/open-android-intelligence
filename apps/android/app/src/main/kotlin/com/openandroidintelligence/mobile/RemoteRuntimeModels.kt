package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal fun RemoteRuntime.onWorkspaceThreadChanged(active: AtomicReference<String?>, previous: String?, id: String?, primarySurface: Boolean) {
    if (activeThreadRef !== active) return
    clearWorkspaceErrorOnThreadChange()
    repository?.activeConversationChanged()
    if (!primarySurface) return
    quickControl.refreshQuickControlBinding(id)
    if (previous != id && workspaceContext.value.activeWorkspace?.backendId?.value == "harness") {
        updateLayerStates(workspaceTransform = { it.copy(models = null, modelBusy = false) })
    }
    refreshModels(id)
}

private fun RemoteRuntime.clearWorkspaceErrorOnThreadChange() {
    val connection = agentConnection.value
    if (connection.errorCode == null) return
    if (connection.phase == AgentConnectionPhase.CONNECTED || connection.phase == AgentConnectionPhase.CONNECTING ||
        hotRepository?.isOnline == true
    ) updateLayerStates(agentTransform = { it.copy(errorCode = null) })
}

private val RemoteConversationRepository.isNativeHarness: Boolean
    get() = workspace.endpoint.key.backendId.value == "harness"

internal fun RemoteRuntime.modelThreadId(repo: RemoteConversationRepository): String? =
    if (repo.isNativeHarness) activeThreadRef?.get() else controller.value?.state?.value?.activeThreadId

private fun RemoteRuntime.beginModelRequest(harness: RemoteConversationRepository?, id: String?): Long? = synchronized(stateLock) {
    if (harness != null && (repository !== harness || modelThreadId(harness) != id)) null
    else modelSequence.incrementAndGet()
}

private fun RemoteRuntime.ownsModelRequest(repo: RemoteConversationRepository, id: String?, sequence: Long): Boolean =
    repository === repo && modelSequence.get() == sequence && modelThreadId(repo) == id

private fun RemoteRuntime.updateModelWorkspace(
    repo: RemoteConversationRepository, id: String?, sequence: Long,
    transform: (WorkspaceContextState) -> WorkspaceContextState,
) = updateLayerStates(workspaceTransform = { if (ownsModelRequest(repo, id, sequence)) transform(it) else it })

private fun RemoteRuntime.acceptsModelRequest(
    repo: RemoteConversationRepository,
    harness: RemoteConversationRepository?,
    id: String?,
    sequence: Long,
): Boolean = (!repo.isNativeHarness && harness == null) || (repo === harness && ownsModelRequest(repo, id, sequence))

internal fun RemoteRuntime.runtimeRefreshModels(id: String?): Job {
    val harness = repository?.takeIf { it.isNativeHarness }
    val sequence = beginModelRequest(harness, id) ?: return CompletableDeferred(Unit)
    return scope.launch {
        val repo = repository ?: return@launch
        if (!acceptsModelRequest(repo, harness, id, sequence)) return@launch
        if (id == null) {
            if (repo.isNativeHarness) updateModelWorkspace(repo, id, sequence) { it.copy(models = null, modelBusy = false) }
            else updateLayerStates(workspaceTransform = { it.copy(models = null) })
            return@launch
        }
        if (repo.isNativeHarness) updateModelWorkspace(repo, id, sequence) { it.copy(modelBusy = true) }
        else updateLayerStates(workspaceTransform = { it.copy(modelBusy = true) })
        try {
            runWorkspaceOperation(onFailure = { failure ->
                android.util.Log.w("RemoteRuntime", "MODEL_CATALOG_FAILED:" + failure.javaClass.simpleName)
                // 元信息失败单独处理。原生 DSH 未确认当前选择时清除旧值。
                if (repo.isNativeHarness) updateModelWorkspace(repo, id, sequence) { it.copy(models = null) }
            }) {
                val models = repo.modelCatalog(id)
                updateModelWorkspace(repo, id, sequence) { it.copy(models = models) }
            }
        } finally {
            finishModelRequest(repo, id, sequence)
        }
    }
}

internal fun RemoteRuntime.runtimeSelectModel(selection: RemoteModelSelection): Job {
    val harness = repository?.takeIf { it.isNativeHarness }
    val harnessId = harness?.let(::modelThreadId)
    val sequence = beginModelRequest(harness, harnessId) ?: return CompletableDeferred(Unit)
    val start = if (harness != null) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT
    return scope.launch(start = start) {
        val repo = repository ?: return@launch
        val id = modelThreadId(repo) ?: return@launch
        if (harness != null && id != harnessId) return@launch
        if (!acceptsModelRequest(repo, harness, id, sequence)) return@launch
        if (repo.isNativeHarness) updateModelWorkspace(repo, id, sequence) { it.copy(modelBusy = true) }
        else updateLayerStates(workspaceTransform = { it.copy(modelBusy = true) })
        try {
            runWorkspaceOperation(onFailure = { failure ->
                modelSelectionFailed(repo, id, sequence, failure)
            }) {
                val confirmed = repo.selectModel(id, selection)
                updateModelWorkspace(repo, id, sequence) { it.copy(models = it.models?.copy(selected = confirmed)) }
            }
        } finally {
            finishModelRequest(repo, id, sequence)
        }
    }
}

private fun RemoteRuntime.modelSelectionFailed(repo: RemoteConversationRepository, id: String, sequence: Long, failure: Throwable) {
    if (!repo.isNativeHarness) return fail(failure)
    updateLayerStates(agentTransform = {
        if (ownsModelRequest(repo, id, sequence)) it.copy(errorCode = errorCodeOf(failure)) else it
    })
}

private fun RemoteRuntime.finishModelRequest(repo: RemoteConversationRepository, id: String, sequence: Long) {
    updateLayerStates(workspaceTransform = {
        val current = repository === repo && modelSequence.get() == sequence
        if (current && (!repo.isNativeHarness || modelThreadId(repo) == id)) it.copy(modelBusy = false) else it
    })
}
