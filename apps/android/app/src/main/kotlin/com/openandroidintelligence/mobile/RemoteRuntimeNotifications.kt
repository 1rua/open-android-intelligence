package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.AndroidConnectionTrace
import com.openandroidintelligence.mobile.diagnostics.AndroidConnectionTrace.Lifecycle
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectReason
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.network.RemotePrefetchNetwork
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 标题来自同账号、同端点的会话目录，路由用的编码身份不作为展示标题。 */
internal fun RemoteRuntime.notificationTitle(target: ReplyNotificationTarget): String? {
    val account = agentConnection.value.account ?: return null
    if (target.profileId != profileId(account.origin) || target.accountId != account.accountId) return null

    val current = localWorkspace ?: return null
    if (!titleOwnerMatches(target, current.scope)) return null
    val title = NotificationTitle(target.conversationId, current.scope)
    val value = controller.value?.let(title::from)
        ?: assistantControllers.values.firstNotNullOfOrNull(title::from)
        ?: runWorkspaceOperation(onFailure = { failure ->
            logRemoteRuntimeFailure("NOTIFICATION_MIRROR_FAILED", failure)
            null
        }) { title.find(current.mirror.threads()) }
    return value?.takeIf { localWorkspace === current && agentConnection.value.account == account }
}

private fun titleOwnerMatches(target: ReplyNotificationTarget, owner: ConversationScope) =
    target.profileId == owner.profileId && target.accountId == owner.accountId &&
        (target.agentId == null || target.agentId == owner.gatewayId)

private class NotificationTitle(private val id: String, private val owner: ConversationScope) {
    private val decoded = runCatching { RemoteLocalIds.decode(id) }.getOrNull()

    private fun matches(candidate: String): Boolean {
        if (candidate == id || candidate == decoded) return true
        val value = runCatching { RemoteLocalIds.decode(candidate) }.getOrNull() ?: return false
        return value == id || value == decoded
    }

    fun find(threads: List<ConversationSummary>?): String? = threads?.firstOrNull { matches(it.id.value) }?.title
        ?.let { ContextInjectionFilter.sanitizeSummaryText(it) }?.takeIf(String::isNotBlank)

    fun from(controller: WorkbenchController): String? {
        if (controller.localConversationScope != owner) return null
        val state = controller.state.value
        if (state.activeThreadId?.let(::matches) == true) {
            ContextInjectionFilter.sanitizeSummaryText(state.activeThreadTitle).takeIf(String::isNotBlank)?.let { return it }
        }
        return find((state.threads as? Loadable.Ready)?.value)
    }
}

internal fun RemoteRuntime.refreshBackgroundWork(foregrounded: Boolean = false) = synchronized(backgroundOwnership) {
    val work = ownerActive && networkConnected && repository != null && agentConnection.value.account != null &&
        replyNotifications.enabled.value && replyNotifications.allowed.value &&
        hasActiveNotificationWork()
    if (foregrounded) keepAlive.onForegrounded(work) else keepAlive.update(work, foreground)
}

private fun RemoteRuntime.hasActiveNotificationWork(): Boolean =
    controller.value?.hasActiveWork?.value == true || assistantWorkspace?.hasActiveWork?.value == true ||
        nativeConversationNotifications.sessions.value.any {
            (it.status == NativeConversationStatus.QUEUED || it.status == NativeConversationStatus.RUNNING) &&
                it.target.agentId == workspaceContext.value.activeWorkspace?.let(::endpointId)
        }

internal fun RemoteRuntime.onConversationWorkChanged() {
    clientActivity.refresh()
    if (hasForegroundConversationWork()) historyPrefetch?.yieldToForeground()
    refreshBackgroundWork()
}

internal fun RemoteRuntime.observeBackgroundWork() {
    workObserver?.cancel()
    reconcileObserver?.cancel()
    synchronized(backgroundOwnership) { ownerActive = true }
    workObserver = scope.launch {
        val main = controller.value ?: return@launch
        val assistant = assistantWorkspace?.hasActiveWork ?: MutableStateFlow(false)
        combine(main.hasActiveWork, assistant) { _, _ -> Unit }.collect { onConversationWorkChanged() }
    }
    val activeRepo = repository
    val selectedKey = activeRepo?.workspace?.endpoint?.key ?: workspaceContext.value.activeWorkspace
    if (activeRepo != null && selectedKey != null && activeRepo.carrier.backend in setOf("harness", "codex")) {
        reconcileObserver = scope.launch {
            reconcileActiveNotifications(activeRepo, selectedKey)
            while (currentCoroutineContext().isActive) {
                delay(15_000L)
                reconcileActiveNotifications(activeRepo, selectedKey)
            }
        }
    }
}

internal suspend fun RemoteRuntime.reconcileActiveNotifications(repo: RemoteConversationRepository?, key: EndpointKey?) {
    if (repo == null || key == null || !canReconcile(repo, key)) return
    if (repo.carrier.backend !in setOf("harness", "codex")) return
    val targetAgent = endpointId(key)
    val due = nativeConversationNotifications.reconciliationRequests(targetAgent)
    for (request in due) {
        if (!currentCoroutineContext().isActive || !canReconcile(repo, key)) return
        runWorkspaceOperation(onFailure = { failure ->
            // 保留待核对状态，下一次重连或周期检查继续对账。
            android.util.Log.w("RemoteRuntime", "NOTIFICATION_RECONCILE_FAILED:" + failure.javaClass.simpleName)
            Unit
        }) {
            val snapshot = repo.fetchReconciliationSnapshot(request.session.target.conversationId)
            if (!canReconcile(repo, key)) return
            nativeConversationNotifications.reconcile(
                request,
                snapshot.activeGenerationId?.let { it to "running" },
                snapshot.messages,
                activityKnown = snapshot.activityKnown,
            )
        }
    }
}

