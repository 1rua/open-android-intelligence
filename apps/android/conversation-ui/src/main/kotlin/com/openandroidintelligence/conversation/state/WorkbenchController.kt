package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.AttachmentDownloadResult
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSortMode
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.workbench.OriginalImagePolicy
import com.openandroidintelligence.conversation.workbench.compressOriginalImageForViewer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 工作台公开入口。每个实例独立持有会话、发送和历史同步状态。 */
class WorkbenchController(
    scope: CoroutineScope,
    repository: ConversationRepository,
    catalogRepository: AgentCommandCatalogRepository,
    scopeFactory: () -> ConversationScope,
    attachmentCoordinator: com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator? = null,
    debouncePolicy: DebouncePolicy = DebouncePolicy(),
    supportsMessageBatches: Boolean = false,
    // 旧宿主仍可传入该能力，创建会话走独立端口。
    @Suppress("unused") private val supportsAgentCommandNew: Boolean = false,
    newConversationTimeouts: NewConversationTimeouts = NewConversationTimeouts(),
    onActiveThreadChanged: (String?) -> Unit = {},
    streamHealthSource: com.openandroidintelligence.conversation.model.StreamHealthSource? = null,
    replyTimeouts: ReplyTimeouts = ReplyTimeouts(),
    /** 只在宿主协商支持后展示可答复的审批卡片。 */
    supportsApprovalCards: Boolean = false,
    clock: () -> Long = { System.currentTimeMillis() },
    persistence: WorkbenchPersistence? = null,
    private val media: com.openandroidintelligence.conversation.ports.HistoricalMediaPort? = null,
    downloads: com.openandroidintelligence.conversation.ports.AttachmentDownloadPort? = null,
    mediaDispatcher: CoroutineDispatcher = Dispatchers.IO,
    persistenceDispatcher: CoroutineDispatcher = mediaDispatcher,
    allowSending: Boolean = true,
    languageCode: String = "zh-CN",
    supportsConversationManagement: Boolean = false,
    supportsConversationDelete: Boolean = supportsConversationManagement,
    supportsConversationArchive: Boolean = supportsConversationManagement,
    supportsConversationUnarchive: Boolean = supportsConversationArchive,
    supportsConversationRename: Boolean = true,
    organizationStoredLocally: Boolean = false,
    authoritativeMessageIds: Boolean = false,
    externalBusyThreadIds: () -> Set<String> = { emptySet() },
    onClosed: () -> Unit = {},
    /**
     * 原图缓存最多保留几张。
     *
     * 默认 3 张（规格 3.4）；测试注入更小的值即可验证淘汰与清零，而不必加载真图。
     */
    originalImageCacheSize: Int = OriginalImagePolicy.CacheEntries,
    /** 原图压缩可在测试注入，24 MB 读取和 2048 px 显示上限由调用前后校验。 */
    originalImageCompressor: (ByteArray) -> ByteArray? =
        { bytes -> compressOriginalImageForViewer(bytes) },
    /** 冷启动可保留历史缓存，同时让用户从空白页开始。 */
    restoreLastThread: Boolean = true,
    /** 只读取宿主现有的 Agent 就绪状态；等待发现时不发起远端读取。 */
    canReadConversations: () -> Boolean = { true },
    /** Cache-First 冷启动阶段以离线只读态构造，后台建链成功后原地升级为在线态。 */
    initialOnline: Boolean = allowSending,
    /** 发送记录可借用宿主镜像，工作台 checkpoint 及镜像关闭仍由持有者管理。 */
    sendAtomPersistence: WorkbenchPersistence? = persistence,
    readingProgressStore: ConversationReadingProgressStore? = null,
    supportsSteering: Boolean = true,
    /** 启用后新建会话先秒开本地空白草稿页，首条消息发送时再原子创建远端会话。 */
    lazyDraftCreation: Boolean = false,
    /** 宿主提供工作台与输入框共用的状态调度器，存储继续走独立的后台调度器。 */
    private val stateDispatcher: CoroutineDispatcher? = null,
) : AutoCloseable {
    data class ReplyTimeouts(
        // 首段回复超时先重读时间线，仍没有终态则结束等待。
        val firstReplyMillis: Long = 20_000L,
        val giveUpMillis: Long = 120_000L,
        val enabled: Boolean = true,
    )

    data class NewConversationTimeouts(
        // 会话创建结果独立于原轮次回复，完成后仍留出接收迟到回执的时间。
        val timeoutMillis: Long = NEW_CONVERSATION_TIMEOUT_MILLIS,
        val commandResultGraceMillis: Long = COMMAND_RESULT_GRACE_MILLIS,
        val enabled: Boolean = true,
    )

    data class AssistantHandoffEditorSnapshot(val revision: Long, val text: String, val attachmentIds: List<String>)

    private val session = WorkbenchSession(
        scope = scope,
        stateDispatcher = stateDispatcher,
        repository = repository,
        catalogRepository = catalogRepository,
        scopeFactory = scopeFactory,
        attachmentCoordinator = attachmentCoordinator,
        debouncePolicy = debouncePolicy,
        supportsMessageBatches = supportsMessageBatches,
        newConversationTimeouts = newConversationTimeouts,
        onActiveThreadChanged = onActiveThreadChanged,
        streamHealthSource = streamHealthSource,
        replyTimeouts = replyTimeouts,
        supportsApprovalCards = supportsApprovalCards,
        clock = clock,
        persistence = persistence,
        media = media,
        downloads = downloads,
        mediaDispatcher = mediaDispatcher,
        persistenceDispatcher = persistenceDispatcher,
        allowSending = allowSending,
        languageCode = languageCode,
        supportsConversationManagement = supportsConversationManagement,
        supportsConversationDelete = supportsConversationDelete,
        supportsConversationArchive = supportsConversationArchive,
        supportsConversationUnarchive = supportsConversationUnarchive,
        supportsConversationRename = supportsConversationRename,
        organizationStoredLocally = organizationStoredLocally,
        authoritativeMessageIds = authoritativeMessageIds,
        externalBusyThreadIds = externalBusyThreadIds,
        onClosed = onClosed,
        originalImageCacheSize = originalImageCacheSize,
        originalImageCompressor = originalImageCompressor,
        restoreLastThread = restoreLastThread,
        canReadConversations = canReadConversations,
        initialOnline = initialOnline,
        sendAtomPersistence = sendAtomPersistence,
        readingProgress = readingProgressStore ?: ConversationReadingProgressStore(scopeFactory(), dispatcher = persistenceDispatcher),
        supportsSteering = supportsSteering,
        lazyDraftCreation = lazyDraftCreation,
    )

    val state: StateFlow<WorkbenchUiState> get() = session.state
    internal val commandFeedback: StateFlow<CommandFeedback?> get() = session.commandFeedback
    internal fun dismissCommandFeedback(feedback: CommandFeedback) {
        session.commandFeedback.compareAndSet(feedback, null)
    }

    /** 同步读取当前账号及工作区的内存阅读位置。 */
    fun cachedReadingProgress(threadId: String): ConversationReadingProgress? = session.cachedReadingProgress(threadId)

    /** 恢复已展示的位置，读取不到记录时返回 null。 */
    suspend fun loadReadingProgress(threadId: String): ConversationReadingProgress? = session.loadReadingProgress(threadId)

    /** 只记录界面已实际展示的位置。 */
    fun recordReadingProgress(threadId: String, progress: ConversationReadingProgress, flush: Boolean = false) =
        session.recordReadingProgress(threadId, progress, flush)

    /** 由平台注入资源解析，调用端在界面和助手帧中共用解析后的提示。 */
    var conversationNoticeText: (Int) -> String? get() = session.conversationNoticeText
        set(value) { session.conversationNoticeText = value }

    /** 本地浏览位置归属不随同账号连接所有者重建而变化。 */
    val localConversationScope: ConversationScope get() = session.localConversationScope

    internal var localSendRecoveryClock: () -> Long get() = session.localSendRecoveryClock
        set(value) { session.localSendRecoveryClock = value }

    /** 短时网络故障可以暂存本次发送；传 0 立即结束等待。 */
    fun setRemoteConversationOnline(online: Boolean, localSendRecoveryMillis: Long? = null) = session.onState {
        session.setRemoteConversationOnline(online, localSendRecoveryMillis)
    }

    fun updateRemoteCapabilities(online: Boolean, send: Boolean, delete: Boolean, archive: Boolean,
        rename: Boolean, approvals: Boolean, unarchive: Boolean = false) =
        session.onState { session.updateRemoteCapabilities(online, send, delete, archive, rename, approvals, unarchive) }

    /** 更新远端能力并同步运行中引导开关；旧 7 参重载保留二进制兼容并维持既有引导能力。 */
    fun updateRemoteCapabilities(online: Boolean, send: Boolean, delete: Boolean, archive: Boolean,
        rename: Boolean, approvals: Boolean, unarchive: Boolean = false, steer: Boolean, reattached: Boolean = false) =
        session.onState {
            val alreadyOnline = session.remoteConversationOnline
            session.updateRemoteCapabilities(online, send, delete, archive, rename, approvals, unarchive, steer)
            // 离线转在线已恢复订阅并补读历史。只有在线原地替换通道时需另行刷新。
            if (reattached && online && alreadyOnline && !session.retiring && !session.closed) {
                session.onCommandConnectionChanged(true)
                session.retryTimeline()
            }
        }

    /** 所有会话中尚未完成的发送，包含网关确认前的请求。 */
    val hasActiveWork: StateFlow<Boolean> get() = session.hasActiveWork

    /** 只统计当前工作台持有的任务，宿主可合并多个工作台的状态。 */
    val ownedBusyThreadIds: Set<String> get() = session.ownedBusyThreadIds

    /** 选择器返回结果只交给发起它的输入框版本。 */
    val attachmentTargetRevision: Long get() = session.attachmentTargetRevision

    val pendingAttachmentImportCount: Int get() = session.pendingAttachmentImportCount

    fun beginAttachmentImport(count: Int = 1) = session.beginAttachmentImport(count)

    /** 成功、失败或取消都要释放登记。 */
    fun finishAttachmentImport(count: Int = 1) = session.finishAttachmentImport(count)

    /** 助手只等草稿附件的身份就绪，上传和核验仍走原子提交流程。 */
    suspend fun awaitAssistantAttachmentPreparation(timeoutMillis: Long): Boolean = session.awaitAssistantAttachmentPreparation(timeoutMillis)

    /**
     * 槽位按本会话的草稿、仍可能回填的附件和暂存名额计算，不扣整批导入的登记。
     *
     * 导入登记是整批一次性登记的：若把它也算进剩余槽位，一批 3 个文件会因为自己
     * 的登记把槽位减到 0 而互相挤掉。导入方自己按批次裁剪数量即可。
     */
    val availableAttachmentSlots: Int get() = session.availableAttachmentSlots

    val isCurrentThreadUserRenamed: Boolean get() = session.isCurrentThreadUserRenamed

    fun isThreadUserRenamed(threadId: String): Boolean = session.isThreadUserRenamed(threadId)

    fun renameThread(threadId: String, newTitle: String) = session.renameThread(threadId, newTitle)

    fun renameActiveThread(newTitle: String) = session.renameActiveThread(newTitle)

    fun archiveThread(threadId: String, archived: Boolean = true) = session.archiveThread(threadId, archived)

    fun deleteThread(threadId: String) = session.deleteThread(threadId)

    fun selectFolder(folderId: String?) = session.selectFolder(folderId)

    fun createFolder(name: String) = session.createFolder(name)

    fun renameFolder(folderId: String, name: String) = session.renameFolder(folderId, name)

    fun deleteFolder(folderId: String) = session.deleteFolder(folderId)

    fun assignThreadToFolder(threadId: String, folderId: String?) = session.assignThreadToFolder(threadId, folderId)

    fun setThreadSortMode(mode: ConversationSortMode) = session.setThreadSortMode(mode)

    fun reorderThreads(orderedIds: List<String>) = session.onState { session.reorderThreads(orderedIds) }

    /** 工作区在读取排序结果前须等待本次请求真正进入工作台。 */
    suspend fun beginWorkspaceReorder(orderedIds: List<String>) = awaitState { session.reorderThreads(orderedIds) }

    override fun close() = session.onState { session.close() }

    /** 正常账号切换先提交，再等所有旧 IO 收尾；即时认证撤销仍使用同步 close。 */
    suspend fun closeAndAwait() = awaitState { session.closeAndAwait() }

    fun cancel() = close()

    fun updateDebouncePolicy(policy:DebouncePolicy) = session.updateDebouncePolicy(policy)

    fun retryTimeline() = session.onState { session.retryTimeline() }

    fun loadOlderHistory() = session.loadOlderHistory()

    internal fun expandSamePageHistory(threadId: String?, epoch: Long, startId: String) = session.expandSamePageHistory(threadId, epoch, startId)

    internal fun dismissOlderHistoryFailure(id: Long) = session.dismissOlderHistoryFailure(id)

    fun retryPendingDeliveries() = session.retryPendingDeliveries()

    fun refreshThreads() = session.onState { session.refreshThreads() }

    /** 主动刷新时让持有连接的一方等待本次列表读取完成。 */
    fun startThreadRefresh() = if (stateDispatcher == null) session.startThreadRefresh()
        else session.workScope.launch { session.startThreadRefresh()?.join() }

    fun loadCatalog(): Unit = session.loadCatalog(forInput = true)

    /** 宿主交接期间，旧界面已到达的导航和输入仍交给同一会话上下文的新控制器。 */
    fun redirectRetiredNavigation(openThread: (String) -> Unit, editDraft: (String) -> Unit) = session.redirectRetiredNavigation(openThread, editDraft)

    /** 助手已创建的会话可能还没出现在宿主目录中，交接时带上已有的创建凭据。 */
    fun openThreadFromAssistant(sender: WorkbenchController, threadId: String): Boolean =
        session.openThreadFromAssistant(sender.session, threadId)

    fun openThread(threadId: String) = session.onState { session.openThread(threadId) }

    /** 工作区发布和通知跳转要等界面接收会话选择，历史内容仍异步读取。 */
    suspend fun openThreadAndAwaitSelection(threadId: String) = awaitState { session.openThread(threadId) }

    fun createThread() = session.onState { session.createThread() }

    /** 只在同一份草稿仍处于编辑状态时展示电脑的创建或模型错误。 */
    fun reportDraftCreationFailure(epoch: Long, code: String) = reportDraftFailure(epoch, "CONVERSATION_CREATE_FAILED:$code")
    fun reportDraftCatalogFailure(epoch: Long, code: String) = reportDraftFailure(epoch, "MODEL_CATALOG_FAILED:$code")

    /** 读取模型失败只提示仍在查看这一代的会话，保留其他已有提示。 */
    fun reportThreadCatalogFailure(id: String, navigation: Long, code: String) = session.onState {
        session.update { state ->
            if (state.activeThreadId == id && state.timelineRequestEpoch == navigation && state.notice == null) {
                state.copy(notice = "MODEL_CATALOG_FAILED:$code")
            } else state
        }
    }

    private fun reportDraftFailure(epoch: Long, error: String) = session.onState {
        session.update { state ->
            if (state.isDraftSession && state.draftEpoch == epoch && !state.creatingThread && state.notice == null) {
                state.copy(notice = error)
            } else state
        }
    }

    /** 立即呈现空白草稿，宿主确认与输入可并行。 */
    fun startDraftThread(folderId: String? = null) = session.startDraftThread(folderId)

    /** 已验证目录可在切换工作区的本地阶段使用，联网后由正常观察流接替。 */
    suspend fun startWorkspaceDraft(
        catalog: com.openandroidintelligence.conversation.ports.AgentCommandCatalog?,
        transfer: (WorkbenchController) -> Unit = {},
    ) = awaitState {
        session.startDraftThread()
        if (catalog != null && state.value.isDraftSession) session.update { it.copy(catalog = Loadable.Ready(catalog)) }
        transfer(this)
    }

    fun cancelThreadCreation() = session.cancelThreadCreation()

    /** 从卡片来源会话发起动作。仓储认领提交权后，状态仍以观察流为准。 */
    fun submitQuestionAction(
        conversationId: String,
        navigationEpoch: Long,
        questionId: AgentQuestionId,
        action: AgentQuestionAction,
    ) = session.submitQuestionAction(conversationId, navigationEpoch, questionId, action)

    fun decideApproval(approvalId: String, choice: ApprovalChoice) = session.decideApproval(approvalId, choice)

    fun editDraft(text: String) = session.editDraft(text)

    fun editDraft(text: String, expectedEpoch: Long) = session.editDraft(text, expectedEpoch)

    fun editDraftAtVersion(text: String, expectedVersion: Long) = session.editDraftAtVersion(text, expectedVersion)

    fun redirectRetiredDraftEditing(editDraft: (String,Long) -> Unit) = session.redirectRetiredDraftEditing(editDraft)

    /** 编辑器的同步快照只有在同一草稿代次内才可冻结。 */
    fun submitComposerDraft(text: String, expectedEpoch: Long,
        delivery: com.openandroidintelligence.conversation.ports.MessageDeliveryMode): Long? = session.submitComposerDraft(text, expectedEpoch, delivery)

    fun cancelPendingSubmission() = session.cancelPendingSubmission()

    /** 接纳附件选择并开始准备，拒绝时由调用方结算这次导入。 */
    fun addAttachment(selection: com.openandroidintelligence.conversation.ports.LocalAttachmentSelection): Boolean = session.addAttachment(selection)

    /** 等待所有导入完成及可交接的附件通过校验，超时或失败保留原草稿。 */
    suspend fun awaitHandoffAttachments(timeoutMillis: Long): Boolean = session.awaitHandoffAttachments(timeoutMillis)

    /**
     * 打开目标会话后，分别接管助手的非空文字和已校验附件，空字段保留主界面的编辑内容。
     * 交接不会发起发送或创建会话，返回无法迁移的附件数。
     */
    fun adoptAssistantDraft(
        draftText: String,
        attachments: List<com.openandroidintelligence.conversation.model.AttachmentDraft>,
    ): Int = session.adoptAssistantDraft(draftText, attachments)

    /** 读取指定会话的接收版本，准备交接时无需切换当前工作台。 */
    fun assistantHandoffEditorSnapshot(threadId: String?): AssistantHandoffEditorSnapshot? = session.assistantHandoffEditorSnapshot(threadId)

    fun isAssistantHandoffReady(): Boolean = session.isAssistantHandoffReady()

    /**
     * 交给主 App 的草稿快照：文字 + 尚未发送的附件。
     *
     * 只读，不改任何状态；已随发送冻结的附件由原提交持有。
     */
    fun assistantDraftForHandoff(): AssistantDraftSnapshot = session.assistantDraftForHandoff()

    fun canSendVoiceAttachment(expectedThreadId: String?): Boolean = session.canSendVoiceAttachment(expectedThreadId)

    suspend fun sendVoiceAttachment(
        selection: com.openandroidintelligence.conversation.ports.LocalAttachmentSelection,
        expectedThreadId: String?,
    ): Boolean = session.sendVoiceAttachment(selection, expectedThreadId)

    fun removeAttachment(draftId: String) = session.removeAttachment(draftId)

    /** 重试输入栏中的失败附件。 */
    fun retryAttachment(draftId: String) = session.retryAttachment(draftId)

    /** 附件和斜杠命令单独发送，普通文本可合并，但保留每条消息的身份。 */
    fun sendDraft() = session.sendDraft()

    fun sendDraft(delivery: MessageDeliveryMode) = session.sendDraft(delivery)

    /** 返回已经进入本地时间线的消息身份，供助手确认这一次发送。 */
    fun enqueueDraft(delivery: com.openandroidintelligence.conversation.ports.MessageDeliveryMode =
        com.openandroidintelligence.conversation.ports.MessageDeliveryMode.NORMAL): String? = session.enqueueDraft(delivery)

    fun retryLocalRecoveryDraft(clientId: String) = session.retryLocalRecoveryDraft(clientId)

    /** 仅在空的新建页将指定未送达首发原稿取回输入框，不覆盖任何已有草稿。 */
    fun restoreFailedDraftCreation(clientId: String): Boolean = session.restoreFailedDraftCreation(clientId)

    /** 按原提交身份与目标文件夹独立重试失败的首发原稿。 */
    fun retryFailedDraftCreation(clientId: String) = session.retryFailedDraftCreation(clientId)

    /** 用户确认恢复当前会话，保留原身份、内容及批次归属。 */
    fun retryPendingSubmissions() = session.retryPendingSubmissions()

    fun selectCommand(command: String) = session.selectCommand(command)

    fun stopGeneration() = session.stopGeneration()

    fun clearRetainedMediaPreviews() = session.clearRetainedMediaPreviews()

    /**
     * 当前宿主是否装配了下载端口。
     *
     * 没有端口时“保存至本地”按钮不该出现：Dialog 会遮住宿主的 Snackbar，
     * 点了只弹一个用户看不到的 notice，等同于假装保存。
     */
    val downloadsSupported: Boolean get() = session.downloadsSupported

    fun downloadAttachment(attachmentId: String) = session.downloadAttachment(attachmentId)

    /**
     * 按需加载一张历史附件的原图。
     *
     * 缩略图随消息同步，原图却可能有几十 MB：只有用户真的打开大图预览时才去取。
     * 读取有 24MB 硬上限，解码后最长边压到 2048px、JPEG 85 再进缓存；缓存只保留
     * 最近 [originalImageCacheSize] 张，淘汰时清零。整个任务与缩略图/下载共用
     * [mediaEpochs] 与 [mediaTaskCurrent]：附件被删除、账号切换或控制器关闭之后，
     * 迟到的原图不能把界面重新点亮。
     */
    fun requestOriginalImage(attachmentId: String) = session.requestOriginalImage(attachmentId)

    fun dismissNotice() = session.dismissNotice()

    fun onForegrounded() = session.onState { session.onForegrounded() }

    /**
     * 网关投递状态（平台事件流）：原生会话下工作台只订阅 Agent 会话流，收不到
     * `conversation.message.status`，于是"等待 Agent 接收"必须等到首个 token 才消失。
     *
     * 这里只把非终态的 `delivered` 提前显示；**不写 statusRevision**，终态仍由会话流
     * 负责，避免同一个终态被两路事件处理两次。
     */
    fun onGatewayDeliveryStatus(status: VerifiedConversationEvent.MessageStatus) = session.onGatewayDeliveryStatus(status)

    /** 发送、事件确认和结束账号前必须等待真实提交，错误交给调用方处理。 */
    suspend fun flushPendingPersistence() = awaitState { session.flushPendingPersistence() }

    private suspend fun awaitState(action: suspend () -> Unit) {
        val dispatcher = stateDispatcher ?: return action()
        withContext(dispatcher) { action() }
    }

    fun onMirrorRebuilt() = session.onMirrorRebuilt()

}

