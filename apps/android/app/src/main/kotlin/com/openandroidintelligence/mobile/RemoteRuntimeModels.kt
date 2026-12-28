package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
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
    if (id != null && previous != id && workspaceContext.value.activeWorkspace?.backendId?.value == "harness") {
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

// 线程回调早于部分界面状态发布。三种载体都以工作区正在持有的会话为准。
internal fun RemoteRuntime.modelThreadId(repo: RemoteConversationRepository): String? =
    if (repository === repo) activeThreadRef?.get() else null

private fun RemoteRuntime.beginModelRequest(
    repo: RemoteConversationRepository, id: String?, manualSelection: Boolean = false,
): Long? = synchronized(stateLock) {
    if (repository !== repo || modelThreadId(repo) != id) return@synchronized null
    modelSequence.incrementAndGet().also { sequence ->
        if (manualSelection) pendingModelSelectionSequence = sequence
    }
}

private fun RemoteRuntime.ownsModelRequest(repo: RemoteConversationRepository, id: String?, sequence: Long): Boolean =
    repository === repo && modelSequence.get() == sequence && modelThreadId(repo) == id

private fun RemoteRuntime.updateModelWorkspace(
    repo: RemoteConversationRepository, id: String?, sequence: Long,
    transform: (WorkspaceContextState) -> WorkspaceContextState,
) = updateLayerStates(workspaceTransform = { if (ownsModelRequest(repo, id, sequence)) transform(it) else it })

private fun RemoteRuntime.showingDraft(repo: RemoteConversationRepository) =
    repository === repo && activeThreadRef?.get() == null && controller.value?.state?.value?.isDraftSession == true

/** 先让旧请求失去发布权，再在锁外取消，防止旧任务重入覆盖新请求。 */
internal fun RemoteRuntime.retireModelRequests() {
    val previous = synchronized(stateLock) {
        modelSequence.incrementAndGet()
        draftModelWarm.also { draftModelWarm = null }
    }
    previous?.cancel()
}

/** 创建占用权限与模型控件，失败回到同一份草稿时同步解锁。 */
internal fun RemoteRuntime.refreshDraftSelection(active: AtomicReference<String?>) {
    val repo = repository ?: return
    if (activeThreadRef !== active || !showingDraft(repo)) return
    quickControl.refreshQuickControlBinding(null)
    updateLayerStates(workspaceTransform = { state ->
        if (!showingDraft(repo)) state
        else state.copy(models = repo.metadata.draftModels, modelBusy = repo.metadata.creatingDraft)
    })
}

private fun RemoteRuntime.refreshDraftModels(repo: RemoteConversationRepository, sequence: Long): Job {
    val cached = repo.metadata.draftModels
    updateModelWorkspace(repo, null, sequence) { it.copy(models = cached, modelBusy = repo.metadata.creatingDraft) }
    if (repo.metadata.hasDraftModelDirectory) return CompletableDeferred(Unit)
    val warm = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        runWorkspaceOperation(onFailure = { failure -> logRemoteRuntimeFailure("DRAFT_MODEL_PREWARM_FAILED", failure) }) {
            repo.prewarmDraftModels()
            if (repo.carrier is AcpSessionCarrier && repo.metadata.draftModels?.models.isNullOrEmpty()) {
                repo.metadata.awaitAvailableModels()
            }
            if (showingDraft(repo)) updateModelWorkspace(repo, null, sequence) {
                it.copy(models = repo.metadata.draftModels, modelBusy = repo.metadata.creatingDraft)
            }
        }
    }
    synchronized(stateLock) {
        // 关闭与预热可能交错，已过期的请求不得重新登记。
        if (ownsModelRequest(repo, null, sequence) && channel === repo.carrier.channel) draftModelWarm = warm
        else warm.cancel()
    }
    warm.start()
    return CompletableDeferred(Unit)
}

