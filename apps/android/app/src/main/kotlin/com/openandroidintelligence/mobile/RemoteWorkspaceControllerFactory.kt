package com.openandroidintelligence.mobile

import android.content.Context
import com.openandroidintelligence.conversation.assistant.AssistantHistoricalMediaPreviews
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.conversation.state.DraftCreationSource
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.mobile.conversations.AndroidAttachmentDownloads
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.EncryptedHistoryMediaCache
import com.openandroidintelligence.mobile.conversations.EncryptedNativeConversationOrganizationStore
import com.openandroidintelligence.mobile.conversations.HotSwappableConversationRepository
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 装配会话控制器依赖的历史、附件与本地组织存储。 */
internal class RemoteWorkspaceControllerFactory(
    private val context: Context,
    private val localDocumentKeyProvider: AesGcmKeyProvider?,
    private val currentCapabilities: () -> Set<SessionCapability>,
    private val onThreadChanged: (AtomicReference<String?>, String?, String?, Boolean) -> Unit,
    private val enterDraft: (AtomicReference<String?>, Boolean) -> Unit = { _, _ -> },
    private val reserveCreation: (AtomicReference<String?>, () -> Boolean) -> ConversationCreationDispatch? = { _, _ -> null },
    private val stateDispatcher: CoroutineDispatcher? = null,
) {
    fun create(
        ownedScope: CoroutineScope,
        repo: HotSwappableConversationRepository,
        catalogRepo: AgentCommandCatalogRepository,
        mirror: EncryptedConversationMirror,
        media: EncryptedHistoryMediaCache,
        attachments: AttachmentDraftCoordinator?,
        local: ConversationScope,
        active: AtomicReference<String?>,
        primarySurface: Boolean,
        initialOnline: Boolean = true,
        canReadConversations: () -> Boolean = { true },
        capabilitiesOverride: Set<SessionCapability>? = null,
        onSurfaceThreadChanged: (String?) -> Unit = {},
        assistantPreviewBudget: Boolean = false,
        startDraft: Boolean = false,
    ): WorkbenchController {
        val supported = capabilitiesOverride ?: currentCapabilities()
        val history = workspaceHistoryRepository(repo, local, active)
        return WorkbenchController(
            scope = ownedScope,
            stateDispatcher = stateDispatcher,
            repository = history,
            catalogRepository = catalogRepo,
            scopeFactory = { local },
            attachmentCoordinator = attachments,
            restoreLastThread = primarySurface && !startDraft,
            lazyDraftCreation = true,
            supportsApprovalCards = SessionCapability.APPROVAL in supported,
            onActiveThreadChanged = { id ->
                val previousId = active.getAndSet(id)
                onSurfaceThreadChanged(id)
                onThreadChanged(active, previousId, id, primarySurface)
            },
            streamHealthSource = repo,
            persistence = mirror.takeIf { primarySurface },
            sendAtomPersistence = mirror,
            readingProgressStore = mirror.readingProgressStore,
            media = if (assistantPreviewBudget) AssistantHistoricalMediaPreviews(media) else media,
            downloads = AndroidAttachmentDownloads(context, media, local, localDocumentKeyProvider),
            allowSending = true,
            initialOnline = initialOnline,
            canReadConversations = canReadConversations,
            supportsConversationManagement = true,
            organizationStoredLocally = true,
            supportsConversationDelete = false,
            supportsConversationRename = SessionCapability.RENAME in supported,
            supportsConversationArchive = SessionCapability.ARCHIVE in supported,
            supportsConversationUnarchive = SessionCapability.UNARCHIVE in supported,
            supportsSteering = SessionCapability.STEER in supported,
            authoritativeMessageIds = true,
        ).apply {
            conversationNoticeText = context::getString
            // 首次打开和重连共用载体能力，主窗口与助手按同一规则更新。
            if (initialOnline) applyOnlineCapabilities(supported)
        }
    }

    private fun workspaceHistoryRepository(
        repo: HotSwappableConversationRepository, local: ConversationScope, active: AtomicReference<String?>,
    ): ConversationRepository {
        val organization = EncryptedNativeConversationOrganizationStore(context, local, localDocumentKeyProvider)
        return object : ConversationRepository by repo, GenerationTracker by repo, EventCommitBarrier by repo, MessageOutcomeQuery by repo, DraftCreationSource {
            override fun enterDraft(discardPrevious: Boolean) = enterDraft(active, discardPrevious)
            override fun reserveDraftCreation(stillOwnsDraft: () -> Boolean) = reserveCreation(active, stillOwnsDraft)
            override suspend fun readOrganization() = withContext(Dispatchers.IO) { organization.read(local.gatewayId) }
            override suspend fun updateOrganization(expectedRevision: Long, value: ConversationOrganization) =
                withContext(Dispatchers.IO) { organization.update(local.gatewayId, expectedRevision, value) }
        }
    }
}

internal fun WorkbenchController.applyOnlineCapabilities(supported: Set<SessionCapability>, reattached: Boolean = false) {
    // 引导只由载体的 SessionCapability.STEER 声明决定。
    updateRemoteCapabilities(
        online = true,
        send = SessionCapability.SEND in supported,
        delete = false,
        archive = SessionCapability.ARCHIVE in supported,
        rename = SessionCapability.RENAME in supported,
        approvals = SessionCapability.APPROVAL in supported,
        unarchive = SessionCapability.UNARCHIVE in supported,
        steer = SessionCapability.STEER in supported,
        reattached = reattached,
    )
}
