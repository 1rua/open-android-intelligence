package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.conversation.data.remote.RemoteSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteSessionRow
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.runtime.RemotePushPeerChannel
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.RemoteAccountConnection
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 只通过已认证的 Host 读取目录及向已存在的精确会话投递。 */
internal class RemotePushDirectory(
    override val hosts: Flow<PushTargetHosts>,
    private val account: () -> RemoteActiveAccount?,
    private val hostOnline: (RemoteActiveAccount, String) -> Boolean?,
    private val connection: RemoteAccountConnection,
    private val identity: RemotePushIdentity,
    private val carriers: (RemoteRpcChannel) -> List<RemoteSessionCarrier>,
    private val backendName: (String) -> String,
) : PushTargetDirectory {
    override suspend fun agents(host: PushTargetHost): List<PushTargetAgent> = readDirectory(host) { channel ->
        carriers(channel.guarded()).map { carrier ->
            PushTargetAgent(host, carrier.backend, pushTargetName(backendName(carrier.backend)), channel.peer.peerFingerprint)
        }
    }

    override suspend fun workspaces(agent: PushTargetAgent): List<PushTargetWorkspace> = readDirectory(agent.host) { channel ->
        agentCarrier(agent, channel).workspaces()
            .filter { it.matches(agent.host, agent.backend) }
            .distinctBy { it.endpoint.key }
            .map { it.toPushWorkspace(agent) }
    }

    override suspend fun sessions(workspace: PushTargetWorkspace): List<RemotePushTarget> = readDirectory(workspace.agent.host) { channel ->
        val agent = workspace.agent
        check(workspace.workspace.matches(agent.host, agent.backend)) { "PUSH_WORKSPACE_MISMATCH" }
        val carrier = agentCarrier(agent, channel)
        carrier.existingSessions(workspace.workspace).distinctBy { it.id }.map { row ->
            val names = RemotePushTargetNames(agent.host.name, agent.name, workspace.name, pushTargetName(row.title, row.id))
            identity.target(channel.peer, agent.backend, workspace.id, row.id, names)
        }
    }

    suspend fun withSession(target: RemotePushTarget, action: suspend (RemotePushSession) -> PushReceipt): PushReceipt? {
        val owner = account()?.takeIf { it.origin == target.origin && it.accountId == target.accountId && it.epoch == target.accountEpoch }
            ?: return null
        if (!identity.isCurrent(target) || hostOnline(owner, target.hostDeviceId) == false) return null
        return connection.withPushHost(owner, target.hostDeviceId) { lease ->
            val channel = lease.bound()
            if (!identity.matches(target, channel.peer)) return@withPushHost null
            val carrier = carriers(channel.guarded()).firstOrNull { it.backend == target.backend } ?: return@withPushHost null
            if (!carrier.hasTargetSession(target, owner)) return@withPushHost null
            val session = boundSession(target, channel)
            if (session.isCurrent()) action(session) else null
        }
    }

    private fun boundSession(target: RemotePushTarget, channel: RemotePushChannel): RemotePushSession = object : RemotePushSession {
        override val target = target
        override fun isCurrent(): Boolean = channel.isCurrent() && identity.matches(target, channel.peer)
        override suspend fun notifyReference(requestId: String, reference: RemotePushReference, beforeSend: () -> Unit) {
            val carrier = carriers(channel.guarded(beforeSend)).firstOrNull { it.backend == target.backend }
                ?: error("PUSH_BACKEND_UNAVAILABLE")
            beforeSend()
            val content = Json.of(mapOf("type" to "text", "text" to Json.canonical(reference.encode())))
            carrier.prompt(target.sessionId, requestId, listOf(content))
            beforeSend()
        }
    }

    private fun agentCarrier(agent: PushTargetAgent, channel: RemotePushChannel): RemoteSessionCarrier {
        check(channel.peer.peerFingerprint == agent.hostFingerprint) { "PUSH_AUTHORIZATION_CHANGED" }
        return carriers(channel.guarded()).firstOrNull { it.backend == agent.backend } ?: error("PUSH_BACKEND_UNAVAILABLE")
    }

    private suspend fun <T> readDirectory(
        host: PushTargetHost,
        read: suspend (RemotePushChannel) -> List<T>,
    ): List<T> {
        if (!host.online || hostOnline(host.account, host.deviceId) != true) throw PushDirectoryUnavailable()
        return tryReadDirectory {
            withTimeoutOrNull(DIRECTORY_DEADLINE_MS) {
                connection.withPushHost(host.account, host.deviceId) { lease ->
                    read(lease.bound()).also { check(lease.isCurrent()) { "PUSH_AUTHORIZATION_CHANGED" } }
                }
            } ?: throw PushDirectoryUnavailable()
        }
    }
}

private fun RemotePushPeerChannel.bound() = RemotePushChannel(channel, peer, isCurrent)

private suspend fun <T> tryReadDirectory(read: suspend () -> T): T = try {
    withContext(Dispatchers.IO) { read() }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: PushDirectoryUnavailable) {
    throw failure
} catch (failure: IllegalStateException) {
    throw PushDirectoryUnavailable(failure)
} catch (failure: IllegalArgumentException) {
    throw PushDirectoryUnavailable(failure)
} catch (failure: GeneralSecurityException) {
    throw PushDirectoryUnavailable(failure)
} catch (failure: IOException) {
    throw PushDirectoryUnavailable(failure)
}

private fun RemoteWorkspace.toPushWorkspace(agent: PushTargetAgent): PushTargetWorkspace {
    val name = pushTargetName(endpoint.displayName, endpoint.key.workspaceId, path)
        ?: pushTargetName(path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\'), endpoint.key.workspaceId)
    return PushTargetWorkspace(agent, this, name)
}

private fun RemoteWorkspace.matches(host: PushTargetHost, backend: String): Boolean = with(endpoint.key) {
    origin.value == host.account.origin && accountId == host.account.accountId && hostId == host.deviceId && backendId.value == backend
}

private suspend fun RemoteSessionCarrier.hasTargetSession(target: RemotePushTarget, owner: RemoteActiveAccount): Boolean {
    val host = PushTargetHost(owner, target.hostDeviceId, null, true)
    val workspace = workspaces().firstOrNull { it.endpoint.key.workspaceId == target.workspaceId && it.matches(host, backend) }
        ?: return false
    return existingSessions(workspace, stopAt = target.sessionId).any { it.id == target.sessionId }
}

private suspend fun RemoteSessionCarrier.existingSessions(workspace: RemoteWorkspace, stopAt: String? = null): List<RemoteSessionRow> {
    val sessions = mutableListOf<RemoteSessionRow>()
    val seen = mutableSetOf<String>()
    var cursor: String? = null
    do {
        val page = sessions(workspace, PageRequest(cursor))
        if (stopAt != null) {
            page.items.firstOrNull { it.id == stopAt }?.let { return listOf(it) }
        } else {
            sessions += page.items
        }
        cursor = page.nextCursor?.takeIf { it.isNotEmpty() }
        check(cursor == null || seen.add(cursor)) { "PUSH_TARGET_CURSOR_CYCLE" }
    } while (cursor != null)
    return sessions
}

private const val DIRECTORY_DEADLINE_MS = 30_000L
