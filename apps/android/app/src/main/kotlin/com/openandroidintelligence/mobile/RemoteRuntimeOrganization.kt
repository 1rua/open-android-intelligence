package com.openandroidintelligence.mobile

import android.util.Log
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal fun RemoteRuntime.runtimeLocalOrganizationScopes(): List<ConversationScope> {
    val account = agentConnection.value.account ?: return emptyList()
    val prefix = "endpoint:${profileId(account.origin)}:${account.accountId}:"
    return preferences.all.keys.filter { it.startsWith(prefix) }.mapNotNull { key ->
        val id = key.removePrefix(prefix)
        endpointForNotification(ReplyNotificationTarget(profileId(account.origin), account.accountId, "", id))
            ?.endpoint?.key?.let(::conversationScope)
    }.distinct()
}

internal suspend fun RemoteRuntime.loadWorkspaceOrganizationsSnapshot(workspaces: List<RemoteWorkspace>): Map<EndpointKey, ConversationOrganization> =
    withContext(Dispatchers.IO) { readWorkspaceOrganizationsSnapshot(workspaces) }

internal fun RemoteRuntime.readWorkspaceOrganizationsSnapshot(workspaces: List<RemoteWorkspace>): Map<EndpointKey, ConversationOrganization> =
    workspaces.associate { workspace ->
        val key = workspace.endpoint.key
        key to readWorkspaceOrganizationOrDefault(key)
    }

private fun RemoteRuntime.readWorkspaceOrganizationOrDefault(key: EndpointKey): ConversationOrganization = try {
    readLocalOrganization(conversationScope(key))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IOException) {
    defaultWorkspaceOrganization(failure)
} catch (failure: GeneralSecurityException) {
    defaultWorkspaceOrganization(failure)
} catch (failure: ProviderException) {
    defaultWorkspaceOrganization(failure)
} catch (failure: SecurityException) {
    defaultWorkspaceOrganization(failure)
} catch (failure: ClassCastException) {
    defaultWorkspaceOrganization(failure)
} catch (failure: IllegalArgumentException) {
    defaultWorkspaceOrganization(failure)
} catch (failure: IllegalStateException) {
    defaultWorkspaceOrganization(failure)
}

private fun RemoteRuntime.defaultWorkspaceOrganization(failure: Throwable): ConversationOrganization {
    Log.w("RemoteRuntime", "WORKSPACE_ORGANIZATION_READ_FAILED", failure)
    return ConversationOrganization()
}

internal suspend fun RemoteRuntime.reorderWorkspaceThreadsLocked(key: EndpointKey, order: List<String>) {
    val account = agentConnection.value.account ?: return
    if (key.origin.value != account.origin || key.accountId != account.accountId || !workspaceContext.value.containsWorkspace(key)) return
    val local = conversationScope(key)
    val selected = controller.value?.takeIf { key == workspaceContext.value.activeWorkspace }
    val committed = runWorkspaceOperation(onFailure = { failure ->
        currentCoroutineContext().ensureActive()
        if (agentConnection.value.account == account) fail(failure)
        return
    }) {
        if (selected != null) reorderActiveWorkspaceThreads(selected, local, order)
        else reorderInactiveWorkspaceThreads(local, order)
    }
    publishWorkspaceThreadOrder(key, account, committed)
}

internal fun WorkspaceContextState.containsWorkspace(key: EndpointKey): Boolean = workspaces.any { it.endpoint.key == key }

private suspend fun RemoteRuntime.reorderActiveWorkspaceThreads(
    controller: WorkbenchController,
    local: ConversationScope,
    order: List<String>,
): ConversationOrganization {
    controller.state.first { !it.managingThreads }
    controller.reorderThreads(order)
    controller.state.first { !it.managingThreads }
    return withContext(Dispatchers.IO) { readLocalOrganization(local) }
}

private suspend fun RemoteRuntime.reorderInactiveWorkspaceThreads(local: ConversationScope, order: List<String>): ConversationOrganization =
    withContext(Dispatchers.IO) {
        val committed = reorderStoredWorkspaceThreads(local, order)
        val mirror = EncryptedConversationMirror(context, local, localDocumentKeyProvider)
        try {
            mirror.updateCheckpointOrganization(committed)
        } finally {
            mirror.closeNativeStore()
        }
        committed
    }

private fun RemoteRuntime.publishWorkspaceThreadOrder(key: EndpointKey, account: RemoteActiveAccount, committed: ConversationOrganization) {
    updateLayerStates(workspaceTransform = { current ->
        if (agentConnection.value.account != account || !current.containsWorkspace(key)) return@updateLayerStates current
        if ((current.organizationsByWorkspace[key]?.revision ?: -1L) > committed.revision) return@updateLayerStates current
        current.copy(organizationsByWorkspace = current.organizationsByWorkspace + (key to committed))
    })
}

private suspend fun RemoteRuntime.reorderStoredWorkspaceThreads(local: ConversationScope, orderedIds: List<String>): ConversationOrganization {
    val store = EncryptedNativeConversationOrganizationStore(context, local, localDocumentKeyProvider)
    repeat(4) { attempt ->
        currentCoroutineContext().ensureActive()
        val current = store.read(local.gatewayId)
        val updated = current.copy(sortMode = ConversationSortMode.CUSTOM, customOrder = (orderedIds + current.customOrder).distinct())
        if (updated == current) return current
        try { return store.update(local.gatewayId, current.revision, updated) }
        catch (failure: IllegalStateException) {
            if (failure.message != "ORGANIZATION_CONFLICT" || attempt == 3) throw failure
        }
    }
    error("ORGANIZATION_CONFLICT")
}

internal fun RemoteRuntime.runtimeUpdateLocalOrganization(local: ConversationScope, value: ConversationOrganization): ConversationOrganization {
    check(local in localOrganizationScopes()) { "REMOTE_ORGANIZATION_SCOPE_UNAVAILABLE" }
    val store = EncryptedNativeConversationOrganizationStore(context, local, localDocumentKeyProvider)
    return store.update(local.gatewayId, store.read(local.gatewayId).revision, value)
}

internal fun RemoteRuntime.runtimeSaveLoginOrigin(origin: String) {
    val canonical = RemoteServiceOrigin.fromCanonicalOrigin(origin).value
    check(preferences.edit().putString("preferred-origin", canonical).commit()) { "LOCAL_SAVE_FAILED" }
}

internal fun RemoteRuntime.runtimeReloadDebounceSettings() {
    val policy = DebouncePreferences(context).read()
    controller.value?.updateDebouncePolicy(policy)
    assistantControllers.values.forEach { it.updateDebouncePolicy(policy) }
}
