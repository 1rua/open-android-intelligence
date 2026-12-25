package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.CloseReason
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal suspend fun RemoteRuntime.detachOnlineWorkspaceInPlace(nextHealth: StreamHealth) {
    clearChannelTransport()
    quickControl.clearQuickControlBinding()
    hotRepository?.detachOnline(nextHealth)
    hotAttachments?.detach()
    hotMediaSource?.detach()
    hotCatalog?.detach()
    mutableController.value?.setRemoteConversationOnline(false)
    ownerConversationScope?.let { nativeConversationNotifications.disconnectEndpoint(it.profileId, it.accountId, it.gatewayId) }
    retireOnlineHandlesOnly()
    refreshBackgroundWork()
}

internal suspend fun RemoteRuntime.retireOnlineHandlesOnly() {
    val cleanup = RemoteWorkspaceCleanup()
    quickControl.clearQuickControlBinding()
    retireModelRequests()
    val oldObserver = reconcileObserver.also { reconcileObserver = null }
    cleanup.close { oldObserver?.cancelAndJoin() }
    hotCatalog?.detach()
    val oldMedia = ownerMediaSource.also { ownerMediaSource = null }
    cleanup.close { oldMedia?.close() }
    val oldSurfaces = synchronized(assistantSurfaceLock) {
        surfaceRepository = null
        assistantControllers.values.forEach { it.setRemoteConversationOnline(false) }
        assistantSurfaces.values.mapNotNull { surface ->
            surface.repo.detachOnline()
            surface.catalog.detach()
            surface.online.also { surface.online = null }
        }
    }
    val oldRepository = repository
    repository = null
    mutableAssistantVersion.update { it + 1 }
    oldSurfaces.forEach { surface -> cleanup.close { surface.close() } }
    cleanup.close { oldRepository?.close() }
    cleanup.throwIfFailed()
}

/** 退役连接时即使旧句柄关闭失败，也尝试完成剩余清理并保留取消信号。 */
internal suspend fun RemoteRuntime.retireDataConnectionForRecovery(code: String, closeReason: CloseReason? = null) {
    withContext(NonCancellable) {
        val cleanup = RemoteWorkspaceCleanup()
        cleanup.close { detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING) }
        cleanup.close { closeChannelOnly(closeReason = closeReason) }
        cleanup.logFailureOrThrowCancellation(code)
    }
    currentCoroutineContext().ensureActive()
}

internal fun RemoteRuntime.attachAssistantSurfaces(
    repository: RemoteConversationRepository,
    mirror: EncryptedConversationMirror,
    media: EncryptedHistoryMediaCache,
) {
    val attached = synchronized(assistantSurfaceLock) {
        surfaceRepository = repository
        assistantSurfaces.mapNotNull { (token, surface) ->
            val controller = assistantControllers[token] ?: return@mapNotNull null
            val repo = repository.openSurface(surface.active::get)
            surface.online = repo
            surface.catalog.attach(repo.commandCatalog)
            surface.repo.attachOnline(MirroredConversationRepository(repo, mirror, media, eventCommitsByDelegate = true))
            controller.applyOnlineCapabilities(repo.capabilities)
            controller
        }
    }
    // 先换掉底层通道再按原对话重开 follow，原稿与已显示的消息仍由同一个控制器持有。
    attached.forEach(WorkbenchController::retryTimeline)
    mutableAssistantVersion.update { it + 1 }
}

/** 关闭当前工作区控制器与镜像上下文，但保留底层 Host 通道以供同 Agent/同 Host 复用。 */
internal suspend fun RemoteRuntime.retireWorkspaceContextKeepingChannel(onDetached: () -> Unit = {}) {
    mainSessionDiagnostics?.retire()
    withContext(NonCancellable) {
        quickControl.clearQuickControlBinding()
        val cleanup = RemoteWorkspaceCleanup()
        retireModelRequests()
        val main = controller.value
        val retiringLocal = localWorkspace
        localWorkspace = null
        val retiringAssistantWorkspace = detachWorkspaceForRetirement(main)
        val retiringRepository = repository
        repository = null
        // 界面已与旧仓储断开。等待远端关流前即可发布目标工作区的本地草稿。
        cleanup.close { onDetached() }
        stopRetiringWorkspaceObservers(retiringLocal, cleanup)
        retireWorkspaceAssistants(retiringAssistantWorkspace, cleanup)
        releaseWorkspaceHandles(main, retiringLocal?.owner, retiringRepository, cleanup)
        cleanup.throwIfFailed()
    }
    currentCoroutineContext().ensureActive()
}

