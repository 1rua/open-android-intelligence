package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.AcpSessionCarrier
import com.openandroidintelligence.conversation.data.remote.CodexSessionCarrier
import com.openandroidintelligence.conversation.data.remote.HarnessSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteSessionCarrier
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointAvailability
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.schema.JsonFields

internal fun prefetchCarriers(channel: RemoteRpcChannel) = remoteSessionCarriers(channel, ::AcpSessionCarrier)

internal fun remoteSessionCarriers(
    channel: RemoteRpcChannel, acp: (RemoteRpcChannel, String) -> AcpSessionCarrier,
): List<RemoteSessionCarrier> = buildList {
    fun ready(backend: String, capability: String): Boolean {
        if (capability !in channel.capabilities) return false
        if (channel.workspaceTypes.isEmpty()) return true
        return channel.workspaceTypes.firstOrNull { JsonFields.string(it, "id") == backend }?.let {
            JsonFields.bool(it, "available") == true && JsonFields.string(it, "capability") in channel.capabilities
        } == true
    }
    // 官方类型清单只细化 Codex/ACP，Harness 由独立的 Session V3 能力声明。
    if ("harness.remote.v3" in channel.capabilities) add(HarnessSessionCarrier(channel))
    if (ready("codex", "codex.appserver.v1")) add(CodexSessionCarrier(channel))
    if ("agent.acp.v1" in channel.capabilities) {
        setOf("cursor", "antigravity", "pi", "opencode", "claude", "hermes")
            .filter { ready(it, "agent.acp.$it.v1") }
            .forEach { add(acp(channel, it)) }
    }
}


internal fun buildHostDiscoveredAgents(
    account: RemoteActiveAccount,
    hostId: String,
    hostName: String,
    carriers: List<RemoteSessionCarrier>,
): List<DiscoveredAgent> {
    val origin = RemoteServiceOrigin.fromCanonicalOrigin(account.origin)
    return carriers.map { carrier ->
        val name = backendDisplayName(carrier.backend)
        DiscoveredAgent(AgentKey(origin, account.accountId, hostId, BackendId(carrier.backend)),
            hostName, name, "$hostName · $name", availability = EndpointAvailability.AVAILABLE)
    }
}

internal fun backendDisplayName(backend: String): String = when (backend) {
    "harness" -> "DSH"
    "codex" -> "Codex"
    else -> backend.replaceFirstChar { it.uppercaseChar() }
}
