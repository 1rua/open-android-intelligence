package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.runtime.RemoteDataConnectionClosure
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectReason
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 列表刷新和横幅重试共享恢复入口，在线时先确认原通道仍可达。 */
internal fun RemoteRuntime.refreshActiveConversationsInternal(): Job = synchronized(selectionRequestLock) {
    userSelectionJob?.takeUnless { it.isCompleted }?.let { return it }
    val target = currentRefreshTarget() ?: return recoverForConversationRefresh()
    activeConversationRefresh?.takeIf { (generation, job) ->
        generation == target.generation && !job.isCompleted
    }?.let { return it.second }
    scope.launch(start = CoroutineStart.LAZY) { refreshConversationsFor(target) }.also {
        activeConversationRefresh = target.generation to it
    }
}.also { it.start() }

private data class ConversationRefreshTarget(
    val generation: Long,
    val account: RemoteActiveAccount?,
    val workspace: EndpointKey?,
    val controller: WorkbenchController,
    val channel: RemoteRpcChannel,
)

private fun RemoteRuntime.currentRefreshTarget(): ConversationRefreshTarget? {
    val state = agentConnection.value
    val current = controller.value ?: return null
    val opened = channel ?: return null
    if (state.phase != AgentConnectionPhase.CONNECTED || repository?.carrier?.channel !== opened ||
        hotRepository?.isOnline != true || hasPendingNetworkLoss()
    ) return null
    return ConversationRefreshTarget(switchGeneration.get(), state.account, workspaceContext.value.activeWorkspace, current, opened)
}

private fun RemoteRuntime.ownsRefreshSelection(target: ConversationRefreshTarget) =
    switchGeneration.get() == target.generation && agentConnection.value.account == target.account &&
        workspaceContext.value.activeWorkspace == target.workspace && controller.value === target.controller

/** 休眠结束时旧仓储可能尚未收到关流通知。只检查原通道，用户切换后丢弃探测结果。 */
internal fun RemoteRuntime.verifyForegroundConnection() {
    val target = currentRefreshTarget() ?: return
    scope.launch {
        val started = workbenchElapsedRealtime()
        if (isReusableChannel(target.channel)) return@launch
        synchronized(selectionRequestLock) {
            if (!foreground || currentRefreshTarget() != target || userSelectionJob?.isCompleted == false) return@synchronized
            // 即使此时网络或预取仍阻止重连，也要先退役旧通道，让之后的恢复信号能接管。
            handleDataConnectionClosure(RemoteDataConnectionClosure(target.channel.scope, "CONNECTION_FAILED"),
                started, resumeForeground = true)
        }
    }
}

private fun RemoteRuntime.markUnreachable(target: ConversationRefreshTarget, started: Long) {
    val reason = "CONNECTION_FAILED"
    noteWorkbenchDataLoss(target.channel, reason, started)
    target.controller.setRemoteConversationOnline(false, recoveryWindow(reason))
}

private suspend fun RemoteRuntime.refreshConversationsFor(target: ConversationRefreshTarget) {
    clientActivity.refresh()
    val probeStartedAtMs = workbenchElapsedRealtime()
    val reachable = target.channel.confirmReachable()
    val work = synchronized(selectionRequestLock) {
        // 探测期间的用户切换优先；迟到的探测结果只能操作原选择。
        if (!ownsRefreshSelection(target)) return
        if (currentRefreshTarget() != target) {
            return@synchronized listOf(recoverForConversationRefresh())
        }
        if (!reachable) {
            markUnreachable(target, probeStartedAtMs)
            return@synchronized listOf(recoverForConversationRefresh())
        }
        listOfNotNull(target.controller.startThreadRefresh(), hydrateWorkspaces(force = true))
    }
    work.forEach { it.join() }
}

private fun RemoteRuntime.recoverForConversationRefresh() =
    reconnectInPlaceInternal(ReconnectReason.MANUAL_REFRESH, forceClientControl = false)
