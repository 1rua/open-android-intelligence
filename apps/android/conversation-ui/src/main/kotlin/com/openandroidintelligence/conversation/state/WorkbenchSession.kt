package com.openandroidintelligence.conversation.state

import androidx.collection.LruCache
import com.openandroidintelligence.conversation.batch.DebounceBatcher
import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.DraftCreationCheckpoint
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.state.WorkbenchController.NewConversationTimeouts
import com.openandroidintelligence.conversation.state.WorkbenchController.ReplyTimeouts
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore

/** 控制器独占运行态，跨协程的可变字段沿用各自的锁或主线程调度。 */
internal class WorkbenchSession(
    scope: CoroutineScope,
    val repository: ConversationRepository,
    val catalogRepository: AgentCommandCatalogRepository,
    val scopeFactory: () -> ConversationScope,
    val attachmentCoordinator: com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator?,
    debouncePolicy: DebouncePolicy,
    val supportsMessageBatches: Boolean,
    val newConversationTimeouts: NewConversationTimeouts,
    val onActiveThreadChanged: (String?) -> Unit,
    val streamHealthSource: com.openandroidintelligence.conversation.model.StreamHealthSource?,
    val replyTimeouts: ReplyTimeouts,
    var supportsApprovalCards: Boolean,
    val clock: () -> Long,
    val persistence: WorkbenchPersistence?,
    val media: com.openandroidintelligence.conversation.ports.HistoricalMediaPort?,
    val downloads: com.openandroidintelligence.conversation.ports.AttachmentDownloadPort?,
    val mediaDispatcher: CoroutineDispatcher,
    val persistenceDispatcher: CoroutineDispatcher,
    val allowSending: Boolean,
    val languageCode: String,
    val supportsConversationManagement: Boolean,
    var supportsConversationDelete: Boolean,
    var supportsConversationArchive: Boolean,
    var supportsConversationUnarchive: Boolean,
    var supportsConversationRename: Boolean,
    val organizationStoredLocally: Boolean,
    val authoritativeMessageIds: Boolean,
    val externalBusyThreadIds: () -> Set<String>,
    val onClosed: () -> Unit,
    val originalImageCacheSize: Int,
    val originalImageCompressor: (ByteArray) -> ByteArray?,
    val restoreLastThread: Boolean,
    val canReadConversations: () -> Boolean,
    val initialOnline: Boolean,
    val sendAtomPersistence: WorkbenchPersistence?,
    val readingProgress: ConversationReadingProgressStore,
    var supportsSteering: Boolean = true,
    val lazyDraftCreation: Boolean = false,
    val stateDispatcher: CoroutineDispatcher? = null,
) {
    val controllerJob = SupervisorJob(scope.coroutineContext[Job])
    // 控制器协程里的未捕获异常只应结束这一条订阅，而不是带走整个进程：
    // 事件投影出错是「这一帧没应用上」，不是「App 该退出」。
    private val stateContext = stateDispatcher ?: kotlin.coroutines.EmptyCoroutineContext
    val workScope = CoroutineScope(scope.coroutineContext + stateContext + controllerJob + CoroutineExceptionHandler { _, failure ->
        GatewayLog.e("OaiWorkbench", "workbench coroutine failed: ${failure.javaClass.simpleName}: ${failure.message}")
    })

    val mutableState = MutableStateFlow(WorkbenchUiState(approvalCardsSupported = supportsApprovalCards,
        isOnline=allowSending && initialOnline,
        conversationManagementSupported=supportsConversationManagement,
        conversationDeleteSupported=supportsConversationDelete,
        conversationArchiveSupported=supportsConversationArchive,
        conversationUnarchiveSupported=supportsConversationUnarchive,
        conversationRenameSupported=supportsConversationRename,
        organizationStoredLocally=organizationStoredLocally,
        steeringSupported=supportsSteering))
    val state: StateFlow<WorkbenchUiState> = mutableState.asStateFlow()
    var conversationNoticeText: (Int) -> String? = { null }
    val localConversationScope: ConversationScope get() = scopeFactory()

    @Volatile var remoteConversationOnline = initialOnline
    @Volatile var remoteSendSupported = true
    @Volatile var observedStreamHealth: com.openandroidintelligence.conversation.model.StreamHealth? = null

    var localSendRecoveryClock: () -> Long = android.os.SystemClock::elapsedRealtime
    val localSendRecovery = WorkbenchLocalSendRecovery { localSendRecoveryClock() }
    var localSendRecoveryExpiry: Job? = null

    val activeWork = WorkbenchActiveWork()
    val hasActiveWork: StateFlow<Boolean> = activeWork.active
    val ownedBusyThreadIds: Set<String> get() = managementBusyThreadIds(mutableState.value)
    var attachmentTargetRevision: Long = 0

    val attachmentPreparations = MutableStateFlow(0)
    // 选择器在解析整批 URI 前登记，发送和交接都不能把尚未进草稿的文件当成空列表。
    val pendingAttachmentImports = MutableStateFlow(0)
    val pendingAttachmentImportCount: Int get() = pendingAttachmentImports.value
    val availableAttachmentSlots: Int get() =
        (MAX_COMPOSER_ATTACHMENTS - occupiedAttachmentSlots() - attachmentPreparations.value).coerceAtLeast(0)

    /** 待合并和已冻结的发送批次。 */
    val submittingBatches=mutableSetOf<String>()
    val frozenBatches=LinkedHashMap<String,SavedBatch>()
    val collectingUnits=LinkedHashMap<String,Pair<String,OutgoingMessage>>()

    val mirrored = LinkedHashMap<String, TimelineMessage>()
    val executionFacts = LinkedHashMap<Pair<String, String>, NativeExecutionFacts>()
    val turnFileChanges = WorkbenchTurnFileChanges(MAX_TURN_FILE_CHANGES)
    val provisionalGenerationAliases = LinkedHashMap<Pair<String, String>, String>()
    val executionStepArrivalOrder = LinkedHashMap<Triple<String, String, String>, Long>()
    val mirroredArrivalOrder = LinkedHashMap<Pair<String, String>, Long>()
    var nextArrivalOrder = 0L

    val sendAtomsByThread = LinkedHashMap<String, LinkedHashMap<String, LocalSendAtom>>()
    val sendAtomsMutex=Mutex()
    var sendAtomsEpoch=0L
    val snapshotDeletedIdsByThread = LinkedHashMap<String, MutableSet<String>>()
    var cancelledSendPersistenceFailure: Throwable? = null

    val mirroredRevisions = LinkedHashMap<String, Long>()
    val timelineEvents = WorkbenchTimelineEvents(mirrored, mirroredRevisions)
    val timelineReplies = WorkbenchTimelineReplies(mirrored, timelineEvents, authoritativeMessageIds) { mutableState.value.pendingBatch }
    val streamPresentations = mutableMapOf<String, MessageStreamPresentation>()
    @Volatile var threadEpoch = 0L
        set(value) {
            // 两个不同的空白页会话号都为空，按页面代次隔离回执。
            if (field != value) commandFeedback.value = null
            field = value
        }
    val historyWindow = WorkbenchHistoryWindow()
    var openingHistoryEpoch: Long? = null
    var unverifiedRecentHistoryEpoch: Long? = null
    var historyFailureFallbackEpoch: Long? = null
    val showingIncompleteHistoryFallback: Boolean
        get() = historyFailureFallbackEpoch == threadEpoch && unverifiedRecentHistoryEpoch == threadEpoch
    val openingPresentationIdentities = hashSetOf<String>()
    val openingSubmissionClients = hashSetOf<String>()
    val openingLiveFailureMessageIds = hashSetOf<String>()
    val openingLiveFailureReceiptIds = hashSetOf<String>()

    val messageStatusRevisions = LinkedHashMap<String, Long>()
    val messageStatusesById = LinkedHashMap<String, MessageStatusReceipt>()
    val messageStatusesByClientId = LinkedHashMap<String, MessageStatusReceipt>()
    val activeEventApplyCount = MutableStateFlow(0)

    val renderedEntryCache = LinkedHashMap<String, RenderedTimelineEntry>()
    val renderedEntryCacheLimit = 512
    val timelineSnapshots = LinkedHashMap<Pair<ConversationScope, String>, CachedTimeline>(16, .75f, true)
    val timelineSnapshotBudget = Runtime.getRuntime().maxMemory() / 64L

    /** 已应用的事件身份供重连重放去重。 */
    val handledEventIds = LinkedHashSet<String>()
    val committingEventIds = LinkedHashSet<String>()

    val attachmentJobs = LinkedHashMap<String, Job>()
    val attachmentPreviews = LinkedHashMap<String, ByteArray>()

    val mediaPresentation = LinkedHashMap<HistoricalAttachmentKey, MediaPresentation>()
    val mediaOwners = LinkedHashMap<HistoricalAttachmentKey, String>()
    val mediaJobs = LinkedHashMap<HistoricalAttachmentKey, Job>()
    val downloadJobs = LinkedHashMap<HistoricalAttachmentKey, Job>()
    val originalJobs = LinkedHashMap<HistoricalAttachmentKey, Job>()
    val localArchiveJobs = LinkedHashMap<String, Job>()
    val deletedMedia = linkedSetOf<HistoricalAttachmentKey>()

    val mediaDeletions = LinkedHashMap<MediaMessageKey, MediaDeletion>()
    val mediaContentRevisions = LinkedHashMap<MediaMessageKey, Long>()
    val mediaEpochs = LinkedHashMap<HistoricalAttachmentKey, Long>()
    val preSubmittedMedia=linkedSetOf<HistoricalAttachmentKey>()
    val mediaParallelism = Semaphore(2)

    /** 只保存有限的进程内缩略图；会话切换不能丢图，也不能借用其他账号或会话的图片。 */
    val historicalAttachments = object : LruCache<HistoricalAttachmentKey, HistoricalAttachmentPreview>(MAX_HISTORY_ATTACHMENT_PREVIEWS) {
        override fun entryRemoved(evicted: Boolean, key: HistoricalAttachmentKey, oldValue: HistoricalAttachmentPreview, newValue: HistoricalAttachmentPreview?) {
            oldValue.attachment.previewBytes?.takeIf { it !== newValue?.attachment?.previewBytes }?.fill(0)
        }
    }

    /**
     * 已加载原图的最近使用缓存。
     *
     * 与缩略图缓存分开：缩略图预算按「30 条消息 × 256KB」计算，而一张按展示尺寸
     * 压缩后的原图仍有数百 KB，两者不是同一个量级。只在打开大图预览时填充，最多
     * 保留 [originalImageCacheSize] 张；淘汰和关闭时把字节清零，不把照片留在堆里。
     */
    val originalImages = object : LruCache<HistoricalAttachmentKey, ByteArray>(originalImageCacheSize) {
        override fun entryRemoved(evicted: Boolean, key: HistoricalAttachmentKey, oldValue: ByteArray, newValue: ByteArray?) {
            if (oldValue !== newValue) oldValue.fill(0)
        }
    }

    /** 关闭后禁止通过导航或发送重新启动订阅。 */
    @Volatile var closed = false
    @Volatile var retiring = false

    var eventJob: Job? = null
    var timelineJob: Job? = null
    // 同一会话的缺口尚未补齐时，接连断流和读取超时共用恢复次数。
    var deliveryGapAttempts = 0
    var healthJob: Job? = null
    var generationJob:Job?=null

    var checkpointJob: Job? = null
    // 保留捕获时的存储归属，换页或断线后仍向原工作区保存。
    val pendingDraftWrites = java.util.concurrent.ConcurrentHashMap<String, DraftCreationCheckpoint>()
    var pendingCheckpoint: WorkbenchCheckpoint? = null
    var savedCheckpoint: WorkbenchCheckpoint? = null
    var checkpointFailure: Throwable? = null
    /** 每次真实 checkpoint 写入都有独立代次，不能用草稿版本代替事件/队列快照身份。 */
    var checkpointAttempt = 0L
    var checkpointFailureNotice: CheckpointFailureNotice? = null
    /** 按重试对象的身份交接，旧订阅不能清掉新订阅的故障。 */
    val pendingEventCommit = MutableStateFlow<PendingEventCommit?>(null)
    /** 订阅交接时已收取的下一帧没有重放保证。仅在补写期间保护这一帧。 */
    val retryDelivery = Mutex()

    val persistenceFailureDiagnostics = mutableMapOf<PersistenceFailurePhase, String>()

    var closingJobs: List<Job> = emptyList()
    val persistenceLifecycleMutex = Mutex()
    var persistenceRetired = false
    var retirementFailure: Throwable? = null

    /** 被网关受理的轮次独立计时。 */
    var replyWatchdog: Job? = null
    var awaitingReply: ReplyWatchdogTarget? = null

    @Volatile var activeThreadId: String? = null
        set(value) {
            if (field != null && field != value) readingProgress.requestFlush()
            if (field != value) commandFeedback.value = null
            field = value
        }

    val catalogLock = Any()
    var catalogTarget: CatalogTarget? = null
    var catalogRequestEpoch = 0L
    var catalogEventRevision = 0L
    var catalogLoadJob: Job? = null
    var catalogEventJob: Job? = null
    val pendingCommands = mutableMapOf<Long, String?>()
    val commandFeedback = MutableStateFlow<CommandFeedback?>(null)
    var commandConnectionRevision = 0L

    /** 单份旧草稿暂不展示；初始化刷新不能用空白页把它覆盖。 */
    var deferredThreadCheckpoint: WorkbenchCheckpoint? = null
    var retiredThreadSelection: ((String) -> Unit)? = null
    var retiredDraftEditing: ((String) -> Unit)? = null
    var retiredVersionedDraftEditing: ((String,Long) -> Unit)? = null
    var retiredDraftVersion: Long? = null

    var threadRequestEpoch = 0L
    var organizationMutationEpoch = 0L
    var threadsSnapshotRevision: Long? = null
    var managementJob: Job? = null
    /** 已确认删除的会话不能被重放事件重新打开。 */
    val deletedThreads = mutableSetOf<String>()

    var pendingCreation: PendingCreation? = null
    var creationSendJob: Job? = null
    /** 源会话收到助手回复后开始等待创建回执。 */
    var creationGraceJob: Job? = null

    // 已结束的创建意图仍可关联迟到回执，避免移动用户当前的会话。
    val settledCreations = ArrayDeque<SettledCreation>()
    val creationReceipts = LinkedHashMap<String, CreationReceipt>()

    /** 同一份空白草稿的多次首次发送共享一次会话创建；跨草稿严禁复用。 */
    var bootstrapJob: Deferred<Result<String>>? = null
    var bootstrapJobEpoch: Long? = null
    var bootstrapAttemptRef: CreationAttemptRef? = null
    var unconfirmedConversationCreation: ConversationCreationAttempt? = null
    /** 创建回执先于目录落盘时保留权威身份，首次被完整目录收录后交回目录管理。 */
    val creationsAwaitingCatalog = linkedMapOf<Pair<ConversationScope, String>, ConversationSummary>()
    val pendingFolderAssignments = LinkedHashMap<String, String>()
    var folderAssignmentJob: Job? = null
    var folderAssignmentScope: ConversationScope? = null

    var draftRevision = 0L
    var userDraftUpdate = false

    val finishedGenerations = LinkedHashMap<Pair<String,String>, GenerationState>()
    val inactiveGenerations = InactiveGenerationProgress()
    val turnFailureRows = linkedMapOf<Pair<String, String>, TimelineEntry>()
    /** 消息状态与取消回执独立持久化。 */
    val cancelledGenerations = LinkedHashSet<Pair<String, String>>()
    val requestedCancellations = LinkedHashMap<Pair<String, String>, PendingCancellation>()
    var unconfirmedCancellationRevision: Long? = null
    val messageGenerations = LinkedHashMap<Pair<String, String>, MessageGeneration>()

    val legacyTerminalBarriers = LinkedHashMap<String,Long>()
    val retiredLegacyMessageIds = LinkedHashSet<Pair<String,String>>()
    var generationFactRevision = 0L
    var observedGeneration: ObservedGeneration? = null

    var pendingSubmission: DraftSubmission? = null
    val waitingAttachmentSubmissions = linkedMapOf<String, FrozenAttachmentSubmission>()
    val composerDrafts = linkedMapOf<String?, SavedComposerDraft>()
    val recoveredAttachmentSubmissions = linkedMapOf<String, DraftSubmission>()
    val failedDraftCreations = linkedMapOf<String, FailedDraftCreation>()
    /** 各草稿页显式点选的命令/技能词元快照，发送或编辑破坏边界后立即清除。 */
    val selectedDraftCommands = mutableMapOf<String?, SelectedDraftCommand>()

    var failedSubmission: DraftSubmission? = null
    val inFlightAttachmentSubmissions = mutableMapOf<String, Pair<String?, List<String>>>()
    val nativePendingSubmissions = mutableMapOf<String, NativePendingSubmission>()

    val userRenamedThreads = mutableSetOf<String>()

    val approvalLock = Any()
    val approvalCards = LinkedHashMap<String, ApprovalCardState>()
    val approvalFallbacks = LinkedHashMap<String, ApprovalCardState.TextOnly>()
    val pendingDeliveryDrainJobs = LinkedHashMap<String, Job>()
    val isCurrentThreadUserRenamed: Boolean
        get() = activeThreadId?.let { userRenamedThreads.contains(it) } ?: false

    val batcher = DebounceBatcher(
        scope = workScope,
        policy = debouncePolicy,
        onFlush = { conversationScope, conversationId, messages ->
            submitBatch(conversationScope, conversationId, messages)
        },
    )

    /** 主动发送的身份独立于宿主首帧；空 generation 不是旧回执的通行证。 */
    val localTurnClientsByThread = linkedMapOf<String, Set<String>>()
    val downloadsSupported: Boolean get() = downloads != null

    init {
        startWorkbench()
    }
}

/** 连接回调可能持有宿主的锁。排入状态线程，不在后台阻塞等待界面回调。 */
internal fun WorkbenchSession.onState(action: () -> Unit) {
    val dispatcher = stateDispatcher
    if (dispatcher == null || !dispatcher.isDispatchNeeded(workScope.coroutineContext)) action()
    else workScope.launch { action() }
}
