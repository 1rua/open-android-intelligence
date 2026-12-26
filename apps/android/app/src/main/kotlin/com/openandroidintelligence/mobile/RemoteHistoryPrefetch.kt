package com.openandroidintelligence.mobile

import android.content.Context
import android.util.Log
import com.openandroidintelligence.conversation.data.remote.RemotePrefetchCatalog
import com.openandroidintelligence.conversation.data.remote.RemoteSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteSessionException
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.data.remote.readRecentHistoryForCache
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.RemotePrefetchNetwork
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull

/** 组合已选 Agent、只读通道与加密镜像。进入 Job 和提交缓存时使用同一份归属检查。 */
internal class RemoteHistoryPrefetch(
    context: Context,
    private val accountConnection: ProductionRemoteAccountConnection,
    private val carriers: (RemoteRpcChannel) -> List<RemoteSessionCarrier>,
    private val allowed: (RemotePrefetchTarget) -> Boolean,
    private val mirror: (RemoteWorkspace) -> EncryptedConversationMirror,
    private val batch: RemoteHistoryPrefetchBatch,
    private val standbyChannel: (RemotePrefetchTarget) -> RemoteRpcChannel?,
) {
    private val selection = RemoteHistoryPrefetchSelection(context)
    @Volatile var appVisible = false

    fun confirm(account: RemoteActiveAccount, agent: AgentKey) {
        if (accountConnection.account.value == account) selection.confirm(account, agent)
    }

    fun offlineSelection(account: RemoteActiveAccount, agent: AgentKey) = selection.clearIfDifferent(account, agent)
    fun clear() = selection.clear()
    fun yieldToForeground() = accountConnection.cancelHistoryPrefetch()

    suspend fun run(version: String, network: RemotePrefetchNetwork, conditions: () -> Boolean) {
        val account = accountConnection.currentHistoryPrefetchAccount() ?: return
        val target = selection.target(account)?.takeIf { it.version == version } ?: return
        val completed = withTimeoutOrNull(RemoteHistoryPrefetchBatch.BATCH_MILLIS) {
            val job = requireNotNull(coroutineContext[Job])
            val shared = standbyChannel(target)
            fun current() = job.isActive && conditions() && targetCurrent(account, target) && standbyChannel(target) === shared
            if (!current()) return@withTimeoutOrNull true
            accountConnection.withHistoryPrefetchClient(account, target.agent.hostId, network, shared, ::current) { channel, leaseCurrent ->
                val carrier = verifiedCarrier(channel, target.agent)
                batch.run(Source(target.agent, carrier, mirror, leaseCurrent), selection.position(target), leaseCurrent) { position ->
                    selection.savePosition(target, position)
                }
            }
            true
        }
        if (completed == null) Log.i("HistoryPrefetch", "HISTORY_PREFETCH_BUDGET_EXHAUSTED")
    }

    private fun targetCurrent(account: RemoteActiveAccount, target: RemotePrefetchTarget) =
        !appVisible && allowed(target) && accountConnection.currentHistoryPrefetchAccount() == account &&
            selection.target(account) == target

    private fun verifiedCarrier(channel: RemoteRpcChannel, agent: AgentKey): RemoteSessionCarrier {
        val owner = channel.scope
        check(owner.origin == agent.origin.value && owner.accountId == agent.accountId && owner.hostDeviceId == agent.hostId) {
            "HISTORY_PREFETCH_SCOPE_MISMATCH"
        }
        return carriers(channel).firstOrNull { it.backend == agent.backendId.value }
            ?: throw RemoteSessionException("REMOTE_BACKEND_UNAVAILABLE")
    }

    private class Source(
        private val agent: AgentKey,
        private val carrier: RemoteSessionCarrier,
        private val mirror: (RemoteWorkspace) -> EncryptedConversationMirror,
        private val stillCurrent: () -> Boolean,
    ) : RemoteHistoryPrefetchBatch.Source {
        private val catalog = RemotePrefetchCatalog(carrier)
        private var workspaces = emptyMap<String, RemoteWorkspace>()

        override suspend fun workspaceIds(): List<String> {
            workspaces = catalog.workspaces().filter { agent.matches(it.endpoint.key) }.associateBy { it.endpoint.key.workspaceId }
            return workspaces.keys.toList()
        }

        override suspend fun list(workspaceId: String, cursor: String?): RemotePrefetchPage {
            val page = catalog.sessions(workspaces.getValue(workspaceId), cursor)
            val summaries = page.items.map { item ->
                ConversationSummary(ConversationId(RemoteLocalIds.encode(item.id)),
                    ContextInjectionFilter.sanitizeSummaryText(item.title), item.updatedAt, item.archived)
            }
            return RemotePrefetchPage(summaries, page.nextCursor)
        }

        override suspend fun isCurrent(workspaceId: String, summary: ConversationSummary): Boolean = inMirror(workspaceId) {
            it.isPrefetchCurrent(summary.id.value, summary.updatedAt)
        }

        override suspend fun cache(workspaceId: String, summary: ConversationSummary) {
            val workspace = workspaces.getValue(workspaceId)
            val page = carrier.readRecentHistoryForCache(summary.id.value, workspace)
            if (stillCurrent()) inMirror(workspaceId) { it.commitPrefetchedRecent(summary, page, carrier.backend, stillCurrent) }
        }

        private suspend fun <T> inMirror(workspaceId: String, operation: suspend (EncryptedConversationMirror) -> T): T {
            val opened = mirror(workspaces.getValue(workspaceId))
            try { return operation(opened) } finally { opened.closeNativeStore() }
        }
    }
}

internal val prefetchBlockingSessionStates = setOf(NativeConversationStatus.QUEUED, NativeConversationStatus.RUNNING)

internal fun permitsHistoryPrefetchTarget(
    state: AgentConnectionState, target: RemotePrefetchTarget, sharingStandby: Boolean = false,
): Boolean =
    (state.phase in setOf(AgentConnectionPhase.DISCONNECTED, AgentConnectionPhase.OFFLINE) ||
        sharingStandby && state.phase == AgentConnectionPhase.CONNECTED) && !state.busy &&
        (state.account == null || state.account.epoch == target.accountEpoch) &&
        (state.activeAgent == null || state.activeAgent == target.agent) &&
        state.hosts.none { it.deviceId == target.agent.hostId && !it.online }
