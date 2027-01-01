package com.openandroidintelligence.mobile

import android.content.Context
import com.openandroidintelligence.conversation.data.remote.RemoteAttachmentCoordinator
import com.openandroidintelligence.conversation.data.remote.RemoteAuthenticatedMediaSource
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemoteSessionException
import com.openandroidintelligence.conversation.data.remote.WorkspaceMetadata
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.mobile.RemoteRuntime.AssistantWorkspaceIdentity
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.EncryptedHistoryMediaCache
import com.openandroidintelligence.mobile.conversations.HotSwappableAttachmentCoordinator
import com.openandroidintelligence.mobile.conversations.HotSwappableCommandCatalogRepository
import com.openandroidintelligence.mobile.conversations.HotSwappableConversationRepository
import com.openandroidintelligence.mobile.conversations.HotSwappableHistoricalMediaSource
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

internal class OnlineWorkspaceBinding(
    val mediaSource: RemoteAuthenticatedMediaSource,
    val attachments: RemoteAttachmentCoordinator,
    val repo: RemoteConversationRepository,
    val attachmentDraftState: RemoteAttachmentCoordinator.DraftState,
)

internal class LocalWorkspaceHandles(
    val owner: Job,
    val scope: ConversationScope,
    val mirror: EncryptedConversationMirror,
    val media: EncryptedHistoryMediaCache,
    val activeThread: AtomicReference<String?>,
) {
    // 网络下线时旧仓储可能先退役，本地工作台仍须保留同一身份的草稿回执。
    @Volatile var draftMetadata: Pair<AssistantWorkspaceIdentity, WorkspaceMetadata>? = null
    // 仅记录用户明确点击的新建，欢迎页和换目录复制的文字不发起远端创建。
    @Volatile var prepareDraftOnAttach = false
}

internal class SwappableWorkspaceHandles(
    val repository: HotSwappableConversationRepository,
    val attachments: HotSwappableAttachmentCoordinator,
    val mediaSource: HotSwappableHistoricalMediaSource,
    val catalog: HotSwappableCommandCatalogRepository,
)

internal class PreparedWorkspaceHandles(
    val local: LocalWorkspaceHandles,
    val swappable: SwappableWorkspaceHandles,
    val controller: WorkbenchController,
)

/** 交接前拥有候选工作区的句柄；构建失败时只释放本次创建的句柄。 */
internal class RemoteWorkspacePreparation(
    private val context: Context,
    private val keyProvider: AesGcmKeyProvider?,
    val localScope: ConversationScope,
    parent: CoroutineScope,
) {
    private val owner = SupervisorJob(parent.coroutineContext[Job])
    val ownedScope = CoroutineScope(parent.coroutineContext + owner)
    private val mediaSource = HotSwappableHistoricalMediaSource()
    private val activeThread = AtomicReference<String?>(null)
    private var mirror: EncryptedConversationMirror? = null
    private var media: EncryptedHistoryMediaCache? = null
    private var online: OnlineWorkspaceBinding? = null
    private var controller: WorkbenchController? = null

    fun openMirror(): EncryptedConversationMirror =
        EncryptedConversationMirror(context, localScope, keyProvider).also { mirror = it }

    fun openLocalHandles(openMirror: EncryptedConversationMirror): LocalWorkspaceHandles {
        val cache = EncryptedHistoryMediaCache(context, localScope, source = mediaSource, keyProvider = keyProvider)
        media = cache
        return LocalWorkspaceHandles(owner, localScope, openMirror, cache, activeThread)
    }

    fun openSwappableHandles(
        local: LocalWorkspaceHandles,
        health: StreamHealth,
        binding: OnlineWorkspaceBinding? = null,
    ): SwappableWorkspaceHandles {
        online = binding
        val attachments = HotSwappableAttachmentCoordinator()
        val repository = HotSwappableConversationRepository(OfflineMirrorRepository(local.mirror), ownedScope, health)
        val catalog = HotSwappableCommandCatalogRepository { RemoteSessionException("COMMANDS_UNAVAILABLE_OFFLINE") }
        if (binding != null) {
            mediaSource.attach(binding.mediaSource)
            attachments.attach(binding.attachments)
            repository.attachOnline(MirroredConversationRepository(binding.repo, local.mirror, local.media, eventCommitsByDelegate = true))
            catalog.attach(binding.repo.commandCatalog)
        }
        return SwappableWorkspaceHandles(repository, attachments, mediaSource, catalog)
    }

    fun ready(local: LocalWorkspaceHandles, swappable: SwappableWorkspaceHandles, next: WorkbenchController): PreparedWorkspaceHandles {
        controller = next
        return PreparedWorkspaceHandles(local, swappable, next)
    }

    fun discardOffline() {
        val cleanup = RemoteWorkspaceCleanup()
        try {
            // 同步放弃尚未挂载的候选工作区，先停止位置写入再释放句柄。
            mirror?.readingProgressStore?.close()
            cleanup.close { controller?.close() }
            discardLocalResources(cleanup)
        } finally {
            owner.cancel()
        }
        cleanup.logFailureOrThrowCancellation("OFFLINE_WORKSPACE_ROLLBACK_FAILED")
    }

    suspend fun discardOnline() = withContext(NonCancellable) {
        val cleanup = RemoteWorkspaceCleanup()
        try {
            cleanup.close { online?.repo?.close() }
            cleanup.close { controller?.closeAndAwait() }
            cleanup.close { online?.mediaSource?.close() }
            discardLocalResources(cleanup)
        } finally {
            owner.cancel()
        }
        cleanup.logFailureOrThrowCancellation("ONLINE_WORKSPACE_ROLLBACK_FAILED")
    }

    private fun discardLocalResources(cleanup: RemoteWorkspaceCleanup) {
        cleanup.close { media?.retireConnection() }
        cleanup.close { mirror?.closeNativeStore() }
    }
}
