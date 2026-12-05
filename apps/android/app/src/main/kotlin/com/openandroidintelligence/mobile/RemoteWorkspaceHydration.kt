package com.openandroidintelligence.mobile

import android.util.Log
import com.openandroidintelligence.conversation.data.remote.RemoteSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 水合任务拥有代次和刷新窗口。连接快照和断网判断只读取现有字段，不能获取运行时锁。 */
internal class RemoteWorkspaceHydration(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val agentConnection: StateFlow<AgentConnectionState>,
    private val workspaceContext: StateFlow<WorkspaceContextState>,
    private val connectionSnapshot: () -> ConnectionSnapshot,
    private val hasPendingNetworkLoss: () -> Boolean,
    private val publishWorkspace: ((WorkspaceContextState) -> WorkspaceContextState) -> Unit,
    private val loadCachedWorkspaces: (AgentKey) -> List<RemoteWorkspace>,
    private val loadCachedSessions: (List<RemoteWorkspace>) -> Map<EndpointKey, Loadable<List<ConversationSummary>>>,
    private val loadOrganizations: suspend (List<RemoteWorkspace>) -> Map<EndpointKey, ConversationOrganization>,
    private val persistWorkspaces: (AgentKey, List<RemoteWorkspace>, () -> Boolean) -> Boolean,
    private val errorCodeOf: (Throwable) -> String,
) {
    data class ConnectionSnapshot(val channel: RemoteRpcChannel?, val carriers: List<RemoteSessionCarrier>)

    private data class Target(
        val agentKey: AgentKey,
        val channel: RemoteRpcChannel?,
        val carrier: RemoteSessionCarrier?,
    ) {
        fun matches(other: Target): Boolean =
            agentKey == other.agentKey && channel === other.channel && carrier === other.carrier
    }

    private class Request(val target: Target)
    private data class Running(val request: Request, val job: Job)
    private data class Freshness(val target: Target, val completedAtMs: Long)
    private data class CachedCatalog(
        val hasWorkspaces: Boolean,
        val organizations: Map<EndpointKey, ConversationOrganization>,
    )

    private val controlLock = Any()
    @Volatile private var running: Running? = null
    @Volatile private var freshness: Freshness? = null

    /** 摘除旧任务后由调用方在锁外取消或等待它结束。 */
    fun invalidate(): Job? = synchronized(controlLock) {
        running.also { running = null }?.job
    }

    fun clearFreshness() {
        freshness = null
    }

    fun hydrate(force: Boolean = false): Job {
        val now = if (force) 0L else clock()
        val (previous, next) = synchronized(controlLock) {
            val target = captureTarget() ?: return CompletableDeferred(Unit)
            if (!force && isFresh(target, now)) return CompletableDeferred(Unit)
            val active = running
            if (!force && active?.canReuse(target) == true) return active.job

            val previous = active?.job?.takeUnless { it.isCompleted }
            val request = Request(target)
            val created = scope.launch(start = CoroutineStart.LAZY) {
                previous?.cancelAndJoin()
                hydrateRequest(request)
            }
            running = Running(request, created)
            created.invokeOnCompletion { clearFinishedRequest(request) }
            previous to created
        }
        previous?.cancel()
        next.start()
        return next
    }

    private fun clearFinishedRequest(request: Request) {
        synchronized(controlLock) {
            if (running?.request === request) running = null
        }
    }

    private fun Running.canReuse(target: Target): Boolean =
        request.target.matches(target) && !job.isCompleted && !job.isCancelled

    private fun captureTarget(): Target? {
        val agent = agentConnection.value.activeAgent ?: return null
        val snapshot = connectionSnapshot()
        return Target(agent, snapshot.channel, snapshot.carrierFor(agent))
    }

    private fun ConnectionSnapshot.carrierFor(agent: AgentKey): RemoteSessionCarrier? {
        val connectionScope = channel?.scope ?: return null
        if (connectionScope.hostDeviceId != agent.hostId || connectionScope.accountId != agent.accountId ||
            connectionScope.origin != agent.origin.value
        ) return null
        return carriers.firstOrNull { it.channel === channel && it.backend == agent.backendId.value }
    }

    private fun isFresh(target: Target, now: Long): Boolean {
        val previous = freshness ?: return false
        val workspace = workspaceContext.value
        return previous.target.matches(target) && workspace.agentKey == target.agentKey &&
            workspace.catalogPhase == WorkspaceCatalogPhase.READY && !hasPendingNetworkLoss() &&
            previous.completedAtMs > 0L && now - previous.completedAtMs in 0L until STALE_WINDOW_MS
    }

    private fun isCurrent(request: Request, online: Boolean = false): Boolean {
        val target = request.target
        val snapshot = connectionSnapshot()
        if (snapshot.channel !== target.channel) return false
        if (online && !canUseCarrier(target, snapshot)) return false
        val active = running ?: return false
        return active.request === request && active.job.isActive && agentConnection.value.activeAgent == target.agentKey
    }

    private fun canUseCarrier(target: Target, snapshot: ConnectionSnapshot): Boolean =
        target.carrier != null && snapshot.carriers.any { it === target.carrier } && !hasPendingNetworkLoss()

    private fun publishIfCurrent(
        request: Request,
        online: Boolean = false,
        transform: (WorkspaceContextState) -> WorkspaceContextState,
    ) {
        if (!isCurrent(request, online)) return
        publishWorkspace { current ->
            // 发布方在状态锁内应用转换，此时再次校验，防止等待锁期间换代。
            if (current.agentKey == request.target.agentKey && isCurrent(request, online)) transform(current) else current
        }
    }

    private suspend fun hydrateRequest(request: Request) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent(request)) return
        val cached = restoreCachedCatalog(request) ?: return
        val carrier = request.target.carrier
        if (carrier == null || !isCurrent(request, online = true)) {
            publishOfflineCatalog(request, cached)
            return
        }
        refreshOnlineCatalog(request, carrier)
    }

    private suspend fun restoreCachedCatalog(request: Request): CachedCatalog? {
        val agent = request.target.agentKey
        val cached = loadCachedWorkspaces(agent)
        val snapshot = workspaceContext.value.takeIf { it.agentKey == agent } ?: return null
        val effective = snapshot.workspaces.ifEmpty { cached }
        val organizations = loadOrganizations(effective)
        currentCoroutineContext().ensureActive()
        if (!isCurrent(request)) return null
        val latest = workspaceContext.value.takeIf { it.agentKey == agent } ?: return null
        val missing = effective.filterNot { it.endpoint.key in latest.sessionsByWorkspace }
        if (missing.isNotEmpty() || (cached.isNotEmpty() && latest.workspaces.isEmpty())) {
            val sessions = if (missing.isEmpty()) emptyMap() else withContext(Dispatchers.IO) { loadCachedSessions(missing) }
            currentCoroutineContext().ensureActive()
            publishIfCurrent(request) { current -> mergeCachedCatalog(current, cached, sessions, organizations) }
        }
        return CachedCatalog(effective.isNotEmpty(), organizations)
    }

    private fun mergeCachedCatalog(
        current: WorkspaceContextState,
        cached: List<RemoteWorkspace>,
        sessions: Map<EndpointKey, Loadable<List<ConversationSummary>>>,
        organizations: Map<EndpointKey, ConversationOrganization>,
    ): WorkspaceContextState {
        val workspaces = current.workspaces.ifEmpty { cached }
        val phase = if (workspaces.isNotEmpty() && current.catalogPhase == WorkspaceCatalogPhase.IDLE) {
            WorkspaceCatalogPhase.READY
        } else current.catalogPhase
        return current.copy(
            workspaces = workspaces,
            catalogPhase = phase,
            sessionsByWorkspace = sessions + current.sessionsByWorkspace,
            organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, organizations),
        )
    }

    private fun publishOfflineCatalog(request: Request, cached: CachedCatalog) {
        if (!cached.hasWorkspaces) return
        publishIfCurrent(request) { current ->
            current.copy(
                catalogPhase = WorkspaceCatalogPhase.READY,
                organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, cached.organizations),
            )
        }
    }

    private suspend fun refreshOnlineCatalog(request: Request, carrier: RemoteSessionCarrier) {
        markLoading(request)
        withHydrationFailure(onFailure = { publishCatalogFailure(request, it) }) {
            if (!isCurrent(request, online = true)) return@withHydrationFailure
            val workspaces = fetchWorkspaces(request.target.agentKey, carrier)
            currentCoroutineContext().ensureActive()
            if (!isCurrent(request, online = true)) return@withHydrationFailure
            val stored = persistWorkspaces(request.target.agentKey, workspaces) { isCurrent(request, online = true) }
            if (!stored) return@withHydrationFailure
            val sessions = fetchWorkspaceSessions(request, carrier, workspaces) ?: return@withHydrationFailure
            val organizations = loadOrganizations(workspaces)
            currentCoroutineContext().ensureActive()
            publishIfCurrent(request, online = true) { current ->
                freshness = Freshness(request.target, clock())
                current.copy(
                    workspaces = workspaces,
                    catalogPhase = WorkspaceCatalogPhase.READY,
                    catalogErrorCode = null,
                    sessionsByWorkspace = sessions,
                    organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, organizations),
                )
            }
        }
    }

    private fun markLoading(request: Request) {
        if (!workspaceContext.value.needsLoading()) return
        publishIfCurrent(request, online = true) { current ->
            if (current.needsLoading()) current.copy(catalogPhase = WorkspaceCatalogPhase.LOADING, catalogErrorCode = null)
            else current
        }
    }

    private fun WorkspaceContextState.needsLoading(): Boolean =
        workspaces.isEmpty() || catalogPhase != WorkspaceCatalogPhase.READY

    private fun publishCatalogFailure(request: Request, failure: Throwable) {
        publishIfCurrent(request, online = true) { current ->
            current.copy(catalogPhase = WorkspaceCatalogPhase.FAILED, catalogErrorCode = errorCodeOf(failure))
        }
    }

    private suspend fun fetchWorkspaces(agent: AgentKey, carrier: RemoteSessionCarrier): List<RemoteWorkspace> {
        val connection = agentConnection.value
        val hostName = connection.activeHostName ?: connection.hosts.firstOrNull { it.deviceId == agent.hostId }?.name
        return carrier.workspaces().withHostNames(hostName, carrier.backend)
    }

    private suspend fun fetchWorkspaceSessions(
        request: Request,
        carrier: RemoteSessionCarrier,
        workspaces: List<RemoteWorkspace>,
    ): Map<EndpointKey, Loadable<List<ConversationSummary>>>? {
        val sessions = linkedMapOf<EndpointKey, Loadable<List<ConversationSummary>>>()
        for (workspace in workspaces) {
            currentCoroutineContext().ensureActive()
            if (!isCurrent(request, online = true)) return null
            val key = workspace.endpoint.key
            sessions[key] = withHydrationFailure(onFailure = { sessionFallback(key, it) }) {
                Loadable.Ready(fetchAllWorkspaceSessions(carrier, workspace))
            }
        }
        return sessions
    }

    private fun sessionFallback(key: EndpointKey, failure: Throwable): Loadable<List<ConversationSummary>> {
        val code = errorCodeOf(failure)
        val fallback = workspaceContext.value.sessionsByWorkspace[key]
        if (fallback is Loadable.Ready) {
            Log.w("RemoteRuntime", "WORKSPACE_HYDRATION_SESSIONS_FALLBACK: $code")
            return fallback
        }
        return Loadable.Failed(code)
    }

    private suspend fun fetchAllWorkspaceSessions(
        carrier: RemoteSessionCarrier,
        workspace: RemoteWorkspace,
    ): List<ConversationSummary> {
        val merged = linkedMapOf<String, ConversationSummary>()
        val seenCursors = hashSetOf<String>()
        var cursor: String? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = carrier.sessions(workspace, PageRequest(cursor = cursor))
            page.items.forEach { item ->
                val encodedId = RemoteLocalIds.encode(item.id)
                merged[encodedId] = ConversationSummary(
                    id = ConversationId(encodedId),
                    title = ContextInjectionFilter.sanitizeSummaryText(item.title),
                    updatedAt = item.updatedAt,
                    archived = item.archived,
                )
            }
            val next = page.nextCursor?.takeIf { it.isNotBlank() } ?: break
            if (!seenCursors.add(next)) break
            cursor = next
        }
        return merged.values.toList()
    }

    private suspend fun <T> withHydrationFailure(onFailure: (Throwable) -> T, operation: suspend () -> T): T =
        runWorkspaceOperation(onFailure = { failure ->
            // 操作超时可以降级，任务取消时仍需传播取消。
            currentCoroutineContext().ensureActive()
            onFailure(failure)
        }) { operation() }

    private companion object {
        const val STALE_WINDOW_MS = 2_000L
    }
}

internal fun mergeWorkspaceOrganizations(
    current: Map<EndpointKey, ConversationOrganization>,
    loaded: Map<EndpointKey, ConversationOrganization>,
): Map<EndpointKey, ConversationOrganization> = current + loaded.mapValues { (key, value) ->
    current[key]?.takeIf { it.revision > value.revision } ?: value
}
