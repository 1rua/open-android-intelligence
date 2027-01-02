package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectReason
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import com.openandroidintelligence.mobile.RemoteRuntime.AssistantWorkspaceIdentity
import com.openandroidintelligence.mobile.RemoteRuntime.AssistantAccess
import com.openandroidintelligence.mobile.RemoteRuntime.AssistantSurface

internal fun RemoteRuntime.runtimeAssistantAccess(): AssistantAccess {
    val identity = assistantIdentity ?: return AssistantAccess(null, false)
    val agent = agentConnection.value
    if (accountRuntime.account.value != identity.account || agent.account != identity.account ||
        agent.phase == AgentConnectionPhase.AUTH_REVOKED || currentWorkspaceClientFailure() != null ||
        workspaceContext.value.activeWorkspace != identity.endpoint
    ) return AssistantAccess(null, false)
    return AssistantAccess(identity, assistantPeerConnected(identity, agent))
}

private fun RemoteRuntime.assistantPeerConnected(identity: AssistantWorkspaceIdentity, agent: AgentConnectionState): Boolean {
    val activeChannel = channel
    val peer = if (activeChannel == null || repository?.carrier?.channel !== activeChannel) null
    else runCatching { accountRuntime.authenticatedPeer(activeChannel.scope.connectionId) }.getOrNull()
    return agent.phase == AgentConnectionPhase.CONNECTED && networkConnected && surfaceRepository != null &&
        peer != null && peer.localFingerprint == identity.clientFingerprint && peer.peerFingerprint == identity.hostFingerprint
}

internal fun RemoteRuntime.runtimeCreateAssistantSessionController(token: String, expected: AssistantWorkspaceIdentity? = null): WorkbenchController? {
    val workspace = synchronized(assistantSurfaceLock) {
        assistantWorkspace?.takeIf { expected == null || assistantIdentity == expected }
    }
    return workspace?.let { runCatching { it.open(token) }.getOrNull() }
}

internal fun RemoteRuntime.createAssistantOwned(token: String): WorkbenchController? = synchronized(assistantSurfaceLock) {
    assistantControllers[token]?.let { return@synchronized it }
    val local = localWorkspace ?: return@synchronized null
    val attachments = hotAttachments ?: return@synchronized null
    buildAssistantController(token, local.owner, local.mirror, local.media, local.scope, attachments)
}

private fun RemoteRuntime.buildAssistantController(
    token: String,
    owner: Job,
    mirror: EncryptedConversationMirror,
    media: EncryptedHistoryMediaCache,
    local: ConversationScope,
    attachments: HotSwappableAttachmentCoordinator,
): WorkbenchController? {
    val active = AtomicReference<String?>(null)
    val online = surfaceRepository?.openSurface(active::get) ?: return null
    val ownedScope = CoroutineScope(scope.coroutineContext + owner)
    val repo = HotSwappableConversationRepository(OfflineMirrorRepository(mirror), ownedScope, StreamHealth.LIVE)
        .apply { attachOnline(MirroredConversationRepository(online, mirror, media, eventCommitsByDelegate = true)) }
    val catalog = HotSwappableCommandCatalogRepository { RemoteSessionException("COMMANDS_UNAVAILABLE_OFFLINE") }
        .apply { attach(online.commandCatalog) }
    val surface = AssistantSurface(active, repo, catalog, online)
    val wrapper = assistantAttachmentWrapperFor(assistantWrappers, attachments, token)
    return workspaceControllerFactory.create(
        ownedScope,
        repo,
        catalog,
        mirror,
        media,
        wrapper,
        local,
        active,
        primarySurface = false,
        assistantPreviewBudget = !token.startsWith(BUBBLE_SESSION_TOKEN_PREFIX),
        canReadConversations = { repo.isOnline },
        capabilitiesOverride = online.capabilities,
        onSurfaceThreadChanged = { synchronized(assistantSurfaceLock) { surface.online?.activeConversationChanged() } },
    ).also { controller ->
        assistantSurfaces[token] = surface
        assistantControllers[token] = controller
    }
}

internal fun RemoteRuntime.runtimeReleaseAssistantSession(token: String) {
    val retained = synchronized(assistantHandoffLock) {
        preparedHandoffs[token]?.let { it.detached = true } != null
    }
    // 系统启动主页面时可能先收起浮窗。已准备的请求在确认或到期之前继续持有助手草稿。
    if (!retained) assistantWorkspace?.release(token)
}

internal fun RemoteRuntime.runtimeSetAssistantPresence(clientToken: String, sessionToken: String?, visible: Boolean) {
    if (visible == (assistantPresence.put(clientToken, sessionToken to visible)?.second ?: false)) return
    onConversationWorkChanged()
    if (visible) requestImmediateDataReconnect(ReconnectReason.ASSISTANT_VISIBLE)
}

internal fun RemoteRuntime.runtimeReleaseAssistantClient(token: String) {
    if (assistantPresence.remove(token)?.second == true) onConversationWorkChanged()
}

internal fun RemoteRuntime.runtimeCreateBubbleConversation(target: ReplyNotificationTarget): WorkbenchController? {
    if (!isBubbleTargetCurrent(target)) return null
    return synchronized(assistantSurfaceLock) { assistantWorkspace }?.openBubble(target)
}

internal fun RemoteRuntime.runtimeReleaseBubbleConversation(controller: WorkbenchController) {
    assistantControllers.entries.firstOrNull { it.value === controller }?.let { releaseAssistantSession(it.key) }
}

internal suspend fun RemoteRuntime.runtimeActivateNotificationEndpoint(
    target: ReplyNotificationTarget,
    initialThreadId: String? = null,
): Boolean {
    if (isBubbleTargetCurrent(target) && repository != null) return true
    val endpoint = endpointForNotification(target) ?: return false
    selectWorkspace(endpoint, initialThreadId).join()
    return isBubbleTargetCurrent(target) && repository != null
}

internal suspend fun RemoteRuntime.runtimeOpenReplyNotification(target: ReplyNotificationTarget): Boolean {
    // 主窗口通知与工作区一起选定会话。独立气泡只激活端点，不改动主窗口选择。
    if (!runtimeActivateNotificationEndpoint(target, target.conversationId)) return false
    val workbench = controller.value ?: return false
    if (workbench.state.value.activeThreadId != target.conversationId) {
        workbench.openThreadAndAwaitSelection(target.conversationId)
    }
    return controller.value === workbench && isBubbleTargetCurrent(target) &&
        workbench.state.value.activeThreadId == target.conversationId
}
