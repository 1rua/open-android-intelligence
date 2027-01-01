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
    if (primarySurface && previous != id) {
        updateLayerStates(workspaceTransform = { it.copy(models = null, modelBusy = false, modelConversationId = null) })
    }
    clearWorkspaceErrorOnThreadChange()
    repository?.activeConversationChanged()
    if (!primarySurface) return
    quickControl.refreshQuickControlBinding(id)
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
    if (manualSelection || confirmedDraftModel?.first != id) confirmedDraftModel = null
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
        confirmedDraftModel = null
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
        else state.copy(models = repo.metadata.draftModels, modelBusy = repo.metadata.creatingDraft, modelConversationId = null)
    })
}

private fun RemoteRuntime.refreshDraftModels(repo: RemoteConversationRepository, sequence: Long): Job {
    val cached = repo.metadata.draftModels
    updateModelWorkspace(repo, null, sequence) {
        it.copy(models = cached, modelBusy = repo.metadata.creatingDraft, modelConversationId = null)
    }
    if (repo.metadata.hasDraftModelDirectory) return CompletableDeferred(Unit)
    val warm = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) { publishDraftModels(repo, sequence) }
    synchronized(stateLock) {
        // 关闭与预热可能交错，已过期的请求不得重新登记。
        if (ownsModelRequest(repo, null, sequence) && channel === repo.carrier.channel) draftModelWarm = warm
        else warm.cancel()
    }
    warm.start()
    return CompletableDeferred(Unit)
}

private suspend fun RemoteRuntime.publishDraftModels(repo: RemoteConversationRepository, sequence: Long) {
    val current = controller.value ?: return
    val epoch = current.state.value.draftEpoch
    runWorkspaceOperation(onFailure = { failure ->
        logRemoteRuntimeFailure("DRAFT_MODEL_PREWARM_FAILED", failure)
        if (ownsModelRequest(repo, null, sequence)) current.reportDraftCatalogFailure(epoch, errorCodeOf(failure))
    }) {
        val failure = repo.draftCreationFailure()
        if (failure != null) {
            if (ownsModelRequest(repo, null, sequence)) current.reportDraftCreationFailure(epoch, errorCodeOf(failure))
            return@runWorkspaceOperation
        }
        repo.prewarmDraftModels()
        if (repo.shouldWaitForAcpModels()) repo.metadata.awaitAvailableModels()
        if (showingDraft(repo)) updateModelWorkspace(repo, null, sequence) {
            it.copy(models = repo.metadata.draftModels, modelBusy = repo.metadata.creatingDraft)
        }
    }
}

private fun RemoteConversationRepository.shouldWaitForAcpModels(): Boolean =
    carrier is AcpSessionCarrier && !metadata.hasDraftModelDirectory && metadata.draftModels?.models.isNullOrEmpty()

internal fun RemoteRuntime.confirmDraftModel(active: AtomicReference<String?>, id: String, model: RemoteModelSelection) {
    updateLayerStates(workspaceTransform = { state ->
        if (activeThreadRef !== active || active.get() != id) state else {
            val catalog = state.models?.takeIf { state.modelConversationId == id }
            // 选择回执不代表目录已返回。只记住该会话的确认值，目录请求和手动改选仍可完成。
            if (catalog == null || state.modelBusy && pendingModelSelectionSequence != modelSequence.get()) {
                confirmedDraftModel = id to model
            }
            if (catalog == null) state else state.copy(models = catalog.copy(selected = model))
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
            updateModelWorkspace(repo, id, sequence) { it.copy(models = null, modelBusy = false, modelConversationId = null) }
            return@launch
        }
        refreshThreadModels(repo, id, sequence)
    }
}

private suspend fun RemoteRuntime.refreshThreadModels(repo: RemoteConversationRepository, id: String, sequence: Long) {
    val current = controller.value
    val navigation = current?.state?.value?.timelineRequestEpoch
    updateModelWorkspace(repo, id, sequence) { workspace ->
        // 只保留当前会话此前成功读取的目录，其他目录在发请求前即失效。
        workspace.copy(models = workspace.models.takeIf { workspace.modelConversationId == id }, modelBusy = true)
    }
    try {
        runWorkspaceOperation(onFailure = { failure ->
            logRemoteRuntimeFailure("MODEL_CATALOG_FAILED", failure)
            // 原生 DSH 重新读取会话投影失败时，旧目录不能代表本次连接的有效选择。
            if (repo.isNativeHarness) updateModelWorkspace(repo, id, sequence) {
                it.copy(models = null, modelConversationId = null)
            }
            if (current != null && navigation != null && ownsModelRequest(repo, id, sequence)) {
                current.reportThreadCatalogFailure(id, navigation, errorCodeOf(failure))
            }
        }) {
            val models = repo.modelCatalog(id)
            updateModelWorkspace(repo, id, sequence) {
                val confirmed = confirmedDraftModel?.takeIf { it.first == id }?.second
                confirmedDraftModel = null
                val current = confirmed?.takeIf { choice -> models.models.any { option -> option.key == choice.key } }
                it.copy(models = if (current == null) models else models.copy(selected = current), modelConversationId = id)
            }
        }
    } finally {
        finishModelRequest(repo, id, sequence)
    }
}

/** 弹出列表可能在导航期间仍收到旧点击，只有渲染该列表的目录还在生效才接受。 */
internal fun RemoteRuntime.selectComposerModel(catalog: RemoteModelCatalog?, selection: RemoteModelSelection) = synchronized(stateLock) {
    if (catalog == null || workspaceContext.value.models !== catalog) CompletableDeferred(Unit) else runtimeSelectModel(selection)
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
    val sequence = synchronized(stateLock) {
        val workspace = workspaceContext.value
        if (workspace.modelConversationId != id || workspace.models?.models?.none { it.key == selection.key } != false) null
        else beginModelRequest(repo, id, manualSelection = true)
    } ?: return CompletableDeferred(Unit)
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