private fun RemoteRuntime.detachWorkspaceForRetirement(main: WorkbenchController?): AssistantConversationWorkspace? {
    val retiring = synchronized(assistantSurfaceLock) {
        assistantWorkspace.also {
            assistantWorkspace = null
            assistantIdentity = null
            surfaceRepository = null
        }
    }
    mutableAssistantVersion.update { it + 1 }
    main?.setRemoteConversationOnline(false, 0L)
    assistantControllers.values.forEach { it.setRemoteConversationOnline(false) }
    hotRepository?.detachOnline(StreamHealth.IDLE)
    hotAttachments?.detach()
    hotMediaSource?.detach()
    hotCatalog?.detach()
    workspaceHydration.clearFreshness()
    return retiring
}

private suspend fun RemoteRuntime.stopRetiringWorkspaceObservers(local: LocalWorkspaceHandles?, cleanup: RemoteWorkspaceCleanup) {
    cleanup.close { ownerMediaSource?.close() }
    ownerMediaSource = null
    cleanup.close { local?.media?.retireConnection() }
    local?.scope?.let { nativeConversationNotifications.disconnectEndpoint(it.profileId, it.accountId, it.gatewayId) }
    synchronized(backgroundOwnership) {
        ownerActive = false
        keepAlive.stop()
    }
    workObserver?.cancelAndJoin()
    workObserver = null
    reconcileObserver?.cancelAndJoin()
    reconcileObserver = null
}

private suspend fun RemoteRuntime.retireWorkspaceAssistants(workspace: AssistantConversationWorkspace?, cleanup: RemoteWorkspaceCleanup) {
    // 助手借用主工作台的镜像，先等待助手完成在途发送的收尾。
    cleanup.close { workspace?.closeAndAwait() }
    assistantControllers.values.forEach { assistant -> cleanup.close { assistant.closeAndAwait() } }
    assistantControllers.clear()
    val surfaces = synchronized(assistantSurfaceLock) {
        assistantSurfaces.values.toList().also { assistantSurfaces.clear() }
    }
    surfaces.forEach { surface ->
        surface.repo.detachOnline(StreamHealth.IDLE)
        surface.catalog.detach()
        cleanup.close { surface.online?.close() }
    }
    assistantWrappers.values.forEach { wrapper -> cleanup.close { wrapper.close(scope).join() } }
    assistantWrappers.clear()
}

private suspend fun RemoteRuntime.releaseWorkspaceHandles(
    main: WorkbenchController?, owner: Job?, retiring: RemoteConversationRepository?, cleanup: RemoteWorkspaceCleanup,
) {
    // 先停远端事件，工作台随后关闭共用的本地镜像。
    cleanup.close { retiring?.close() }
    cleanup.close { main?.closeAndAwait() }
    owner?.cancelAndJoin()
    swappableWorkspace = null
    cleanup.close { ownerAttachmentDraftState?.close() }
    ownerAttachmentDraftState = null
    synchronized(assistantHandoffLock) {
        preparedHandoffs.values.forEach { it.expiryJob?.cancel() }
        preparedHandoffs.clear()
        handoffReceivers.clear()
    }
    mutableAssistantVersion.update { it + 1 }
}

internal suspend fun RemoteRuntime.closeChannelOnly(reason: String? = null, closeReason: CloseReason? = null) {
    workspaceMetadata.clear()
    quickControl.clearQuickControlBinding()
    activeCarriers = emptyList()
    workspaceHydration.clearFreshness()
    val oldChannel = synchronized(stateLock) {
        remotePhone?.channelChanged(null)
        channel.also { channel = null }
    }
    retireModelRequests()
    // 仅为同一登录、宿主和双端指纹的重连保留内存记录，其他身份由各自的加密记录恢复。
    val owner = assistantIdentity?.takeIf {
        it.account == accountRuntime.account.value && it.endpoint.hostId == oldChannel?.scope?.hostDeviceId
    }
    pendingDrafts.keys.removeIf { entry ->
        owner == null || entry.account != owner.account || entry.endpoint.hostId != owner.endpoint.hostId ||
            entry.clientFingerprint != owner.clientFingerprint || entry.hostFingerprint != owner.hostFingerprint
    }
    if (closeReason != null) connectionTrace.closeRequested(oldChannel, closeReason)
    clearChannelTransport()
    oldChannel?.close()
    if (oldChannel != null) diagnostics?.disconnected(reason)
}

/** 仅在退出登录、认证失败或重登替换时清空工作台控制器与全部通道。 */
internal suspend fun RemoteRuntime.retireAllAndClearController() {
    mainSessionDiagnostics?.retire(clearSelection = true)
    val cleanup = RemoteWorkspaceCleanup()
    try {
        cleanup.close { retireWorkspaceContextKeepingChannel() }
    } finally {
        // 认证终态必须先撤掉控制器，关闭部分句柄失败也要尝试退役通道。
        mutableController.value = null
        pendingDrafts.clear()
        cleanup.close { closeChannelOnly() }
        handledNetworkLossEpoch.updateAndGet { maxOf(it, networkLossEpoch.get()) }
    }
    cleanup.throwIfFailed()
}