private fun RemoteRuntime.canReconcile(repo: RemoteConversationRepository, key: EndpointKey) =
    networkConnected && repository === repo && repo.workspace.endpoint.key == key &&
        (workspaceContext.value.activeWorkspace ?: key) == key

internal fun RemoteRuntime.runtimeOnAppStarting() {
    historyPrefetch?.appVisible = true
    historyPrefetch?.yieldToForeground()
}

internal suspend fun RemoteRuntime.runtimeRunHistoryPrefetch(version: String, network: RemotePrefetchNetwork, conditions: () -> Boolean) =
    historyPrefetch?.run(version, network, conditions)

internal fun RemoteRuntime.allowsHistoryPrefetch(target: RemotePrefetchTarget): Boolean {
    val userWork = foreground || hasForegroundConversationWork() || hasForegroundSelectionWork()
    val sharing = standbyPrefetchChannel(target) != null
    if (accountRuntime.standbyActive.value && !sharing) return false
    return !userWork && permitsHistoryPrefetchTarget(agentConnection.value, target, sharing)
}

internal fun RemoteRuntime.standbyPrefetchChannel(target: RemotePrefetchTarget): RemoteRpcChannel? {
    if (!accountRuntime.standbyActive.value || hasPendingNetworkLoss()) return null
    val active = accountRuntime.account.value ?: return null
    if (active.epoch != target.accountEpoch || active.accountId != target.agent.accountId || active.origin != target.agent.origin.value) return null
    return channel?.takeIf { it.scope.hostDeviceId == target.agent.hostId && it.scope.accountId == active.accountId && it.scope.origin == active.origin }
}

private fun RemoteRuntime.hasForegroundSelectionWork() = activeOperationJob?.isActive == true ||
    startupRecoveryJob?.isActive == true || reconnectWorker.loop?.isActive == true

internal fun RemoteRuntime.hasForegroundConversationWork() = remotePhone?.hasActiveRequest == true ||
    assistantPresence.values.any { it.second } ||
    controller.value?.hasActiveWork?.value == true || assistantWorkspace?.hasActiveWork?.value == true ||
    nativeConversationNotifications.sessions.value.any { it.status in prefetchBlockingSessionStates }

internal fun RemoteRuntime.openPrefetchMirror(workspace: RemoteWorkspace) =
    EncryptedConversationMirror(context, conversationScope(workspace.endpoint.key), localDocumentKeyProvider)

/** 在触发生命周期回调时分配代次，与设置页共用权限快照的先后顺序。 */
internal fun RemoteRuntime.refreshRuntimeNotifications() {
    val generation = replyNotifications.beginPermissionCheck()
    notificationRefreshGeneration.updateAndGet { maxOf(it, generation) }
    scope.launch(Dispatchers.IO) {
        fun current() = isActive && notificationRefreshGeneration.get() == generation
        if (!current()) return@launch
        val snapshot = replyNotifications.readPermissionSnapshot()
        val applied = replyNotifications.applyPermissionSnapshot(generation, snapshot, ::current)
        // 系统查询和清理通知期间可能再次切换前后台，迟到结果不得刷新活跃通知。
        if (applied && current()) nativeConversationNotifications.refreshActive()
    }
}

internal fun RemoteRuntime.runtimeOnAppForegrounded() {
    AndroidConnectionTrace.lifecycle(Lifecycle.APP_FOREGROUND, channel?.scope?.generation ?: 0)
    onAppStarting()
    val resumed = clientActivity.visible()
    // 系统待命可在后台创建本运行时；只有真正进入前台后才允许执行通用冷启动恢复。
    prepareForUi()
    accountRuntime.refreshControlConnection()
    synchronized(backgroundOwnership) { foreground = true }
    remotePhone?.visibilityChanged(true)
    requestImmediateDataReconnect(ReconnectReason.APP_FOREGROUND)
    if (resumed) verifyForegroundConnection()
    refreshRuntimeNotifications()
    refreshBackgroundWork(foregrounded = true)
    val currentRepo = repository ?: return
    val currentSelected = workspaceContext.value.activeWorkspace ?: currentRepo.workspace.endpoint.key
    // 即使只是检查待核对状态也可能等待后台通知处理。切换仓储或工作区后放弃旧请求。
    scope.launch(Dispatchers.IO) {
        if (!canReconcile(currentRepo, currentSelected)) return@launch
        if (nativeConversationNotifications.hasPendingReconciliation()) {
            reconcileActiveNotifications(currentRepo, currentSelected)
        }
    }
}

internal fun RemoteRuntime.runtimeOnAppBackgrounded() {
    AndroidConnectionTrace.lifecycle(Lifecycle.APP_BACKGROUND, channel?.scope?.generation ?: 0)
    historyPrefetch?.appVisible = false
    refreshBackgroundWork()
    synchronized(backgroundOwnership) { foreground = false }
    remotePhone?.visibilityChanged(false)
    clientActivity.idle()
    refreshRuntimeNotifications()
}
