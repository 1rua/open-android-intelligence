package com.openandroidintelligence.mobile.phone.transport

import android.util.Log
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.RemoteReconnectPolicy
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.RemoteRuntime
import com.openandroidintelligence.mobile.carriers
import com.openandroidintelligence.mobile.consumePendingNetworkLossLocked
import com.openandroidintelligence.mobile.hasPendingNetworkLoss
import com.openandroidintelligence.mobile.openDiagnosticChannel
import com.openandroidintelligence.mobile.phone.PhoneActions
import com.openandroidintelligence.mobile.publishMainChannel
import com.openandroidintelligence.mobile.runWorkspaceOperation
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 控机只租用工作台的普通 Client 通道，不能另起登录或替换聊天。 */
internal class RemotePhoneRuntime(
    private val runtime: RemoteRuntime,
    private val actions: PhoneActions,
) {
    private data class Selection(val account: RemoteActiveAccount, val hostId: String?)
    private data class Route(val online: Boolean = true, val epoch: Long = 0)
    private data class Access(val account: RemoteActiveAccount, val generation: Long, val route: Route)
    private data class Session(val access: Access, val selected: Selection?, val channel: RemoteRpcChannel?)

    private val account = runtime.accountRuntime
    private val credentials by lazy { RemotePhoneCredentials(RemoteCredentialVault(runtime.context)) }
    private val book by lazy { PhoneRequestBook(runtime.context) }
    private val route = MutableStateFlow(Route())
    private val visible = MutableStateFlow(false)
    private val selected = MutableStateFlow<Selection?>(null)
    private val published = MutableStateFlow<RemoteRpcChannel?>(null)
    private val saveLock = Mutex()
    private val retries = RemoteReconnectPolicy()
    @Volatile private var opening: Job? = null
    @Volatile private var idle: RemoteRpcChannel? = null

    fun start() {
        runtime.scope.launch(Dispatchers.IO) {
            val enabled = combine(visible, account.standbyActive) { foreground, service -> foreground || service }
            val access = combine(account.account, account.clientFailureSnapshot, account.clientControlGeneration,
                route, enabled) { active, failure, generation, current, allowed ->
                if (active != null && failure == null && generation > 0 && current.online && allowed) {
                    Access(active, generation, current)
                } else null
            }
            combine(access, selected, published) { current, target, channel ->
                current?.let { Session(it, target?.takeIf { target -> target.account == it.account }, channel) }
            }.distinctUntilChanged().collectLatest { session -> if (session != null) maintain(session) }
        }
    }

    fun networkChanged(online: Boolean, changed: Boolean) {
        route.update { Route(online, if (changed) it.epoch + 1 else it.epoch) }
    }

    fun visibilityChanged(foreground: Boolean) { visible.value = foreground }

    fun channelChanged(channel: RemoteRpcChannel?) {
        if (idle !== channel) idle = null
        published.value = channel
    }

    fun interruptOpening() { opening?.cancel() }

    fun ownsIdleChannel(channel: RemoteRpcChannel) = idle === channel && runtime.repository == null

    fun adoptedByChat(channel: RemoteRpcChannel) {
        if (idle === channel) idle = null
    }

    fun suspendAccess() {
        interruptOpening()
        selected.value = account.account.value?.let { Selection(it, null) }
    }

    fun select(active: RemoteActiveAccount, hostId: String) {
        if (account.account.value != active) return
        val choice = Selection(active, hostId)
        if (selected.value == choice) return
        selected.value = choice
        runtime.scope.launch(Dispatchers.IO) {
            saveLock.withLock {
                if (selected.value != choice || account.account.value != active) return@withLock
                runWorkspaceOperation(onFailure = { Log.w(PHONE_LOG, "PHONE_SELECTION_SAVE_FAILED") }) {
                    credentials.selectHost(active, hostId)
                }
            }
        }
    }

    private suspend fun maintain(session: Session) {
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            val retry = runWorkspaceOperation(onFailure = { failure ->
                if (failure !is RemoteRpcException) Log.w(PHONE_LOG, "PHONE_CONNECTION_UNAVAILABLE")
                true
            }) {
                val target = session.selected ?: restoreTarget(session.access.account) ?: return
                val hostId = target.hostId ?: return
                if (session.channel == null) !openWhenIdle(session.access, hostId) else {
                    if (session.channel.scope.hostDeviceId != hostId) return
                    poll(session.access, session.channel)
                    false
                }
            }
            if (!retry) return
            delay(retries.delayMs(attempt++))
        }
    }

    private fun restoreTarget(active: RemoteActiveAccount): Selection? {
        val previous = selected.value
        if (previous?.account == active) return previous
        val hostId = credentials.selectedHost(active) ?: runtime.workspaceCatalogCache.loadSavedSelection(active)?.endpoint?.key?.hostId
        if (hostId == null || !account.hasTrustedHost(active, hostId)) return null
        selected.compareAndSet(previous, Selection(active, hostId))
        return null
    }

    /** 用户选择和预取优先。没有会话时也由同一把选择锁交接通道。 */
    private suspend fun openWhenIdle(access: Access, hostId: String): Boolean = coroutineScope {
        var connected = false
        val job = launch(start = CoroutineStart.LAZY) { connected = establish(access, hostId) }
        opening = job
        try {
            job.start()
            job.join()
            connected
        } finally {
            opening = null
        }
    }

    private suspend fun establish(access: Access, hostId: String): Boolean = runtime.selection.withLock {
        if (!current(access, hostId) || runtime.channel != null) return@withLock true
        if (workbenchBusy()) return@withLock false
        runtime.consumePendingNetworkLossLocked()
        val ticket = runtime.switchGeneration.get()
        val opened = runtime.openDiagnosticChannel(hostId)
        try {
            currentCoroutineContext().ensureActive()
            if (!current(access, hostId) || ticket != runtime.switchGeneration.get()) return@withLock false
            idle = opened
            runtime.publishMainChannel(opened, runtime.carriers(opened))
            true
        } finally {
            if (runtime.channel !== opened) withContext(NonCancellable) { opened.close() }
        }
    }

    private fun workbenchBusy() =
        runtime.historyPrefetchLease || !account.clientWorkEnabled || runtime.hotRepository?.isOnline == true ||
            runtime.activeOperationJob?.isActive == true || runtime.startupRecoveryJob?.isActive == true

    private fun current(access: Access, hostId: String): Boolean =
        (visible.value || account.standbyActive.value) && route.value == access.route &&
            account.account.value == access.account && account.clientFailureSnapshot.value == null &&
            account.clientControlGeneration.value == access.generation && selected.value == Selection(access.account, hostId)

    private suspend fun poll(access: Access, channel: RemoteRpcChannel) = coroutineScope {
        val peer = account.authenticatedPeer(channel.scope.connectionId)
        val owner = owner(access.account, channel, peer)
        val requireCurrent = {
            coroutineContext.ensureActive()
            check(current(access, channel.scope.hostDeviceId) && runtime.channel === channel && !runtime.hasPendingNetworkLoss())
            check(account.authenticatedPeer(channel.scope.connectionId) == peer)
        }
        val endpoint = PhoneProtocol(PhoneLoopback(channel, requireCurrent), channel.scope.clientDeviceId, runtime.clock,
            { credentials.binding(access.account, owner) },
            { key -> requireCurrent(); credentials.bind(access.account, owner, key) })
        val dispatcher = PhoneDispatcher(this, owner, book, runtime.clock, requireCurrent) { request, id, check, effect, waiting ->
            actions.execute(request.operation, request.args, id, check, effect, waiting, channel.scope.hostDeviceId)
        }
        PhoneProbeSchedule({ visible.value }).collect {
            requireCurrent()
            endpoint.receive(dispatcher::handle)
        }
    }

    private fun owner(active: RemoteActiveAccount, channel: RemoteRpcChannel, peer: AuthenticatedRemotePeer): String {
        val scope = channel.scope
        check(peer.role == RemoteRole.CLIENT && peer.scope == scope)
        check(active.accountId == scope.accountId && active.origin == scope.origin)
        return Json.sha256(Json.of(listOf(active.origin, active.accountId, active.epoch, scope.clientDeviceId, scope.hostDeviceId,
            peer.localFingerprint, peer.peerFingerprint)))
    }
}