// 兼容已有通知文本，宿主与界面使用相同的错误码和提示。
internal object WorkbenchNotices {
    const val Busy = "CONVERSATION_BUSY:请等待当前发送和回复结束"
    const val RetryMessage = "SEND_OUTCOME_UNKNOWN:RETRY_MESSAGE"
    const val RetryBatch = "SEND_OUTCOME_UNKNOWN:RETRY_BATCH"
    const val AttachmentLimit = "每条消息最多添加 $MAX_COMPOSER_ATTACHMENTS 个附件，请先移除附件或发送后再添加"
    const val Offline = "OFFLINE_MIRROR:重新连接后可发送，草稿已保留"
    const val Loading = "LOCAL_HISTORY_LOADING:正在恢复本地会话，草稿已保留"
    const val Unverified = "ATTACHMENT_NOT_VERIFIED:请重新选择附件"
    const val Attachment = "[附件]"
    const val BatchDeleted = "SEND_OUTCOME_UNKNOWN:BATCH_DELETED"
    const val BatchAccepted = "SEND_OUTCOME_UNKNOWN:BATCH_ACCEPTED"
    const val Created = "已创建新对话"

    fun download(result: AttachmentDownloadResult): String {
        val recoveryNotice = if (result.recoveryWarningCode == null) "" else "；上次中断的下载尚未恢复，请稍后重试"
        return "已保存到下载/OpenAndroidIntelligence：${result.filename}$recoveryNotice"
    }
}