internal fun RemoteRuntime.confirmDraftModel(active: AtomicReference<String?>, id: String, model: RemoteModelSelection) {
    updateLayerStates(workspaceTransform = { state ->
        if (activeThreadRef !== active || active.get() != id) state else {
            // 晚到的预选回执只更新当前已确认模型，正在等待的手动点选仍可发布成功或失败。
            val selecting = pendingModelSelectionSequence == modelSequence.get()
            if (!selecting) modelSequence.incrementAndGet()
            val models = state.models ?: repository?.metadata?.draftModels
            state.copy(models = models?.copy(selected = model), modelBusy = selecting && state.modelBusy)
        }
    })
}

internal fun RemoteRuntime.runtimeRefreshModels(id: String?): Job {
    val repo = repository ?: return CompletableDeferred(Unit)
    val sequence = beginModelRequest(repo, id) ?: return CompletableDeferred(Unit)
    val previous = synchronized(stateLock) {
        if (!ownsModelRequest(repo, id, sequence)) return CompletableDeferred(Unit)
        draftModelWarm.also { draftModelWarm = null }
    }
    previous?.cancel()
    if (id == null && showingDraft(repo)) return refreshDraftModels(repo, sequence)
    return scope.launch {
        if (!ownsModelRequest(repo, id, sequence)) return@launch
        if (id == null) {
            updateModelWorkspace(repo, id, sequence) { it.copy(models = null, modelBusy = false) }
            return@launch
        }
        updateModelWorkspace(repo, id, sequence) { it.copy(modelBusy = true) }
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
    val current = repository
    if (controller.value?.state?.value?.isDraftSession == true && activeThreadRef?.get() == null) {
        val metadata = current?.metadata ?: cachedDraftMetadata() ?: return CompletableDeferred(Unit)
        metadata.selectDraftModel(selection)
        updateLayerStates(workspaceTransform = {
            if (cachedDraftMetadata() === metadata) it.copy(models = metadata.draftModels, modelBusy = metadata.creatingDraft) else it
        })
        return CompletableDeferred(Unit)
    }
    return current?.let { selectThreadModel(it, selection) } ?: CompletableDeferred(Unit)
}

private fun RemoteRuntime.selectThreadModel(repo: RemoteConversationRepository, selection: RemoteModelSelection): Job {
    val id = modelThreadId(repo) ?: return CompletableDeferred(Unit)
    val sequence = beginModelRequest(repo, id, manualSelection = true) ?: return CompletableDeferred(Unit)
    val start = if (repo.isNativeHarness) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT
    return scope.launch(start = start) {
        if (!ownsModelRequest(repo, id, sequence)) return@launch
        updateModelWorkspace(repo, id, sequence) { it.copy(modelBusy = true) }
        runWorkspaceOperation(onFailure = { failure ->
            modelSelectionFailed(repo, id, sequence, failure)
        }) {
            val confirmed = repo.selectModel(id, selection)
            updateModelWorkspace(repo, id, sequence) { it.copy(models = it.models?.copy(selected = confirmed)) }
        }
    }.also { request ->
        // 尚未开始就被取消的点选也要清除等待状态。
        request.invokeOnCompletion { finishModelRequest(repo, id, sequence) }
    }
}

private fun RemoteRuntime.modelSelectionFailed(repo: RemoteConversationRepository, id: String, sequence: Long, failure: Throwable) {
    // 在发布错误的同一把锁内核对请求归属，避免旧请求的错误出现在新会话。
    updateLayerStates(agentTransform = {
        if (ownsModelRequest(repo, id, sequence)) it.copy(errorCode = errorCodeOf(failure)) else it
    })
}

private fun RemoteRuntime.finishModelRequest(repo: RemoteConversationRepository, id: String, sequence: Long) {
    updateModelWorkspace(repo, id, sequence) {
        if (pendingModelSelectionSequence == sequence) pendingModelSelectionSequence = null
        it.copy(modelBusy = false)
    }
}
