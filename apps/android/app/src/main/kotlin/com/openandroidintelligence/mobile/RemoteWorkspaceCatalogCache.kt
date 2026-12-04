package com.openandroidintelligence.mobile

import android.content.SharedPreferences
import android.util.Log
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointAvailability
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.gateway.schema.JsonValue

/** 保存按账号和 Agent 隔离的发现目录与上次选择。 */
internal class RemoteWorkspaceCatalogCache(
    private val preferences: SharedPreferences,
    private val profileId: (String) -> String,
    private val endpointId: (EndpointKey) -> String,
) {
    fun chooseTargetWorkspace(
        agent: AgentKey,
        workspaces: List<RemoteWorkspace>,
        preferredWorkspace: RemoteWorkspace?,
    ): RemoteWorkspace? {
        if (preferredWorkspace != null) {
            workspaces.firstOrNull { it.endpoint.key == preferredWorkspace.endpoint.key }?.let { return it }
        }
        val lastId = loadAgentLastWorkspaceId(agent)
        if (lastId != null) {
            workspaces.firstOrNull { it.endpoint.key.workspaceId == lastId }?.let { return it }
        }
        return workspaces.firstOrNull()
    }

    fun loadSavedSelection(account: RemoteActiveAccount): RemoteWorkspace? {
        val saved = preferences.getString("selection:${profileId(account.origin)}:${account.accountId}", null) ?: return null
        return decodeWorkspaceArray(account, saved)
    }

    fun loadSavedSelectionIfMatches(account: RemoteActiveAccount, key: EndpointKey): RemoteWorkspace? =
        loadSavedSelection(account)?.takeIf { it.endpoint.key == key }
            ?: endpointById(account, endpointId(key))

    private fun decodeWorkspaceArray(account: RemoteActiveAccount, encoded: String): RemoteWorkspace? {
        val row = parseArray(encoded) ?: return null
        return decodeWorkspaceRow(RemoteServiceOrigin.fromCanonicalOrigin(account.origin), account.accountId, row)
    }

    private fun decodeWorkspaceRow(origin: RemoteServiceOrigin, accountId: String, row: JsonValue): RemoteWorkspace? = decodeCacheValue {
        val values = readRow(row)
        val key = EndpointKey(origin, accountId, values[0], BackendId(values[1]), values[2])
        RemoteWorkspace(AgentEndpoint(key, values[3], EndpointAvailability.UNKNOWN), values[4])
    }

    fun saveSelection(workspace: RemoteWorkspace) {
        val key = workspace.endpoint.key
        saveEndpoint(workspace)
        val profile = profileId(key.origin.value)
        preferences.edit()
            .putString(
                "selection:$profile:${key.accountId}",
                Json.canonical(Json.of(workspaceRow(workspace))),
            )
            .putString(
                "agent-last-workspace:$profile:${key.accountId}:${key.hostId}:${key.backendId.value}",
                key.workspaceId,
            )
            .commit()
    }

    private fun loadAgentLastWorkspaceId(agent: AgentKey): String? {
        val profile = profileId(agent.origin.value)
        return preferences.getString("agent-last-workspace:$profile:${agent.accountId}:${agent.hostId}:${agent.backendId.value}", null)
    }

    private fun saveEndpoint(workspace: RemoteWorkspace) {
        val key = workspace.endpoint.key
        val encoded = Json.canonical(Json.of(workspaceRow(workspace)))
        check(preferences.edit().putString("endpoint:${profileId(key.origin.value)}:${key.accountId}:${endpointId(key)}", encoded).commit()) {
            "LOCAL_SAVE_FAILED"
        }
    }

    fun saveAgentWorkspaces(agent: AgentKey, workspaces: List<RemoteWorkspace>) {
        val profile = profileId(agent.origin.value)
        val retainedKeys = workspaces.map { ws ->
            saveEndpoint(ws)
            "endpoint:$profile:${ws.endpoint.key.accountId}:${endpointId(ws.endpoint.key)}"
        }.toSet()
        val editor = preferences.edit()
        val account = RemoteActiveAccount(agent.origin.value, agent.accountId, 0L)
        removeUnusedAgentEndpoints(editor, account, agent, retainedKeys)
        val retainedIds = workspaces.map { it.endpoint.key.workspaceId }.toSet()
        val lastWorkspaceId = loadAgentLastWorkspaceId(agent)
        if (lastWorkspaceId != null && lastWorkspaceId !in retainedIds) {
            editor.remove("agent-last-workspace:$profile:${agent.accountId}:${agent.hostId}:${agent.backendId.value}")
        }
        val savedSelection = loadSavedSelection(account)
        if (savedSelection != null && agent.matches(savedSelection.endpoint.key) &&
            workspaces.none { it.endpoint.key == savedSelection.endpoint.key }
        ) {
            editor.remove("selection:$profile:${agent.accountId}")
        }
        val encoded = Json.canonical(Json.of(workspaces.map(::workspaceRow)))
        editor.putString("agent-workspaces:$profile:${agent.accountId}:${agent.hostId}:${agent.backendId.value}", encoded)
            .commit()
    }

    private fun workspaceRow(workspace: RemoteWorkspace): List<String> {
        val key = workspace.endpoint.key
        return listOf(key.hostId, key.backendId.value, key.workspaceId, workspace.endpoint.displayName, workspace.path)
    }

    private fun removeUnusedAgentEndpoints(
        editor: SharedPreferences.Editor,
        account: RemoteActiveAccount,
        agent: AgentKey,
        retainedKeys: Set<String>,
    ) {
        val endpointPrefix = "endpoint:${profileId(account.origin)}:${agent.accountId}:"
        preferences.all.keys.filter { it.startsWith(endpointPrefix) && it !in retainedKeys }.forEach { prefKey ->
            val raw = preferences.getString(prefKey, null) ?: return@forEach
            val existing = decodeWorkspaceArray(account, raw)
            if (existing != null && agent.matches(existing.endpoint.key)) {
                editor.remove(prefKey)
            }
        }
    }

    fun loadCachedAgentWorkspaces(agent: AgentKey): List<RemoteWorkspace> {
        val profile = profileId(agent.origin.value)
        val encoded = preferences.getString("agent-workspaces:$profile:${agent.accountId}:${agent.hostId}:${agent.backendId.value}", null)
        val array = encoded?.let(::parseArray)
        val workspaces = if (array != null) array.items.mapNotNull { decodeAgentWorkspace(agent, it) }
            else readLegacyAgentWorkspaces(agent, profile)
        return workspaces.distinctBy { it.endpoint.key }
    }

    private fun decodeAgentWorkspace(agent: AgentKey, item: JsonValue): RemoteWorkspace? =
        decodeWorkspaceRow(agent.origin, agent.accountId, item)?.takeIf { agent.matches(it.endpoint.key) }

    private fun readLegacyAgentWorkspaces(agent: AgentKey, profile: String): List<RemoteWorkspace> {
        val prefix = "endpoint:$profile:${agent.accountId}:"
        val account = RemoteActiveAccount(agent.origin.value, agent.accountId, 0L)
        return preferences.all.keys.filter { it.startsWith(prefix) }.mapNotNull { prefKey ->
            val raw = preferences.getString(prefKey, null) ?: return@mapNotNull null
            decodeWorkspaceArray(account, raw)?.takeIf { agent.matches(it.endpoint.key) }
        }
    }

    private fun parseArray(encoded: String): JsonValue.JArray? = decodeCacheValue {
        Json.parse(encoded) as? JsonValue.JArray ?: throw JsonError("Expected a workspace catalog array")
    }

    private fun readRow(item: JsonValue): List<String> {
        val fields = (item as? JsonValue.JArray)?.items ?: throw JsonError("Expected a workspace catalog row")
        if (fields.size != 5) throw JsonError("Expected five workspace catalog fields")
        return fields.map { (it as? JsonValue.JString)?.value ?: throw JsonError("Expected a workspace catalog string") }
    }

    private inline fun <T> decodeCacheValue(decode: () -> T): T? = try {
        decode()
    } catch (failure: IllegalArgumentException) {
        Log.w("RemoteRuntime", "WORKSPACE_CATALOG_CACHE_INVALID", failure)
        null
    }

    fun saveDiscoveredAgents(account: RemoteActiveAccount, agents: List<DiscoveredAgent>) {
        val profile = profileId(account.origin)
        val encoded = Json.canonical(
            Json.of(
                agents.map {
                    listOf(it.key.hostId, it.key.backendId.value, it.hostName, it.backendName, it.displayName)
                },
            ),
        )
        preferences.edit().putString("agents:$profile:${account.accountId}", encoded).commit()
    }

    fun loadDiscoveredAgents(account: RemoteActiveAccount): List<DiscoveredAgent> {
        val profile = profileId(account.origin)
        val encoded = preferences.getString("agents:$profile:${account.accountId}", null) ?: return emptyList()
        val array = parseArray(encoded) ?: return emptyList()
        val origin = RemoteServiceOrigin.fromCanonicalOrigin(account.origin)
        return array.items.mapNotNull { decodeAgentRow(origin, account.accountId, it) }
    }

    private fun decodeAgentRow(origin: RemoteServiceOrigin, accountId: String, item: JsonValue): DiscoveredAgent? = decodeCacheValue {
        val values = readRow(item)
        require(values[0].isNotEmpty()) { "Missing workspace catalog host ID" }
        DiscoveredAgent(
            key = AgentKey(origin, accountId, values[0], BackendId(values[1])),
            hostName = values[2],
            backendName = values[3],
            displayName = values[4],
        )
    }

    fun endpointById(account: RemoteActiveAccount, id: String): RemoteWorkspace? {
        val encoded = preferences.getString("endpoint:${profileId(account.origin)}:${account.accountId}:$id", null)
            ?: return null
        return decodeWorkspaceArray(account, encoded)
    }
}

internal fun List<RemoteWorkspace>.withHostNames(hostName: String?, backend: String): List<RemoteWorkspace> {
    if (hostName == null) return this
    return map { workspace ->
        val endpoint = workspace.endpoint
        workspace.copy(endpoint = endpoint.copy(displayName = "$hostName · $backend · ${endpoint.displayName}"))
    }
}
