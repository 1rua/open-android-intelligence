package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.batch.DebounceBatcher
import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.ApprovalSubmissionOutcome
import com.openandroidintelligence.conversation.model.ApprovalSubmissionResult
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.LocalTimelineFailure
import com.openandroidintelligence.conversation.model.mergeLocalSendAtoms
import com.openandroidintelligence.conversation.model.reconcileSnapshotDeletions
import com.openandroidintelligence.conversation.model.OriginalImageState
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.workbench.OriginalImagePolicy
import com.openandroidintelligence.conversation.workbench.ConversationTitleResolver
import com.openandroidintelligence.conversation.workbench.compressOriginalImageForViewer
import com.openandroidintelligence.conversation.workbench.readOriginalBytes
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.retryWhen
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureException
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.model.toOutcome
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.AgentMessageErrorCode
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.GenerationSnapshot
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.RecoveryDispatch
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationFolder
import com.openandroidintelligence.conversation.ports.ConversationSortMode
import com.openandroidintelligence.conversation.ports.completeConversations
import com.openandroidintelligence.conversation.ports.sort
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import androidx.collection.LruCache

/**
 * The workbench state holder: the single owner of what the conversation
 * screens render.
 *
 * Every state here is either typed from a repository result or from a domain
 * event the Gateway actually sent. There is no path that manufactures a
 * message, a title or a terminal generation state locally.
 */
class WorkbenchController(
    scope: CoroutineScope,
    private val repository: ConversationRepository,
    private val catalogRepository: AgentCommandCatalogRepository,
    private val scopeFactory: () -> ConversationScope,
    private val attachmentCoordinator: com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator? = null,
    debouncePolicy: DebouncePolicy = DebouncePolicy(),
    private val supportsMessageBatches: Boolean = false,
    /** Legacy slash-command capability; the new-thread button uses the Gateway endpoint. */
    @Suppress("unused") private val supportsAgentCommandNew: Boolean = false,
    /** How long the phone waits for the Agent to answer `/new`. */
    private val newConversationTimeouts: NewConversationTimeouts = NewConversationTimeouts(),
    /** Reports the active thread so cancellation and events scope to the right conversation. */
    private val onActiveThreadChanged: (String?) -> Unit = {},
    /** The reply channel's health, when the repository can report it. */
    private val streamHealthSource: com.openandroidintelligence.conversation.model.StreamHealthSource? = null,
    /** Injectable wall clock and sleeper so the reply watchdog is testable. */
    private val replyTimeouts: ReplyTimeouts = ReplyTimeouts(),
    /** 只在宿主协商支持后展示可答复的审批卡片。 */
    private var supportsApprovalCards: Boolean = false,
    /** Wall clock, injectable so a countdown can be advanced by a test. */
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val persistence: WorkbenchPersistence? = null,
    private val media: com.openandroidintelligence.conversation.ports.HistoricalMediaPort? = null,
    private val downloads: com.openandroidintelligence.conversation.ports.AttachmentDownloadPort? = null,
    private val mediaDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val persistenceDispatcher: CoroutineDispatcher = mediaDispatcher,
    private val allowSending: Boolean = true,
    private val languageCode: String = "zh-CN",
    private val supportsConversationManagement: Boolean = false,
    private var supportsConversationDelete: Boolean = supportsConversationManagement,
    private var supportsConversationArchive: Boolean = supportsConversationManagement,
    private var supportsConversationUnarchive: Boolean = supportsConversationArchive,
    private var supportsConversationRename: Boolean = true,
    private val organizationStoredLocally: Boolean = false,
    /** Native hosts own stable message IDs even when no client submission ID is available. */
    private val authoritativeMessageIds: Boolean = false,
    private val externalBusyThreadIds: () -> Set<String> = { emptySet() },
    private val onClosed: () -> Unit = {},
    /**
     * 原图缓存最多保留几张。
     *
     * 默认 3 张（规格 3.4）；测试注入更小的值即可验证淘汰与清零，而不必加载真图。
     */
    private val originalImageCacheSize: Int = OriginalImagePolicy.CacheEntries,
    /** 原图压缩可在测试注入，24 MB 读取和 2048 px 显示上限由调用前后校验。 */
    private val originalImageCompressor: (ByteArray) -> ByteArray? =
        { bytes -> compressOriginalImageForViewer(bytes) },
    /** 冷启动可保留历史缓存，同时让用户从空白页开始。 */
    private val restoreLastThread: Boolean = true,
    /** 只读取宿主现有的 Agent 就绪状态；等待发现时不发起远端读取。 */
    private val canReadConversations: () -> Boolean = { true },
    /** Cache-First 冷启动阶段以离线只读态构造，后台建链成功后原地升级为在线态。 */
    private val initialOnline: Boolean = allowSending,
    /** 发送记录可借用宿主镜像，工作台 checkpoint 及镜像关闭仍由持有者管理。 */
    private val sendAtomPersistence: WorkbenchPersistence? = persistence,
) : AutoCloseable {
    private val controllerJob=SupervisorJob(scope.coroutineContext[Job])
    // 控制器协程里的未捕获异常只应结束这一条订阅，而不是带走整个进程：
    // 事件投影出错是「这一帧没应用上」，不是「App 该退出」。
    private val workScope=CoroutineScope(scope.coroutineContext+controllerJob+CoroutineExceptionHandler { _, failure ->
        GatewayLog.e("OaiWorkbench", "workbench coroutine failed: ${failure.javaClass.simpleName}: ${failure.message}")
    })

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

    private val _state = MutableStateFlow(WorkbenchUiState(approvalCardsSupported = supportsApprovalCards,
        isOnline=allowSending && initialOnline,
        conversationManagementSupported=supportsConversationManagement,
        conversationDeleteSupported=supportsConversationDelete,
        conversationArchiveSupported=supportsConversationArchive,
        conversationUnarchiveSupported=supportsConversationUnarchive,
        conversationRenameSupported=supportsConversationRename,
        organizationStoredLocally=organizationStoredLocally))
    val state: StateFlow<WorkbenchUiState> = _state.asStateFlow()
    /** 由平台注入资源解析，调用端在界面和助手帧中共用解析后的提示。 */
    var conversationNoticeText: (Int) -> String? = { null }
    /** 本地浏览位置归属不随同账号连接所有者重建而变化。 */
    val localConversationScope: ConversationScope get() = scopeFactory()
    @Volatile private var remoteConversationOnline = initialOnline
    @Volatile private var remoteSendSupported = true

    internal var localSendRecoveryClock: () -> Long = android.os.SystemClock::elapsedRealtime
    private val localSendRecovery = WorkbenchLocalSendRecovery { localSendRecoveryClock() }
    private var localSendRecoveryExpiry: Job? = null

    /** 短时网络故障可以暂存本次发送；传 0 立即结束等待。 */
    fun setRemoteConversationOnline(online: Boolean, localSendRecoveryMillis: Long? = null) {
        if (closed || retiring) return
        onRemoteConnectivityChanged(online, localSendRecoveryMillis)
    }

    private fun onRemoteConnectivityChanged(online: Boolean, recoveryMillis: Long?, recoverOnConnect: Boolean = false) {
        val wasOnline = remoteConversationOnline
        remoteConversationOnline = online
        if (!online && wasOnline) cancelLocalRecoveryDraft(restoreComposer = false)
        if (!online) localSendRecovery.onDisconnect(wasOnline, recoveryMillis.takeIf { remoteSendSupported })
        refreshAfterConnectivityChange(online, wasOnline, recoverOnConnect)
    }
    fun updateRemoteCapabilities(online: Boolean, send: Boolean, delete: Boolean, archive: Boolean,
        rename: Boolean, approvals: Boolean, unarchive: Boolean = false) {
        if (closed || retiring || remoteConversationOnline == online && remoteSendSupported == send &&
            supportsConversationDelete == delete && supportsConversationArchive == archive &&
            supportsConversationRename == rename && supportsApprovalCards == approvals &&
            supportsConversationUnarchive == unarchive) return
        GatewayLog.protocolEvidence("conversation.connection",mapOf("wasOnline" to remoteConversationOnline,"online" to online,"canSend" to send))
        remoteSendSupported = send
        supportsConversationDelete = delete
        supportsConversationArchive = archive
        supportsConversationRename = rename
        supportsConversationUnarchive = unarchive
        supportsApprovalCards = approvals
        onRemoteConnectivityChanged(online, null, recoverOnConnect = true)
    }
    private val activeWork = WorkbenchActiveWork()
    /** Live sends across every conversation, including work not yet acknowledged by the Gateway. */
    val hasActiveWork: StateFlow<Boolean> = activeWork.active
    /** Excludes other surfaces so a host can combine controllers without feeding busy state back. */
    val ownedBusyThreadIds: Set<String> get() = managementBusyThreadIds(_state.value)
    /** Picker results belong to the exact composer that launched them. */
    var attachmentTargetRevision: Long = 0
        private set
    private val attachmentPreparations = MutableStateFlow(0)
    // 选择器在解析整批 URI 前登记，发送和交接都不能把尚未进草稿的文件当成空列表。
    private val pendingAttachmentImports = MutableStateFlow(0)

    val pendingAttachmentImportCount: Int get() = pendingAttachmentImports.value

    fun beginAttachmentImport(count: Int = 1) {
        if (count > 0) pendingAttachmentImports.update { it + count }
    }

    /** 成功、失败或取消都要释放登记。 */
    fun finishAttachmentImport(count: Int = 1) {
        if (count > 0) pendingAttachmentImports.update { (it - count).coerceAtLeast(0) }
    }

    /** 助手只等草稿附件的身份就绪，上传和核验仍走原子提交流程。 */
    suspend fun awaitAssistantAttachmentPreparation(timeoutMillis: Long): Boolean = withTimeoutOrNull(timeoutMillis) {
        combine(pendingAttachmentImports, attachmentPreparations) { imports, preparations -> imports + preparations }
            .first { it == 0 }
        isAssistantHandoffReady()
    } ?: false

    /**
     * 槽位按本会话的草稿、仍可能回填的附件和暂存名额计算，不扣整批导入的登记。
     *
     * 导入登记是整批一次性登记的：若把它也算进剩余槽位，一批 3 个文件会因为自己
     * 的登记把槽位减到 0 而互相挤掉。导入方自己按批次裁剪数量即可。
     */
    val availableAttachmentSlots: Int get() =
        (MAX_COMPOSER_ATTACHMENTS - occupiedAttachmentSlots() - attachmentPreparations.value).coerceAtLeast(0)

    private fun occupiedAttachmentSlots(): Int = buildSet {
        _state.value.attachments.forEach { add(it.id.value) }
        waitingAttachmentSubmissions.values.filter { it.submission.conversationId == activeThreadId }
            .forEach { addAll(it.submission.attachmentIds) }
        inFlightAttachmentSubmissions.values.filter { it.first == activeThreadId }.forEach { addAll(it.second) }
        nativePendingSubmissions.values.filter { it.threadId == activeThreadId }.forEach { addAll(it.attachmentIds) }
    }.size

    /** Server-mirrored messages for the active thread, by message id. */
    private val submittingBatches=mutableSetOf<String>()
    private val frozenBatches=LinkedHashMap<String,SavedBatch>()
    private val collectingUnits=LinkedHashMap<String,Pair<String,OutgoingMessage>>()
    private val mirrored = LinkedHashMap<String, TimelineMessage>()
    private data class NativeExecutionFacts(
        val revision: Long,
        val occurredAt: Long,
        val steps: List<NativeExecutionStep>,
        val presentationOrigins: Map<String, StreamPresentationOrigin>,
        val clientMessageId: String?,
        val userMessageId: String?,
    )
    // Native tool observations are view facts, not Assistant messages. They must
    // never enter mirrored history or its message/content revision domain.
    private val executionFacts = LinkedHashMap<Pair<String, String>, NativeExecutionFacts>()
    private val turnFileChanges = WorkbenchTurnFileChanges(MAX_TURN_FILE_CHANGES)
    private val provisionalGenerationAliases = LinkedHashMap<Pair<String, String>, String>()
    private val executionStepArrivalOrder = LinkedHashMap<Triple<String, String, String>, Long>()
    private val mirroredArrivalOrder = LinkedHashMap<Pair<String, String>, Long>()
    private var nextArrivalOrder = 0L
    private val sendAtomsByThread = LinkedHashMap<String, LinkedHashMap<String, LocalSendAtom>>()
    private val sendAtomsMutex=Mutex()
    private var sendAtomsEpoch=0L
    private val snapshotDeletedIdsByThread = LinkedHashMap<String, MutableSet<String>>()

    private fun recordMessageArrival(threadId: String, messageId: String) {
        val key = threadId to messageId
        if (key !in mirroredArrivalOrder) {
            mirroredArrivalOrder[key] = ++nextArrivalOrder
        }
    }

    private fun preserveOrderSequence(incoming: TimelineMessage): TimelineMessage {
        val existingOrder = mirrored[incoming.id]?.orderSequence
        return if (incoming.orderSequence == null && existingOrder != null) {
            incoming.copy(orderSequence = existingOrder)
        } else {
            incoming
        }
    }

    /**
     * 控制器镜像写入的单一权威投影闸门：
     * 所有远端快照、本地缓存恢复、实时事件和本地发送受理写入 `mirrored` 前均统一经由此处
     * 叠加最新状态并通过 [ContextInjectionFilter.projectMessage] 过滤与剥离，杜绝单点漏过滤。
     */
    private fun projectForMirror(rawMessage: TimelineMessage): TimelineMessage? {
        val withStatus = withLatestMessageStatus(rawMessage)
        if (withStatus.isDeleted) return null
        return ContextInjectionFilter.projectMessage(withStatus)
    }

    private fun retractMirroredProjection(messageId: String, revision: Long): Boolean =
        timelineEvents.retractProjection(messageId, revision) { streamPresentations.remove(it) }

    private fun snapshotProjectionRows(threadId: String, page: TimelinePage, older: Boolean = false): List<TimelineMessage> {
        page.projectionRetractions.forEach { (id, revision) ->
            if (id !in page.deletedMessageIds && snapshotDeletedIdsByThread[threadId]?.contains(id) != true) {
                retractMirroredProjection(id, revision)
            }
        }
        val rows = timelineEvents.visibleSnapshotRows(page) { isRemoteBodyDeleted(threadId, it) }
        if (older) return rows
        rows.forEach { row ->
            if (!row.isDeleted && row.isFailureDiagnostic()) row.generationId?.let { generationId ->
                rememberExecutionTerminal(threadId, generationId, GenerationState.FAILED)
            }
        }
        return rows
    }

    private fun isRemoteBodyDeleted(threadId: String, row: TimelineMessage): Boolean =
        !row.isDeleted && row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE &&
            MediaMessageKey(scopeFactory(),threadId,row.id) in mediaDeletions

    private fun replacesUnverifiedProjection(message: TimelineMessage): Boolean = timelineEvents.replacesUnverifiedProjection(message)

    private fun restoreMirroredRevisions(messages: List<TimelineMessage>, revisions: Map<String, Long>) =
        timelineEvents.restoreRevisions(messages, revisions)

    private fun ingestMirroredMessage(
        threadId: String,
        rawMessage: TimelineMessage,
        revisionOverride: Long? = null,
        presentationOrigin: StreamPresentationOrigin = StreamPresentationOrigin.SNAPSHOT,
        removeIfFiltered: Boolean = true,
    ): TimelineMessage? {
        val projected = projectForMirror(rawMessage)
        if (projected == null) {
            if (removeIfFiltered) {
                mirrored.remove(rawMessage.id)
                mirroredRevisions.remove(rawMessage.id)
            }
            return null
        }
        val targetRevision = if (projected.bodyOrigin == MessageBodyOrigin.UNVERIFIED) 0L
            else revisionOverride ?: projected.contentRevision ?: 0L
        val previousRevision = if (replacesUnverifiedProjection(projected)) 0L else mirroredRevisions[projected.id] ?: 0L
        val origin = displayOrigin(threadId, presentationOrigin, projected.id,
            projected.generationId, projected.clientMessageId?.value)
        streamPresentations[projected.id] = updatedMessageStreamPresentation(
            projected, targetRevision, origin, presentationOrigin,
            mirrored[projected.id], streamPresentations[projected.id],
        )
        recordMessageArrival(threadId, projected.id)
        mirrored[projected.id] = preserveOrderSequence(projected)
        mirroredRevisions[projected.id] = maxOf(previousRevision, targetRevision)
        return projected
    }

    /** 同步界面路径只读投影；未装载状态由 historyHydrated 明确表示。 */
    private fun atomsFor(threadId: String): Map<String,LocalSendAtom> = sendAtomsByThread[threadId].orEmpty()

    private fun canonicalStepId(stepId: String): String = workbenchCanonicalStepId(stepId)

    private data class ExecutionRecordPlan(
        val event: VerifiedConversationEvent.ExecutionStepsUpdated,
        val targetKey: Pair<String, String>,
        val incomingStepIds: Set<String>,
        val merge: WorkbenchExecutionMerge,
    )

    private fun recordExecutionFacts(event: VerifiedConversationEvent.ExecutionStepsUpdated) {
        if (!workbenchValidExecutionEvent(event)) return
        val key = event.conversationId.value to event.generationId
        val previous = executionFacts[key]
        if (!acceptExecutionFacts(event, previous)) return
        val incomingStepIds = event.steps.mapTo(hashSetOf()) { canonicalStepId(it.stepId) }
        val provisional = ToolCallPairing.isProvisionalGenerationId(event.generationId)
        val overlaps = overlappingExecutionFacts(event, incomingStepIds, provisional)
        val targetKey = executionTargetKey(key, provisional, overlaps)
        val targetPrevious = executionFacts[targetKey]
        val merge = createExecutionMerge(event, targetPrevious)
        val plan = ExecutionRecordPlan(event, targetKey, incomingStepIds, merge)
        if (!provisional) {
            overlaps.forEach { (provisionalKey, facts) -> mergeProvisionalExecutionFacts(plan, provisionalKey, facts) }
        } else if (targetKey != key) {
            rememberProvisionalGenerationAlias(event.conversationId.value, event.generationId, targetKey.second)
        }
        targetPrevious?.steps?.forEach { merge.addCanonicalStep(workbenchCanonicalStep(it)) }
        recordIncomingExecutionSteps(plan)
        val revision = maxOf(targetPrevious?.revision ?: 0L, event.executionRevision)
        executionFacts[targetKey] = NativeExecutionFacts(
            revision, merge.occurredAt, merge.steps.values.toList(), merge.origins,
            merge.clientMessageId, merge.userMessageId,
        )
    }

    private fun createExecutionMerge(
        event: VerifiedConversationEvent.ExecutionStepsUpdated,
        previous: NativeExecutionFacts?,
    ): WorkbenchExecutionMerge = WorkbenchExecutionMerge(
        occurredAt = previous?.occurredAt ?: event.occurredAt,
        clientMessageId = previous?.clientMessageId ?: event.clientMessageId?.takeIf { it.isNotBlank() },
        userMessageId = previous?.userMessageId ?: event.userMessageId?.takeIf { it.isNotBlank() },
        previousOrigins = previous?.presentationOrigins.orEmpty(),
    )

    private fun acceptExecutionFacts(
        event: VerifiedConversationEvent.ExecutionStepsUpdated,
        previous: NativeExecutionFacts?,
    ): Boolean {
        if (previous == null) return true
        if (!workbenchAcceptsExecutionRevision(event, previous.revision, previous.steps)) return false
        if (workbenchExecutionPromptConflicts(previous.clientMessageId, event.clientMessageId)) return false
        return !workbenchExecutionPromptConflicts(previous.userMessageId, event.userMessageId)
    }

    private fun overlappingExecutionFacts(
        event: VerifiedConversationEvent.ExecutionStepsUpdated,
        incomingStepIds: Set<String>,
        incomingIsProvisional: Boolean,
    ): List<Map.Entry<Pair<String, String>, NativeExecutionFacts>> = executionFacts.entries.filter { (key, facts) ->
        key.first == event.conversationId.value && key.second != event.generationId &&
            (incomingIsProvisional || ToolCallPairing.isProvisionalGenerationId(key.second)) &&
            facts.steps.any { canonicalStepId(it.stepId) in incomingStepIds }
    }

    private fun executionTargetKey(
        key: Pair<String, String>,
        incomingIsProvisional: Boolean,
        overlaps: List<Map.Entry<Pair<String, String>, NativeExecutionFacts>>,
    ): Pair<String, String> {
        if (!incomingIsProvisional) return key
        return overlaps.firstOrNull { (otherKey, _) ->
            !ToolCallPairing.isProvisionalGenerationId(otherKey.second)
        }?.key ?: key
    }

    private fun mergeProvisionalExecutionFacts(
        plan: ExecutionRecordPlan,
        provisionalKey: Pair<String, String>,
        facts: NativeExecutionFacts,
    ) {
        val remaining = mergeProvisionalExecutionSteps(plan, provisionalKey, facts)
        plan.merge.mergeMetadata(facts.occurredAt, facts.clientMessageId, facts.userMessageId)
        if (remaining.isEmpty()) {
            executionFacts.remove(provisionalKey)
        } else {
            executionFacts[provisionalKey] = facts.copy(
                steps = remaining,
                presentationOrigins = facts.presentationOrigins.filterKeys { it !in plan.incomingStepIds },
            )
        }
        rememberProvisionalGenerationAlias(plan.event.conversationId.value, provisionalKey.second, plan.targetKey.second)
    }

    private fun mergeProvisionalExecutionSteps(
        plan: ExecutionRecordPlan,
        provisionalKey: Pair<String, String>,
        facts: NativeExecutionFacts,
    ): List<NativeExecutionStep> {
        val remaining = mutableListOf<NativeExecutionStep>()
        facts.steps.forEach { rawStep ->
            val step = workbenchCanonicalStep(rawStep)
            if (step.stepId !in plan.incomingStepIds) {
                remaining += step
            } else {
                plan.merge.addCanonicalStep(step)
                facts.presentationOrigins[step.stepId]?.let { plan.merge.origins.putIfAbsent(step.stepId, it) }
                migrateExecutionArrival(plan, provisionalKey, step.stepId)
            }
        }
        return remaining
    }

    private fun migrateExecutionArrival(plan: ExecutionRecordPlan, provisionalKey: Pair<String, String>, stepId: String) {
        val conversationId = plan.event.conversationId.value
        val previousKey = Triple(conversationId, provisionalKey.second, stepId)
        val targetKey = Triple(conversationId, plan.targetKey.second, stepId)
        executionStepArrivalOrder.remove(previousKey)?.let { executionStepArrivalOrder.putIfAbsent(targetKey, it) }
    }

    private fun recordIncomingExecutionSteps(plan: ExecutionRecordPlan) {
        val event = plan.event
        val clientId = event.clientMessageId?.takeIf { it.isNotBlank() }
        val origin = displayOrigin(event.conversationId.value, event.presentationOrigin,
            generationId = event.generationId, clientId = clientId)
        event.steps.forEach { rawStep ->
            val step = workbenchCanonicalStep(rawStep)
            val arrivalKey = Triple(event.conversationId.value, plan.targetKey.second, step.stepId)
            if (arrivalKey !in executionStepArrivalOrder) executionStepArrivalOrder[arrivalKey] = ++nextArrivalOrder
            if (step.toolName.isNotBlank()) plan.merge.origins.putIfAbsent(step.stepId, origin)
            plan.merge.addCanonicalStep(step)
        }
    }

    private fun rememberProvisionalGenerationAlias(
        conversationId: String,
        provisionalGenId: String,
        authoritativeGenId: String,
    ) {
        if (provisionalGenId.isBlank() || authoritativeGenId.isBlank() || provisionalGenId == authoritativeGenId) return
        if (!ToolCallPairing.isProvisionalGenerationId(provisionalGenId)) return
        if (ToolCallPairing.isProvisionalGenerationId(authoritativeGenId)) return
        provisionalGenerationAliases[conversationId to provisionalGenId] = authoritativeGenId
        while (provisionalGenerationAliases.size > MAX_PROVISIONAL_GENERATION_ALIASES) {
            provisionalGenerationAliases.remove(provisionalGenerationAliases.keys.first())
        }
        turnFileChanges.migrateAlias(conversationId, provisionalGenId, authoritativeGenId)
    }

    private fun recordTurnFileChanges(event: VerifiedConversationEvent.TurnFileChangesUpdated) {
        recordTurnFileChanges(
            conversationId = event.conversationId.value,
            rawGenId = event.generationId,
            summary = event.summary,
        )
    }

    private fun recordTurnFileChangesSnapshot(
        conversationId: String,
        snapshots: Map<String, TurnFileChangeSummary>,
        snapshotBaseVersion: Long,
    ) {
        snapshots.forEach { (generationId, summary) ->
            recordTurnFileChanges(conversationId, generationId, summary, snapshotBaseVersion)
        }
    }

    private fun recordTurnFileChanges(
        conversationId: String,
        rawGenId: String,
        summary: TurnFileChangeSummary,
        snapshotBaseVersion: Long? = null,
    ) {
        if (rawGenId.isBlank()) return
        val incomingStepIds = workbenchFileChangeStepIds(summary)
        val targetGenId = fileChangeTargetGeneration(conversationId, rawGenId, incomingStepIds)
        if (!ToolCallPairing.isProvisionalGenerationId(rawGenId)) {
            val aliases = turnFileChanges.aliases(
                conversationId, rawGenId, incomingStepIds, provisionalGenerationAliases,
            )
            aliases.forEach { rememberProvisionalGenerationAlias(conversationId, it, rawGenId) }
        }
        turnFileChanges.record(conversationId to targetGenId, summary, snapshotBaseVersion)
    }

    private fun fileChangeTargetGeneration(
        conversationId: String,
        generationId: String,
        incomingStepIds: Set<String>,
    ): String {
        val current = provisionalGenerationAliases[conversationId to generationId] ?: generationId
        if (!ToolCallPairing.isProvisionalGenerationId(generationId) || current != generationId || incomingStepIds.isEmpty()) {
            return current
        }
        val matched = executionFacts.entries.firstOrNull { (key, facts) ->
            key.first == conversationId && !ToolCallPairing.isProvisionalGenerationId(key.second) &&
                facts.steps.any { canonicalStepId(it.stepId) in incomingStepIds }
        }?.key?.second ?: return current
        rememberProvisionalGenerationAlias(conversationId, generationId, matched)
        return matched
    }

    private fun rememberExecutionTerminal(threadId: String, generationId: String,
        terminal: GenerationState = GenerationState.COMPLETED): Boolean {
        val changed = finishedGenerations.putIfAbsent(threadId to generationId, terminal) == null
        while (finishedGenerations.size > 4096) finishedGenerations.remove(finishedGenerations.keys.first())
        return changed
    }

    private fun recoveredAtoms(atoms: List<LocalSendAtom>, localDraftIds: Set<String> = emptySet()) =
        atoms.map { it.afterRestart(localDraftIds) }

    /** 构造器由宿主在 IO 调用；仅装载选中线程和明确保留的待恢复批次。 */
    private fun hydrateInitialSendAtoms(threadIds: Set<String>, localDraftIds: Set<String>) {
        threadIds.forEach { threadId ->
            val saved=sendAtomPersistence?.loadSendAtoms(threadId).orEmpty()
            val recovered=recoveredAtoms(saved, localDraftIds)
            if (recovered!=saved) sendAtomPersistence?.saveSendAtoms(threadId,recovered)
            val latest=if (recovered!=saved && sendAtomPersistence!=null) sendAtomPersistence.loadSendAtoms(threadId) else recovered
            sendAtomsByThread[threadId]=latest.associateByTo(linkedMapOf()) { it.clientMessageId.value }
        }
    }

    private suspend fun hydrateSendAtoms(threadId: String,refresh: Boolean=false) = sendAtomsMutex.withLock {
        if (!refresh && threadId in sendAtomsByThread) return@withLock
        while (true) {
            val epoch=sendAtomsEpoch
            val saved=loadSendAtomsOnIo(threadId)
            if (epoch!=sendAtomsEpoch) continue
            // 借用宿主镜像的界面可能读到另一界面正在提交的发送记录。
            val recovered=if (persistence != null && threadId !in sendAtomsByThread) recoveredAtoms(saved) else saved
            if (recovered!=saved) saveAtoms(threadId,recovered)
            val latest=if (recovered!=saved) loadSendAtomsOnIo(threadId) else recovered
            if (epoch!=sendAtomsEpoch) continue
            currentCoroutineContext().ensureActive()
            check(!closed) { "WORKBENCH_CLOSED" }
            sendAtomsByThread[threadId]=latest.associateByTo(linkedMapOf()) { it.clientMessageId.value }
            latest.forEach(activeWork::atomChanged)
            break
        }
    }

    private suspend fun saveAtoms(threadId: String, atoms: List<LocalSendAtom>) {
        val store=sendAtomPersistence ?: return
        withContext(persistenceDispatcher) {
            val durable=store as? AwaitableWorkbenchPersistence
            if (durable!=null) durable.saveSendAtomsDurably(threadId,atoms) else store.saveSendAtoms(threadId,atoms)
        }
    }

    /** 媒体与发送恢复统一等待磁盘读取，不能依赖 SQLite 明文缓存永远命中。 */
    private suspend fun loadSendAtomsOnIo(threadId: String): List<LocalSendAtom> {
        val store=sendAtomPersistence ?: return atomsFor(threadId).values.toList()
        return withContext(persistenceDispatcher) { store.loadSendAtoms(threadId) }
    }

    private suspend fun changeSendAtom(threadId: String, clientId: String, change: (LocalSendAtom?) -> LocalSendAtom?) = sendAtomsMutex.withLock {
        // 事件可能先于 HTTP 回执落盘；更新前读取其最新修订，不能用旧缓存倒退状态。
        val existing=loadSendAtomsOnIo(threadId).associateByTo(linkedMapOf()) { it.clientMessageId.value }
        val updated=change(existing[clientId]) ?: return@withLock
        require(updated.conversationId.value == threadId && updated.clientMessageId.value == clientId) { "SEND_ATOM_SCOPE_MISMATCH" }
        existing[clientId] = updated
        saveAtoms(threadId, existing.values.toList())
        var epoch=sendAtomsEpoch
        var latest=if (sendAtomPersistence!=null) loadSendAtomsOnIo(threadId) else existing.values.toList()
        while (epoch!=sendAtomsEpoch) { epoch=sendAtomsEpoch; latest=loadSendAtomsOnIo(threadId) }
        currentCoroutineContext().ensureActive()
        check(!closed) { "WORKBENCH_CLOSED" }
        sendAtomsByThread[threadId]=latest.associateByTo(linkedMapOf()) { it.clientMessageId.value }
        latest.forEach(activeWork::atomChanged)
    }

    /** 每次真实重发前消费旧的未发送许可；崩溃恢复只能查询本次结果，不能沿用上次许可。 */
    private suspend fun persistDispatchBoundary(threadId: String, clients: List<ClientMessageId>) {
        sendAtomsMutex.withLock {
            val existing = loadSendAtomsOnIo(threadId).associateByTo(linkedMapOf()) { it.clientMessageId.value }
            clients.forEach { client ->
                val atom = existing[client.value] ?: error("LOCAL_SEND_ATOM_MISSING")
                check(!atom.isDeleted && atom.submissionState != LocalSubmissionState.ACCEPTED) { "SEND_ATOM_ALREADY_SETTLED" }
                existing[client.value] = atom.copy(submissionState = LocalSubmissionState.OUTCOME_UNKNOWN, submissionErrorCode = null)
            }
            saveAtoms(threadId, existing.values.toList())
            sendAtomsByThread[threadId] = existing
            existing.values.forEach(activeWork::atomChanged)
        }
        flushPendingPersistence()
    }

    private var cancelledSendPersistenceFailure: Throwable? = null

    /** Cancellation settles durable send facts even after the UI has closed; closeAndAwait joins this write. */
    private suspend fun persistCancelledSendOutcomes(threadId: String, clientIds: Collection<String>) = withContext(NonCancellable) {
        try {
            sendAtomsMutex.withLock {
                val latest = loadSendAtomsOnIo(threadId)
                val updated = latest.map { atom ->
                    if (atom.clientMessageId.value in clientIds && !atom.isDeleted && atom.submissionState != LocalSubmissionState.ACCEPTED)
                        atom.copy(submissionState=LocalSubmissionState.OUTCOME_UNKNOWN)
                    else atom
                }
                if (updated != latest) saveAtoms(threadId,updated)
                val durable = if (sendAtomPersistence != null) loadSendAtomsOnIo(threadId) else updated
                sendAtomsByThread[threadId] = durable.associateByTo(linkedMapOf()) { it.clientMessageId.value }
                durable.forEach(activeWork::atomChanged)
            }
        } catch (failure: Exception) {
            if (!closed) throw failure
            val priorFailure = cancelledSendPersistenceFailure
            if (priorFailure == null) cancelledSendPersistenceFailure=failure
            else if (priorFailure !== failure) priorFailure.addSuppressed(failure)
        }
    }

    /** 原批次成员身份不变；已删除成员清空正文，整个原批次只能查询，不能重发。 */
    private fun reconcileDeletedRecoveryUnits(threadId: String) {
        fun clean(message: OutgoingMessage) = if (atomsFor(threadId)[message.clientMessageId.value]?.isDeleted == true)
            message.copy(text="",attachmentIds=emptyList(),command=null) else message
        frozenBatches.entries.filter { it.value.conversationId == threadId }.forEach { (id,batch) ->
            if (batch.messages.all { atomsFor(threadId)[it.clientMessageId.value]?.isDeleted == true }) frozenBatches.remove(id)
            else frozenBatches[id]=batch.copy(messages=batch.messages.map(::clean))
        }
        collectingUnits.entries.filter { it.value.first == threadId }.forEach { (id,unit) ->
            if (atomsFor(threadId)[id]?.isDeleted == true) collectingUnits.remove(id)
            else collectingUnits[id]=threadId to clean(unit.second)
        }
        if (failedSubmission?.let { it.conversationId == threadId && atomsFor(threadId)[it.clientMessageId]?.isDeleted == true } == true) failedSubmission=null
        if (pendingSubmission?.let { it.conversationId == threadId && atomsFor(threadId)[it.clientMessageId]?.isDeleted == true } == true) pendingSubmission=null
    }

    private suspend fun acceptSendAtom(
        threadId: String,
        clientId: String,
        messageId: String,
        batchId: String? = null,
        generationId: String? = null,
        promoteDelivered: Boolean = false,
    ) {
        val started = System.nanoTime()
        generationId?.let { rememberMessageGeneration(threadId, messageId, clientId, it) }
        activeWork.accepted(clientId, threadId, generationId)
        changeSendAtom(threadId, clientId) { old ->
            old?.identified(messageId, batchId ?: old.batchId)?.let { atom ->
                if (promoteDelivered && atom.status == com.openandroidintelligence.conversation.ports.AgentMessageStatus.QUEUED) {
                    atom.copy(status = com.openandroidintelligence.conversation.ports.AgentMessageStatus.DELIVERED)
                } else atom
            }
        }
        identifyHistoricalAttachments(threadId, ClientMessageId(clientId), messageId)
        GatewayLog.protocolEvidence("send.acceptance_merged", mapOf("conversationId" to threadId,"clientMessageId" to clientId,
            "messageId" to messageId,"elapsedNs" to System.nanoTime()-started))
    }

    private suspend fun applySendEvent(event: VerifiedConversationEvent) {
        recordSendEventFacts(event)
        event.sendAtomThreadId()?.let { hydrateSendAtoms(it) }
        applyHistoricalAttachmentEvent(event)
        when (event) {
            is VerifiedConversationEvent.MessageAccepted -> applySendAcceptance(event)
            is VerifiedConversationEvent.MessageStatus -> applySendStatus(event)
            is VerifiedConversationEvent.TimelineUpsert -> applySendBody(event)
            is VerifiedConversationEvent.TimelineTombstoned -> applySendTombstone(event)
            is VerifiedConversationEvent.PendingDeliveryUpdated -> applyPendingSendDelivery(event.delivery)
            is VerifiedConversationEvent.GenerationCancelled -> restoreUndispatchedAttachments(event)
            else -> Unit
        }
    }

    private fun recordSendEventFacts(event: VerifiedConversationEvent) {
        when (event) {
            is VerifiedConversationEvent.ExecutionStepsUpdated -> recordExecutionFacts(event)
            is VerifiedConversationEvent.TurnFileChangesUpdated -> recordTurnFileChanges(event)
            is VerifiedConversationEvent.MessageStatus -> recordSendStatusFacts(event)
            is VerifiedConversationEvent.GenerationCancelled -> event.conversationId?.value?.let {
                rememberCancelledGeneration(it, event.generationId)
                activeWork.terminal(it, event.generationId)
            }
            else -> Unit
        }
    }

    private fun recordSendStatusFacts(event: VerifiedConversationEvent.MessageStatus) {
        val threadId = event.conversationId.value
        val clientId = event.clientMessageId.value
        val steering = atomsFor(threadId)[clientId]?.delivery == MessageDeliveryMode.STEER
        val generation = event.generationId
        if (generation != null) rememberMessageGeneration(threadId, event.messageId, clientId, generation, event.revision)
        activeWork.accepted(clientId, threadId, generation)
        val terminal = event.status.terminalGenerationState() ?: return
        activeWork.settledClient(threadId, clientId)
        if (!steering && threadId != activeThreadId && generation != null) {
            activeWork.terminal(threadId, generation)
            rememberExecutionTerminal(threadId, generation, terminal)
        }
    }

    private suspend fun applySendAcceptance(event: VerifiedConversationEvent.MessageAccepted) {
        val target = event.conversationId?.value ?: return
        // 只允许回执结算关联到的本地发送，无效回执不能中断事件处理。
        if (event.correlationId.isBlank() || event.messageId.isBlank() || atomsFor(target)[event.correlationId] == null) return
        acceptSendAtom(target, event.correlationId, event.messageId, promoteDelivered = event.agentReceived)
        releaseNativePendingAttachments(target, event.correlationId)
    }

    private suspend fun releaseNativePendingAttachments(threadId: String, clientId: String) {
        val (_, attachments) = nativePendingSubmissions[clientId]?.takeIf { it.threadId == threadId } ?: return
        nativePendingSubmissions.remove(clientId)
        if (failedSubmission?.clientMessageId == clientId) failedSubmission = null
        // 同一帧移除整批草稿引用，逐个归档期间其他已受理附件也不会重新出现。
        if (attachments.isNotEmpty()) update { state -> state.copy(attachments = state.attachments.withoutAttachmentIds(attachments)) }
        attachments.forEach { releaseSubmittedAttachment(threadId, it) }
    }

    private suspend fun applySendStatus(event: VerifiedConversationEvent.MessageStatus) {
        val threadId = event.conversationId.value
        val clientId = event.clientMessageId.value
        changeSendAtom(threadId, clientId) { it?.applyMessageStatus(event) }
        if (event.status != AgentMessageStatus.QUEUED) settleNativePendingAttachments(threadId, clientId)
    }

    private suspend fun applyPendingSendDelivery(delivery: PendingDelivery) {
        val threadId = delivery.conversationId.value
        val clientId = delivery.clientMessageId.value
        changeSendAtom(threadId, clientId) { atom ->
            if (delivery.state == PendingDeliveryState.QUEUED) atom.withQueueAdmission()
            else atom?.takeUnless { it.submissionState == LocalSubmissionState.ACCEPTED || it.isDeleted }?.applyPendingDelivery(delivery)
        }
        if (delivery.state == PendingDeliveryState.FAILED) settleNativePendingAttachments(threadId, clientId)
    }

    private suspend fun settleNativePendingAttachments(threadId: String, clientId: String) {
        val pending = nativePendingSubmissions[clientId]?.takeIf { it.threadId == threadId } ?: return
        val atom = atomsFor(threadId)[clientId]?.takeUnless { it.isDeleted } ?: return
        when (atom.submissionState) {
            LocalSubmissionState.ACCEPTED -> releaseNativePendingAttachments(threadId, clientId)
            LocalSubmissionState.FAILED -> {
                nativePendingSubmissions.remove(clientId)
                restoreRejectedNativeDraft(threadId, pending.frozen)
            }
            else -> Unit
        }
    }

    private suspend fun restoreUndispatchedAttachments(event: VerifiedConversationEvent.GenerationCancelled) {
        val thread = event.conversationId?.value ?: return
        val client = event.undispatchedAttachmentClientId?.value ?: return
        changeSendAtom(thread, client) { it?.markAttachmentNotSent() }
        settleNativePendingAttachments(thread, client)
    }

    private fun restoreRejectedNativeDraft(threadId: String, frozen: FrozenAttachmentSubmission?) {
        val (submission, drafts) = frozen ?: return
        if (activeThreadId != threadId) { restoreInactiveFailedDraft(threadId, submission, drafts); return }
        failedSubmission = submission.copy(conversationId = threadId)
        val attachments = failedDraftAttachments(threadId, submission, drafts)
        update { state -> state.restoreRejectedAttachmentDraft(submission, attachments, draftRevision) }
    }

    private suspend fun applySendBody(event: VerifiedConversationEvent.TimelineUpsert) {
        val threadId = event.message.conversationId?.value ?: return
        if (event.message.isDeleted) snapshotDeletedIdsByThread.getOrPut(threadId) { linkedSetOf() }.add(event.message.id)
        val atom = loadSendAtomsOnIo(threadId).singleOrNull { it.matchesTimelineIdentity(event.message) } ?: return
        changeSendAtom(threadId, atom.clientMessageId.value) { it?.reconcileTimelineBody(event.message, event.revision) }
    }

    private suspend fun applySendTombstone(event: VerifiedConversationEvent.TimelineTombstoned) {
        val threadId = event.conversationId?.value ?: return
        if (event.projectionOnly) return
        val atom = loadSendAtomsOnIo(threadId).firstOrNull { it.messageId == event.messageId } ?: return
        changeSendAtom(threadId, atom.clientMessageId.value) { it?.applyTimelineTombstone(event.revision) }
    }

    private fun generationAfterAcceptance(threadId: String, clientIds: List<String>, current: GenerationState): GenerationState =
        generationAfterAcceptedSubmit(current, clientIds.map { atomsFor(threadId)[it]?.status })

    private fun generationAfterSubmissionFailure(current: GenerationState, outcomeUnknown: Boolean): GenerationState =
        generationAfterFailedSubmit(current, (repository as? GenerationTracker)?.generationState?.value, outcomeUnknown)

    private val mirroredRevisions = LinkedHashMap<String, Long>()
    private val timelineEvents = WorkbenchTimelineEvents(mirrored, mirroredRevisions)
    private val timelineReplies = WorkbenchTimelineReplies(mirrored, timelineEvents, authoritativeMessageIds) { _state.value.pendingBatch }
    private val streamPresentations = mutableMapOf<String, MessageStreamPresentation>()
    @Volatile private var threadEpoch = 0L
    private val historyWindow = WorkbenchHistoryWindow()
    private var openingHistoryEpoch: Long? = null
    private var unverifiedRecentHistoryEpoch: Long? = null
    private var historyFailureFallbackEpoch: Long? = null
    private val showingIncompleteHistoryFallback: Boolean
        get() = historyFailureFallbackEpoch == threadEpoch && unverifiedRecentHistoryEpoch == threadEpoch
    private val openingPresentationIdentities = hashSetOf<String>()
    private val openingSubmissionClients = hashSetOf<String>()
    private val openingLiveFailureMessageIds = hashSetOf<String>()
    private val openingLiveFailureReceiptIds = hashSetOf<String>()

    private fun beginHistoryOpening(hasRecentHistory: Boolean): Long {
        historyWindow.reset()
        val epoch = ++threadEpoch
        openingHistoryEpoch = epoch.takeUnless { hasRecentHistory }
        unverifiedRecentHistoryEpoch = openingHistoryEpoch
        openingPresentationIdentities.clear()
        openingSubmissionClients.clear()
        openingLiveFailureMessageIds.clear()
        openingLiveFailureReceiptIds.clear()
        return epoch
    }

    private fun rememberOpeningSubmission(threadId: String?, clientId: String) {
        if (threadId != null && threadId == activeThreadId && openingHistoryEpoch == threadEpoch) {
            openingSubmissionClients += clientId
        }
    }

    private fun rememberOpeningPresentationRows(entries: List<TimelineEntry>) {
        // 首屏已有的回复和轮次直接呈现，后续补帧沿用这一展示边界。
        entries.forEach { entry ->
            openingPresentationIdentities += "message:${entry.key}"
            entry.generationId?.let { openingPresentationIdentities += "generation:$it" }
            entry.clientMessageId?.value?.let { openingPresentationIdentities += "client:$it" }
        }
    }

    private fun beginLocalSubmission(clientId: String, threadId: String?) {
        rememberOpeningSubmission(threadId, clientId)
        activeWork.begin(clientId, threadId)
    }

    private fun presentationOf(message: TimelineMessage): StreamPresentationMetadata =
        streamPresentations[message.id]?.metadata ?: StreamPresentationMetadata(
            StreamPresentationOrigin.SNAPSHOT, message.contentRevision ?: mirroredRevisions[message.id] ?: 0L,
        )

    private val messageStatusRevisions = LinkedHashMap<String, Long>()
    private val messageStatusesById = LinkedHashMap<String, MessageStatusReceipt>()
    private val messageStatusesByClientId = LinkedHashMap<String, MessageStatusReceipt>()
    private val activeEventApplyCount = MutableStateFlow(0)

    /** 统一收集已在镜像确认、已删除或已持有非占位远端身份的发送成员标识，消除时间线与 pendingBatch 判定分叉。 */
    private fun settledClientIds(
        threadId: String?,
        acceptedCorrelationId: String? = null,
        messages: Collection<TimelineMessage> = mirrored.values,
        atoms: Collection<LocalSendAtom> = threadId?.let { atomsFor(it).values }.orEmpty(),
    ): Set<String> = buildSet {
        if (!acceptedCorrelationId.isNullOrBlank()) add(acceptedCorrelationId)
        messages.forEach { message ->
            if (!message.localPlaceholder && message.sender == "user") {
                message.clientMessageId?.value?.let(::add)
            }
        }
        atoms.forEach { atom ->
            val settled = atom.isDeleted ||
                (atom.submissionState == LocalSubmissionState.ACCEPTED &&
                    (atom.status?.terminalGenerationState() != null ||
                        (!atom.messageId.isNullOrBlank() && atom.messageId != atom.clientMessageId.value)))
            if (settled) add(atom.clientMessageId.value)
        }
    }

    /** 剔除已确认原生身份或已受理入列的消息占位，避免状态刷新时露出半结算 pendingBatch。 */
    private fun settledPendingBatch(
        threadId: String?,
        pendingBatch: List<TimelineEntry>,
        acceptedCorrelationId: String? = null,
        terminalClients: Set<String> = emptySet(),
    ): List<TimelineEntry> {
        if (pendingBatch.isEmpty()) return pendingBatch
        val settled = settledClientIds(threadId, acceptedCorrelationId) + terminalClients
        if (settled.isEmpty()) return pendingBatch
        return pendingBatch.filterNot { entry -> entry.key.removePrefix("local_") in settled }
    }

    /** 统一在非权威受理返回后刷新编辑态、剔除已确认占位并按最新列表重绘时间线。 */
    private suspend fun updateProvisionalAcceptanceState(
        threadId: String, clientId: String? = null,
        transform: (WorkbenchUiState) -> WorkbenchUiState = { it },
    ) {
        // 正式结果可能先于临时回执到达。
        clientId?.let { settleNativePendingAttachments(threadId, it) }
        if (activeThreadId != threadId) return
        update { state ->
            val reconciledPending = settledPendingBatch(threadId, state.pendingBatch)
            transform(state).copy(
                composer = ComposerState.EDITING,
                pendingBatch = reconciledPending,
                timeline = Loadable.Ready(renderTimeline(reconciledPending)),
            )
        }
    }

    /**
     * 展示行缓存：不含附件的消息行只依赖消息本身与取消标记，可按消息实例复用；
     * 带附件的行依赖多张外部展示状态，任何一张变化都要重建，因此不缓存。
     */
    private data class RenderedTimelineEntry(
        val message: com.openandroidintelligence.conversation.ports.TimelineMessage,
        val cancelled: Boolean,
        val entry: TimelineEntry,
    )
    private val renderedEntryCache = LinkedHashMap<String, RenderedTimelineEntry>()
    private val renderedEntryCacheLimit = 512
    private val timelineSnapshots = LinkedHashMap<Pair<ConversationScope, String>, CachedTimeline>(16, .75f, true)
    private val timelineSnapshotBudget = Runtime.getRuntime().maxMemory() / 64L

    private fun rememberActiveTimeline() {
        val id = activeThreadId ?: return
        if (unverifiedRecentHistoryEpoch == threadEpoch || historyWindow.isWindowed || !_state.value.timeline.isTimelinePublished()) return
        val threadArrivals = mirroredArrivalOrder.entries
            .mapNotNull { (k, v) -> if (k.first == id) k.second to v else null }
            .toMap()
        timelineSnapshots[scopeFactory() to id] = CachedTimeline(mirrored.values.toList(), mirroredRevisions.toMap(),
            messageStatusRevisions.toMap(), messageStatusesById.toMap(), messageStatusesByClientId.toMap(),
            _state.value.historyHydrated, threadArrivals)
        var weight = timelineSnapshots.values.sumOf { it.weight }
        val iterator = timelineSnapshots.entries.iterator()
        while (weight > timelineSnapshotBudget && iterator.hasNext()) {
            weight -= iterator.next().value.weight
            iterator.remove()
        }
    }

    /**
     * Event ids already applied to the timeline.
     *
     * One frame can be offered more than once: a reconnect replays the account
     * backlog, and re-subscribing restarts the stream. Applying an event once,
     * keyed by the Gateway's own event id, is what keeps a replay from being
     * treated as new traffic by the timeline rules below.
     *
     * The Gateway client drops replays of its own accord; this holds the same
     * rule at the port, so a repository backed by something other than that
     * client cannot reintroduce duplicate frames.
     */
    private val handledEventIds = LinkedHashSet<String>()
    private val committingEventIds = LinkedHashSet<String>()

    private val attachmentJobs = LinkedHashMap<String, Job>()
    private val attachmentPreviews = LinkedHashMap<String, ByteArray>()
    private data class HistoricalAttachmentKey(val scope: ConversationScope, val threadId: String, val attachmentId: String)
    private data class HistoricalAttachmentPreview(
        val attachment: com.openandroidintelligence.conversation.model.TimelineAttachment,
        val clientMessageId: ClientMessageId? = null,
        val messageId: String? = null,
        val contentRevision: Long = -1L,
    )
    private data class MediaPresentation(
        val localState: com.openandroidintelligence.conversation.model.AttachmentLocalState = com.openandroidintelligence.conversation.model.AttachmentLocalState.PENDING,
        val localError: String? = null,
        val downloadState: com.openandroidintelligence.conversation.model.AttachmentDownloadState = com.openandroidintelligence.conversation.model.AttachmentDownloadState.IDLE,
        val downloadError: String? = null,
        /** 原图是独立于缩略图的一次按需加载，状态也必须独立记录。 */
        val originalState: OriginalImageState = OriginalImageState.IDLE,
        val originalError: String? = null,
    )
    private val mediaPresentation = LinkedHashMap<HistoricalAttachmentKey, MediaPresentation>()
    private val mediaOwners = LinkedHashMap<HistoricalAttachmentKey, String>()
    private val mediaJobs = LinkedHashMap<HistoricalAttachmentKey, Job>()
    private val downloadJobs = LinkedHashMap<HistoricalAttachmentKey, Job>()
    private val originalJobs = LinkedHashMap<HistoricalAttachmentKey, Job>()
    private val localArchiveJobs = LinkedHashMap<String, Job>()
    private val deletedMedia = linkedSetOf<HistoricalAttachmentKey>()
    private data class MediaMessageKey(val scope: ConversationScope, val threadId: String, val messageId: String)
    private data class MediaDeletion(val revision: Long?)
    private val mediaDeletions = LinkedHashMap<MediaMessageKey, MediaDeletion>()
    private val mediaContentRevisions = LinkedHashMap<MediaMessageKey, Long>()
    private val mediaEpochs = LinkedHashMap<HistoricalAttachmentKey, Long>()
    private val preSubmittedMedia=linkedSetOf<HistoricalAttachmentKey>()
    private val mediaParallelism = Semaphore(2)
    /** 只保存有限的进程内缩略图；会话切换不能丢图，也不能借用其他账号或会话的图片。 */
    private val historicalAttachments = object : LruCache<HistoricalAttachmentKey, HistoricalAttachmentPreview>(MAX_HISTORY_ATTACHMENT_PREVIEWS) {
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
    private val originalImages = object : LruCache<HistoricalAttachmentKey, ByteArray>(originalImageCacheSize) {
        override fun entryRemoved(evicted: Boolean, key: HistoricalAttachmentKey, oldValue: ByteArray, newValue: ByteArray?) {
            if (oldValue !== newValue) oldValue.fill(0)
        }
    }

    private fun historicalAttachmentKey(threadId: String, attachmentId: String) =
        HistoricalAttachmentKey(scopeFactory(), threadId, attachmentId)

    private fun rememberHistoricalAttachment(threadId: String, attachment: com.openandroidintelligence.conversation.model.TimelineAttachment,
        clientMessageId: ClientMessageId? = null, messageId: String? = null) {
        val key = historicalAttachmentKey(threadId, attachment.draftId)
        val previous = historicalAttachments[key]
        // 与选图入口的缩略图边界一致；超出预算仅省略预览，不影响上传的文件字节。
        val incoming = attachment.previewBytes?.takeIf { it.size <= MAX_HISTORY_PREVIEW_BYTES }
        val existing = previous?.attachment?.previewBytes
        val preview = when {
            incoming == null -> existing
            existing != null && existing.contentEquals(incoming) -> existing
            else -> incoming.copyOf()
        }
        historicalAttachments.put(key, HistoricalAttachmentPreview(attachment.copy(previewBytes = preview),
            clientMessageId ?: previous?.clientMessageId, messageId ?: previous?.messageId, previous?.contentRevision ?: -1L))
    }

    private fun identifyHistoricalAttachments(threadId: String, clientMessageId: ClientMessageId, messageId: String) {
        val account = scopeFactory()
        val atom = atomsFor(threadId).values.firstOrNull {
            it.clientMessageId == clientMessageId && (it.messageId == null || it.messageId == messageId)
        }
        historicalAttachments.snapshot().forEach { (key, value) ->
            if (key.scope == account && key.threadId == threadId && value.clientMessageId == clientMessageId &&
                (value.messageId == null || value.messageId == messageId)) {
                val contentRevision = maxOf(value.contentRevision, atom?.contentRevision ?: -1L)
                mediaOwners[key] = messageId
                // 删除可能先于回执落盘；补齐远端身份时同样遵守持久发送记录的删除屏障。
                if (atom?.isDeleted == true) { historicalAttachments.remove(key); cancelMessageMedia(threadId,messageId,
                    atom.tombstoneRevision.takeUnless { atom.snapshotDeleted }) }
                else historicalAttachments.put(key, value.copy(messageId = messageId, contentRevision = contentRevision))
            }
        }
    }

    /** 删除事件也可能属于当前未显示的会话，必须按消息身份及时释放缩略图。 */
    private suspend fun applyHistoricalAttachmentEvent(event: VerifiedConversationEvent) {
        when (event) {
            is VerifiedConversationEvent.MessageStatus ->
                identifyHistoricalAttachments(event.conversationId.value, event.clientMessageId, event.messageId)
            is VerifiedConversationEvent.TimelineUpsert -> event.message.conversationId?.value?.let { threadId ->
                if (event.message.isDeleted) cancelMessageMedia(threadId,event.message.id)
                else {
                    if (ContextInjectionFilter.projectMessage(event.message) == null) return@let
                    val localEcho = event.message.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && atomsFor(threadId).values.any {
                        it.bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION && it.matchesTimelineIdentity(event.message)
                    }
                    if (localEcho) {
                        event.message.clientMessageId?.let { identifyHistoricalAttachments(threadId, it, event.message.id) }
                        return@let
                    }
                    val ids=event.message.parts.filterIsInstance<com.openandroidintelligence.conversation.model.MessagePart.Attachment>().map { it.draftId.value }
                    if (ids.isNotEmpty() && media != null) withContext(mediaDispatcher) {
                        media.applyTransition(com.openandroidintelligence.conversation.ports.HistoricalMediaTransition(threadId,event.message.id,event.revision,ids,false))
                    }
                    scheduleHistoricalMedia(threadId,listOf(event.message.copy(contentRevision=event.revision)))
                }
                val account = scopeFactory()
                val attachments = event.message.parts.filterIsInstance<com.openandroidintelligence.conversation.model.MessagePart.Attachment>()
                    .map { it.draftId.value }.toSet()
                historicalAttachments.snapshot().forEach { (key, value) ->
                    if (key.scope == account && key.threadId == threadId &&
                        (value.messageId == event.message.id || (value.messageId == null && value.clientMessageId != null && value.clientMessageId == event.message.clientMessageId)) &&
                        (event.message.isDeleted || event.revision > value.contentRevision)) {
                        if (key.attachmentId in attachments) historicalAttachments.put(key, value.copy(messageId = event.message.id, contentRevision = event.revision))
                        else historicalAttachments.remove(key)
                    }
                }
            }
            is VerifiedConversationEvent.TimelineTombstoned -> event.conversationId?.value?.let { threadId ->
                if (event.projectionOnly) return@let
                val ids=mediaOwners.filter { it.key.threadId == threadId && it.value == event.messageId }.keys.map { it.attachmentId }
                cancelMessageMedia(threadId,event.messageId,event.revision)
                if (ids.isNotEmpty() && media != null) withContext(mediaDispatcher) {
                    media.applyTransition(com.openandroidintelligence.conversation.ports.HistoricalMediaTransition(threadId,event.messageId,event.revision,ids,true))
                }
                val account = scopeFactory()
                historicalAttachments.snapshot().forEach { (key, value) ->
                    if (key.scope == account && key.threadId == threadId && value.messageId == event.messageId && event.revision >= value.contentRevision) {
                        historicalAttachments.remove(key)
                    }
                }
            }
            else -> Unit
        }
    }

    /**
     * Whether this controller has been released.
     *
     * Cancelling the jobs alone is not a terminal state: a method called after
     * close would find no active job and simply start a new subscription on a
     * controller the owner has already thrown away.
     */
    @Volatile private var closed = false
    @Volatile private var retiring = false

    private var eventJob: Job? = null
    private var timelineJob: Job? = null
    private var healthJob: Job? = null
    private var generationJob:Job?=null
    private var checkpointJob: Job? = null
    private var pendingCheckpoint: WorkbenchCheckpoint? = null
    private var savedCheckpoint: WorkbenchCheckpoint? = null
    private var checkpointFailure: Throwable? = null
    /** 每次真实 checkpoint 写入都有独立代次，不能用草稿版本代替事件/队列快照身份。 */
    private var checkpointAttempt = 0L
    private data class CheckpointFailureNotice(
        val value: String,
        val attempt: Long,
        val draftVersion: Long,
        val failure: Throwable,
    )
    private var checkpointFailureNotice: CheckpointFailureNotice? = null
    private enum class PersistenceFailurePhase { CHECKPOINT_WRITE, CREATION_FLUSH, ATTACHMENT_ARCHIVE, EVENT_COMMIT }
    private val persistenceFailureDiagnostics = mutableMapOf<PersistenceFailurePhase, String>()

    /** 只记录白名单阶段和异常类型；异常 message 可能含正文或凭据，不能写进日志。 */
    private fun recordPersistenceFailure(phase: PersistenceFailurePhase, failure: Exception) {
        val kind = when (failure) {
            is java.io.IOException -> "IO"
            is SecurityException -> "SECURITY"
            is IllegalStateException -> "STATE"
            else -> "OTHER"
        }
        if (persistenceFailureDiagnostics.put(phase, kind) != kind) {
            GatewayLog.w("OaiPersistence", "phase=${phase.name} result=failed kind=$kind code=LOCAL_PERSISTENCE_FAILED")
        }
    }

    /** 协程栈恢复可复制异常，但会保留原 cause；只按对象身份识别同一保存故障。 */
    private fun originatedFromCheckpoint(failure: Throwable, origin: Throwable): Boolean {
        val origins = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = origin
        while (current != null && origins.add(current)) current = current.cause
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        current = failure
        while (current != null && visited.add(current)) {
            if (current in origins) return true
            current = current.cause
        }
        return false
    }

    /** 同源 checkpoint 转抛保留令牌；真正异源错误即使文案相同也接管通知。 */
    private fun reportOtherPersistenceFailure(phase: PersistenceFailurePhase, failure: Exception) {
        if (checkpointFailureNotice?.let { originatedFromCheckpoint(failure, it.failure) } == true) return
        checkpointFailureNotice = null
        recordPersistenceFailure(phase, failure)
    }

    private var closingJobs: List<Job> = emptyList()
    private val persistenceLifecycleMutex = Mutex()
    private var persistenceRetired = false
    private var retirementFailure: Throwable? = null
    /** Watchdog for one accepted turn: the difference between "thinking" and "broken". */
    private var replyWatchdog: Job? = null
    private data class ReplyWatchdogTarget(
        val conversationId: String,
        val clientMessageIds: Set<String>,
        val generationId: String?,
    )
    private var awaitingReply: ReplyWatchdogTarget? = null
    @Volatile private var activeThreadId: String? = null
    private data class CatalogTarget(val scope: ConversationScope, val conversationId: String?, val navigationEpoch: Long)
    private val catalogLock = Any()
    private var catalogTarget: CatalogTarget? = null
    private var catalogRequestEpoch = 0L
    private var catalogEventRevision = 0L
    private var catalogLoadJob: Job? = null
    private var catalogEventJob: Job? = null
    /** 单份旧草稿暂不展示；初始化刷新不能用空白页把它覆盖。 */
    private var deferredThreadCheckpoint: WorkbenchCheckpoint? = null
    private var retiredThreadSelection: ((String) -> Unit)? = null
    private var retiredDraftEditing: ((String) -> Unit)? = null
    private var retiredVersionedDraftEditing: ((String,Long) -> Unit)? = null
    private var retiredDraftVersion: Long? = null
    private var threadRequestEpoch = 0L
    private var organizationMutationEpoch = 0L
    private var threadsSnapshotRevision: Long? = null
    private var managementJob: Job? = null
    /** Once acknowledged deleted, replayed frames may not reopen this identity. */
    private val deletedThreads = mutableSetOf<String>()

    private var pendingCreation: PendingCreation? = null
    private var creationSendJob: Job? = null
    private var creationWatchdog: Job? = null
    /** Armed once the Agent answers in the source thread while a result is pending. */
    private var creationGraceJob: Job? = null

    // 已结束的创建意图仍可关联迟到回执，避免移动用户当前的会话。
    private val settledCreations = ArrayDeque<SettledCreation>()
    private val creationReceipts = LinkedHashMap<String, CreationReceipt>()

    /** Shares a Gateway-created conversation between simultaneous first-message sends. */
    private var bootstrapJob: Deferred<Result<String>>? = null
    private var unconfirmedConversationCreation: ConversationCreationAttempt? = null
    /** 创建回执先于目录落盘时保留权威身份，首次被完整目录收录后交回目录管理。 */
    private val creationsAwaitingCatalog = linkedMapOf<Pair<ConversationScope, String>, ConversationSummary>()
    private val pendingFolderAssignments = LinkedHashMap<String, String>()
    private var folderAssignmentJob: Job? = null
    private var folderAssignmentScope: ConversationScope? = null
    private suspend fun createGatewayConversation(folderId: String? = _state.value.selectedFolderId): com.openandroidintelligence.conversation.ports.Conversation {
        val requestedScope = scopeFactory()
        val attempt = unconfirmedConversationCreation?.takeIf { it.scope == requestedScope }
            ?: ConversationCreationAttempt(requestedScope, "cconv_" + UUID.randomUUID().toString().replace("-", ""),
                folderId.takeIf { supportsConversationManagement })
                .also { unconfirmedConversationCreation = it }
        val recoveringCreation = attempt.mayHaveBeenSent
        // Retrying an uncertain creation, including after restart, uses its original identity.
        GatewayLog.protocolEvidence("create.persistence_started", mapOf("requestId" to attempt.clientId,
            "recoveryOnly" to recoveringCreation))
        flushPendingPersistence()
        GatewayLog.protocolEvidence("create.persistence_completed", mapOf("requestId" to attempt.clientId))
        val creationContext = currentCoroutineContext().minusKey(Job)
        val markDispatched: suspend () -> Unit = {
            // 传输回调来自 IO；回到控制器调度器再读取和保存工作台状态。
            withContext(creationContext) {
                val previouslyDispatched = attempt.mayHaveBeenSent
                attempt.mayHaveBeenSent = true
                try { flushPendingPersistence() }
                catch (failure: Throwable) {
                    // 回调尚未放行连接，本进程仍能证明未发送；崩溃后已落盘 true 则保守恢复。
                    attempt.mayHaveBeenSent = previouslyDispatched
                    throw failure
                }
            }
        }
        val conversation = when {
            recoveringCreation && repository is com.openandroidintelligence.conversation.ports.ConversationCreationRecovery ->
                repository.recoverConversationCreation(attempt.scope, attempt.clientId)
            repository is com.openandroidintelligence.conversation.ports.ConversationCreationDispatch ->
                repository.createConversation(attempt.scope, attempt.clientId, markDispatched)
            else -> {
                // 旧仓储没有更细发送边界，只能在调用前保守持久化。
                markDispatched()
                repository.createConversation(attempt.scope, attempt.clientId)
            }
        }
        if (unconfirmedConversationCreation === attempt) unconfirmedConversationCreation = null
        creationsAwaitingCatalog[attempt.scope to conversation.id.value] =
            ConversationSummary(conversation.id, conversation.title, conversation.createdAt)
        if (attempt.folderId != null) {
            pendingFolderAssignments[conversation.id.value] = attempt.folderId
            folderAssignmentScope = attempt.scope
        }
        // The create receipt is final even if the separate organization request fails.
        update { state -> state.copy(threads=Loadable.Ready(state.organization.sort(
            (state.threads as? Loadable.Ready)?.value.orEmpty().filterNot { it.id == conversation.id } +
                ConversationSummary(conversation.id, conversation.title, conversation.createdAt)))) }
        try { flushPendingPersistence() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            reportOtherPersistenceFailure(PersistenceFailurePhase.CREATION_FLUSH, failure)
            update { it.copy(notice="LOCAL_SAVE_FAILED:${errorCodeOf(failure)}") }
        }
        retryFolderAssignments()
        return conversation
    }

    /** Each refresh retries only classification, never the already-confirmed create request. */
    private fun retryFolderAssignments() {
        if (closed || !allowSending || !supportsConversationManagement || pendingFolderAssignments.isEmpty() || folderAssignmentJob?.isActive == true) return
        val requestedScope = folderAssignmentScope ?: return
        if (requestedScope != scopeFactory()) return
        folderAssignmentJob = workScope.launch {
            var changed = false
            val attempted = mutableSetOf<String>()
            while (true) {
                val (threadId, folderId) = pendingFolderAssignments.entries.firstOrNull { it.key !in attempted } ?: break
                attempted.add(threadId)
                try {
                    organizationMutationEpoch++
                    threadRequestEpoch++
                    val committed = commitOrganizationChange(requestedScope) { organization ->
                        // A manual move, deletion or a lost successful response needs no second write.
                        if (pendingFolderAssignments[threadId] != folderId || threadId in deletedThreads ||
                            organization.folders.none { it.folderId == folderId } || organization.assignments[threadId] != null) organization
                        else organization.copy(assignments=organization.assignments + (threadId to folderId))
                    }
                    if (!committed) return@launch
                    if (pendingFolderAssignments[threadId] == folderId) pendingFolderAssignments.remove(threadId)
                    changed = true
                    update { it }
                    flushPendingPersistence()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    update { it.copy(notice="CONVERSATION_MANAGEMENT_FAILED:${errorCodeOf(failure)}") }
                }
            }
            if (changed) refreshThreads()
        }
    }

    private fun creationBlocksActiveThread(): Boolean =
        (_state.value.creatingThread && _state.value.creationSourceThreadId == activeThreadId) ||
            pendingCreation?.let { it.sourceThreadId == activeThreadId } == true

    private var draftRevision = 0L
    private var userDraftUpdate = false
    private val finishedGenerations = LinkedHashMap<Pair<String,String>, GenerationState>()
    private val inactiveGenerations = InactiveGenerationProgress()
    private val turnFailureRows = linkedMapOf<Pair<String, String>, TimelineEntry>()
    /** Gateway message status and confirmed cancellation are independent durable facts. */
    private val cancelledGenerations = LinkedHashSet<Pair<String, String>>()
    private val requestedCancellations = LinkedHashMap<Pair<String, String>, PendingCancellation>()
    private var unconfirmedCancellationRevision: Long? = null
    private data class MessageGeneration(val id: String, val revision: Long)
    private val messageGenerations = LinkedHashMap<Pair<String, String>, MessageGeneration>()

    private fun rememberMessageGeneration(threadId: String, messageId: String, clientId: String, generationId: String, revision: Long = -1L) {
        listOf(messageId, clientId).forEach { id ->
            val key = threadId to id
            if (revision > (messageGenerations[key]?.revision ?: Long.MIN_VALUE)) {
                messageGenerations[key] = MessageGeneration(generationId, revision)
            }
        }
        while (messageGenerations.size > 8192) messageGenerations.remove(messageGenerations.keys.first())
    }

    private fun rememberCancelledGeneration(threadId: String, generationId: String) {
        cancelledGenerations.add(threadId to generationId)
        rememberExecutionTerminal(threadId, generationId, GenerationState.CANCELLED)
        while (cancelledGenerations.size > 4096) cancelledGenerations.remove(cancelledGenerations.first())
    }

    private fun isCancelledMessage(threadId: String?, generationId: String?, messageId: String, clientId: String? = null,
        confirmedOnly: Boolean = false): Boolean {
        if (threadId == null) return false
        val knownGeneration = generationId ?: messageGenerations[threadId to messageId]?.id
            ?: clientId?.let { messageGenerations[threadId to it]?.id }
        return knownGeneration != null && (threadId to knownGeneration in cancelledGenerations ||
            (!confirmedOnly && threadId to knownGeneration in requestedCancellations))
    }
    private val legacyTerminalBarriers = LinkedHashMap<String,Long>()
    private val retiredLegacyMessageIds = LinkedHashSet<Pair<String,String>>()
    private var generationFactRevision = 0L
    private var observedGeneration: ObservedGeneration? = null
    private fun observeGenerationIdentity(generationId: String?) {
        val threadId = activeThreadId ?: return
        if (generationId == null) return
        val previous = observedGeneration
        if (previous == null || previous.id != generationId || previous.epoch != threadEpoch) generationFactRevision++
        observedGeneration = ObservedGeneration(generationId, threadEpoch, localTurnClientsByThread[threadId].orEmpty())
    }

    private fun observedTurn(threadId: String): String? = observedGeneration?.takeIf {
        it.epoch == threadEpoch && (localTurnClientsByThread[threadId].isNullOrEmpty() || it.clients == localTurnClientsByThread[threadId])
    }?.id
    private fun isPreviousTurn(threadId: String, generationId: String?): Boolean =
        observedGeneration?.takeIf { it.epoch == threadEpoch && it.id == generationId } != null && observedTurn(threadId) == null

    private var pendingSubmission: DraftSubmission? = null
    private val waitingAttachmentSubmissions = linkedMapOf<String, FrozenAttachmentSubmission>()
    private val composerDrafts = linkedMapOf<String?, SavedComposerDraft>()
    private val recoveredAttachmentSubmissions = linkedMapOf<String?, DraftSubmission>()

    private fun submittedAttachmentIds(): Set<String> = submissionAttachmentIds(
        waitingAttachmentSubmissions.values.map { it.submission.attachmentIds }, nativePendingSubmissions.values.map { it.attachmentIds },
    )

    private fun rememberComposerDraft() {
        val state = _state.value
        composerDrafts[activeThreadId] = SavedComposerDraft(activeThreadId, state.draft, draftRevision,
            state.attachments.withoutAttachmentIds(state.inFlightAttachmentIds + submittedAttachmentIds()))
    }
    private var failedSubmission: DraftSubmission? = null
    private val inFlightAttachmentSubmissions = mutableMapOf<String, Pair<String?, List<String>>>()
    private val nativePendingSubmissions = mutableMapOf<String, NativePendingSubmission>()
    private val userRenamedThreads = mutableSetOf<String>()
    private val approvalLock = Any()
    private val approvalCards = LinkedHashMap<String, ApprovalCardState>()
    private val approvalFallbacks = LinkedHashMap<String, ApprovalCardState.TextOnly>()
    private val pendingDeliveryDrainJobs = LinkedHashMap<String, Job>()

    val isCurrentThreadUserRenamed: Boolean
        get() = activeThreadId?.let { userRenamedThreads.contains(it) } ?: false

    fun isThreadUserRenamed(threadId: String): Boolean = userRenamedThreads.contains(threadId)

    /**
     * Renames one thread, on the Gateway's authority.
     *
     * The title is shown optimistically, but a Gateway that did not accept the
     * rename must not leave a title that looks saved: the previous title comes
     * back and the failure is explained. The user-override marker is only kept
     * when the rename actually landed, otherwise an Agent title suggestion would
     * be blocked forever by a rename that never happened.
     */
    fun renameThread(threadId: String, newTitle: String) {
        if (closed || newTitle.isBlank()) return
        if (!remoteConversationOnline) {
            update { it.copy(notice="AGENT_OFFLINE") }
            return
        }
        if (!supportsConversationRename || !allowSending) {
            update { it.copy(notice="CONVERSATION_RENAME_UNSUPPORTED") }
            return
        }
        val previousTitle = if (activeThreadId == threadId) {
            _state.value.activeThreadTitle
        } else {
            threadTitleOf(threadId)
        }
        val alreadyUserRenamed = userRenamedThreads.contains(threadId)
        userRenamedThreads.add(threadId)
        if (activeThreadId == threadId) {
            update { it.copy(activeThreadTitle = newTitle) }
        }
        workScope.launch {
            val saved = runCatching { repository.updateTitle(threadId, newTitle) }.getOrDefault(false)
            if (saved) {
                refreshThreads()
                return@launch
            }
            if (!alreadyUserRenamed) {
                userRenamedThreads.remove(threadId)
            }
            if (activeThreadId == threadId && _state.value.activeThreadTitle == newTitle) {
                update {
                    it.copy(
                        activeThreadTitle = previousTitle,
                        notice = "CONVERSATION_RENAME_FAILED:CONVERSATION_RENAME_REJECTED",
                    )
                }
            }
        }
    }

    fun renameActiveThread(newTitle: String) {
        val id = activeThreadId ?: return
        renameThread(id, newTitle)
    }

    private fun beginManagement(threadId: String? = null, operation: suspend () -> Unit) {
        if (closed) return
        if (!supportsConversationManagement || !allowSending) {
            update { it.copy(notice="CONVERSATION_MANAGEMENT_UNSUPPORTED") }
            return
        }
        if (_state.value.managingThreads) return
        if (threadId != null && threadId in (ownedBusyThreadIds + externalBusyThreadIds())) {
            update { it.copy(notice="CONVERSATION_BUSY:请等待当前发送和回复结束") }
            return
        }
        organizationMutationEpoch++
        threadRequestEpoch++ // A list requested before this commit cannot restore old metadata.
        update { it.copy(managingThreads=true, notice=null) }
        managementJob=workScope.launch {
            try { operation() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                update { it.copy(notice="CONVERSATION_MANAGEMENT_FAILED:${errorCodeOf(failure)}") }
            } finally {
                update { it.copy(managingThreads=false) }
                refreshThreads()
            }
        }
    }

    fun archiveThread(threadId: String, archived: Boolean = true) = beginManagement(threadId) {
        check(remoteConversationOnline) { "AGENT_OFFLINE" }
        check(supportsConversationArchive && (archived || supportsConversationUnarchive)) { "CONVERSATION_ARCHIVE_UNSUPPORTED" }
        repository.setArchived(threadId, archived)
        update { state -> state.copy(threads=(state.threads as? Loadable.Ready)?.let { list ->
            Loadable.Ready(list.value.map { if (it.id.value == threadId) it.copy(archived=archived) else it })
        } ?: state.threads) }
    }

    fun deleteThread(threadId: String) = beginManagement(threadId) {
        check(remoteConversationOnline) { "AGENT_OFFLINE" }
        check(supportsConversationDelete) { "CONVERSATION_DELETE_UNSUPPORTED" }
        repository.deleteConversation(threadId)
        creationsAwaitingCatalog.remove(scopeFactory() to threadId)
        deletedThreads.add(threadId)
        timelineSnapshots.remove(scopeFactory() to threadId)
        composerDrafts.remove(threadId)
        localSendRecovery.forgetThread(scopeFactory(), threadId)
        recoveredAttachmentSubmissions.remove(threadId)
        waitingAttachmentSubmissions.entries.removeAll { it.value.submission.conversationId == threadId }
        sendAtomsEpoch++
        sendAtomsByThread.remove(threadId)
        snapshotDeletedIdsByThread.remove(threadId)
        userRenamedThreads.remove(threadId)
        creationReceipts.remove(threadId)
        executionFacts.keys.removeAll { it.first == threadId }
        turnFileChanges.removeThread(threadId)
        provisionalGenerationAliases.keys.removeAll { it.first == threadId }
        executionStepArrivalOrder.keys.removeAll { it.first == threadId }
        mirroredArrivalOrder.keys.removeAll { it.first == threadId }
        synchronized(approvalLock) {
            approvalCards.entries.removeAll { it.value.request.conversationId?.value == threadId }
        }
        historicalAttachments.snapshot().keys.filter { it.threadId == threadId }.forEach { historicalAttachments.remove(it) }
        val organization = _state.value.organization
        update { state ->
            val remaining=(state.threads as? Loadable.Ready)?.value.orEmpty().filterNot { it.id.value == threadId }
            state.copy(threads=if (remaining.isEmpty()) Loadable.Empty else Loadable.Ready(remaining),
                organization=organization.copy(customOrder=organization.customOrder.filterNot { it == threadId }, assignments=organization.assignments-threadId))
        }
        if (activeThreadId == threadId) leaveManagedThread(threadId)
    }

    /** Completed destructive operations release timeline jobs and the host's active event scope. */
    private fun leaveManagedThread(threadId: String) {
        if (activeThreadId != threadId) return
        attachmentTargetRevision++
        cancelPendingSubmission()
        threadEpoch++
        historyWindow.reset()
        timelineJob?.cancel()
        disarmReplyWatchdog()
        activeThreadId=null
        onActiveThreadChanged(null)
        mirrored.clear(); streamPresentations.clear(); mirroredRevisions.clear(); messageStatusRevisions.clear()
        renderedEntryCache.clear()
        messageStatusesById.clear(); messageStatusesByClientId.clear()
        failedSubmission=failedSubmission?.takeUnless { it.conversationId == threadId }
        update { it.copy(activeThreadId=null, activeThreadTitle="", timeline=Loadable.Empty, pendingBatch=emptyList(),
            generation=GenerationState.IDLE, composer=ComposerState.EDITING, historyHydrated=true) }
        loadCatalog()
        if (_state.value.draft.isBlank() && _state.value.attachments.isEmpty()) {
            (_state.value.threads as? Loadable.Ready)?.value?.firstOrNull { !it.archived && it.id.value !in deletedThreads }?.let { openThread(it.id.value) }
        }
    }

    private fun changeOrganization(change: (ConversationOrganization) -> ConversationOrganization) {
        if (closed) return
        val requestedScope=scopeFactory()
        beginManagement {
            commitOrganizationChange(requestedScope, change)
        }
    }

    private suspend fun commitOrganizationChange(
        requestedScope: ConversationScope,
        change: (ConversationOrganization) -> ConversationOrganization,
    ): Boolean {
        repeat(MAX_ORGANIZATION_UPDATE_ATTEMPTS) { attempt ->
            currentCoroutineContext().ensureActive()
            if (closed || requestedScope != scopeFactory()) return false
            // Reapply the same action to each fresh CAS base so another surface's
            // unrelated edits and the user's original action are both retained.
            val current=repository.readOrganization()
            currentCoroutineContext().ensureActive()
            if (closed || requestedScope != scopeFactory()) return false
            val next=change(current)
            if (next == current) { installOrganization(current); return true }
            try {
                val committed=repository.updateOrganization(current.revision,next)
                currentCoroutineContext().ensureActive()
                if (closed || requestedScope != scopeFactory()) return false
                installOrganization(committed)
                return true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (closed || requestedScope != scopeFactory()) return false
                // Only a confirmed CAS conflict permits another write. A lost
                // response may already have committed and must remain visible.
                if (attempt == MAX_ORGANIZATION_UPDATE_ATTEMPTS-1 ||
                    errorCodeOf(failure).substringAfterLast(':') != "ORGANIZATION_CONFLICT") throw failure
            }
        }
        return false
    }

    private fun installOrganization(organization: ConversationOrganization) {
        if (organization.revision < _state.value.organization.revision) return
        update { state -> state.copy(organization=organization,
            selectedFolderId=state.selectedFolderId?.takeIf { id -> organization.folders.any { it.folderId == id } },
            threads=(state.threads as? Loadable.Ready)?.let {
            Loadable.Ready(organization.sort(it.value))
        } ?: state.threads) }
    }

    fun selectFolder(folderId: String?) {
        update { state -> state.copy(selectedFolderId = folderId?.takeIf { id ->
            state.organization.folders.any { it.folderId == id }
        }) }
    }

    fun createFolder(name: String) {
        val clean=name.trim()
        if (clean.isBlank()) return
        val id="folder_"+UUID.randomUUID().toString()
        changeOrganization { it.copy(folders=it.folders+ConversationFolder(id,clean)) }
    }
    fun renameFolder(folderId: String, name: String) {
        val clean=name.trim()
        if (clean.isBlank()) return
        changeOrganization { state ->
            check(state.folders.any { it.folderId == folderId }) { "FOLDER_NOT_FOUND" }
            state.copy(folders=state.folders.map { if (it.folderId == folderId) it.copy(name=clean) else it })
        }
    }
    fun deleteFolder(folderId: String) = changeOrganization { state ->
        state.copy(folders=state.folders.filterNot { it.folderId == folderId }, assignments=state.assignments.filterValues { it != folderId })
    }
    fun assignThreadToFolder(threadId: String, folderId: String?) {
        pendingFolderAssignments.remove(threadId)
        changeOrganization { state ->
            check(folderId == null || state.folders.any { it.folderId == folderId }) { "FOLDER_NOT_FOUND" }
            state.copy(assignments=if (folderId == null) state.assignments-threadId else state.assignments+(threadId to folderId))
        }
    }
    fun setThreadSortMode(mode: ConversationSortMode) = changeOrganization { it.copy(sortMode=mode) }
    fun reorderThreads(orderedIds: List<String>) = changeOrganization { state ->
        check(orderedIds.size == orderedIds.toSet().size) { "CONVERSATION_ORDER_INVALID" }
        // Reordering a filtered folder retains every other conversation's relative order.
        val supplied=orderedIds.toSet()
        val visible=state.sort((_state.value.threads as? Loadable.Ready)?.value.orEmpty()).map { it.id.value }
        val current=(if (state.sortMode == ConversationSortMode.CUSTOM) state.customOrder+visible else visible+state.customOrder).distinct()
        val iterator=orderedIds.iterator()
        val merged=current.map { id -> if (id in supplied && iterator.hasNext()) iterator.next() else id }.toMutableList()
        while (iterator.hasNext()) merged.add(iterator.next())
        state.copy(sortMode=ConversationSortMode.CUSTOM, customOrder=merged.distinct())
    }

    private fun managementBusyThreadIds(state: WorkbenchUiState): Set<String> = buildSet {
        addAll(activeWork.conversationIds())
        pendingSubmission?.conversationId?.let(::add)
        frozenBatches.values.forEach { add(it.conversationId) }
        collectingUnits.values.forEach { add(it.first) }
        pendingCreation?.sourceThreadId?.let(::add)
        if (state.generation in setOf(GenerationState.QUEUED,GenerationState.RUNNING,GenerationState.CANCEL_REQUESTED,GenerationState.OUTCOME_UNKNOWN)) {
            state.activeThreadId?.let(::add)
        }
    }

    override fun close() {
        if (closed) return
        endLocalSendRecovery()
        cancelLocalRecoveryDraft(restoreComposer = false)
        closingJobs=controllerJob.children.toList()
        closed = true
        activeWork.clear()
        historyWindow.reset()
        _state.update { it.copy(isOnline=false, localSendRecoveryActive=false, agentQuestions=emptyList(),
            historyWindow=WorkbenchHistoryWindowState()) }
        controllerJob.cancel()
        timelineJob?.cancel()
        attachmentJobs.values.forEach { it.cancel() }
        attachmentJobs.clear()
        attachmentPreviews.clear()
        timelineSnapshots.clear()
        executionFacts.clear()
        turnFileChanges.clear()
        provisionalGenerationAliases.clear()
        executionStepArrivalOrder.clear()
        mirroredArrivalOrder.clear()
        waitingAttachmentSubmissions.clear()
        composerDrafts.clear()
        historicalAttachments.evictAll()
        mediaJobs.values.forEach { it.cancel() }; mediaJobs.clear()
        downloadJobs.values.forEach { it.cancel() }; downloadJobs.clear()
        originalJobs.values.forEach { it.cancel() }; originalJobs.clear()
        originalImages.evictAll()
        localArchiveJobs.values.forEach { it.cancel() }; localArchiveJobs.clear()
        bootstrapJob?.cancel()
        creationSendJob?.cancel()
        creationWatchdog?.cancel()
        creationGraceJob?.cancel()
        creationGraceJob = null
        pendingCreation = null
        settledCreations.clear()
        creationsAwaitingCatalog.clear()
        synchronized(approvalLock) {
            approvalCards.clear()
            approvalFallbacks.clear()
        }
        eventJob?.cancel()
        healthJob?.cancel()
        generationJob?.cancel()
        disarmReplyWatchdog()
        batcher.close()
        onClosed()
    }

    /** 正常账号切换先提交，再等所有旧 IO 收尾；即时认证撤销仍使用同步 close。 */
    suspend fun closeAndAwait() {
        // 先停止接收新的远端操作，再等待发送与本地提交共用的持久化锁。
        if (!retiring) {
            retiring = true
            endLocalSendRecovery()
            cancelLocalRecoveryDraft(restoreComposer = false)
            historyWindow.cancelOlder()
            remoteConversationOnline = false
            update { it }
        }
        retireAndAwait()
    }

    private suspend fun retireAndAwait() = persistenceLifecycleMutex.withLock {
        currentCoroutineContext().ensureActive()
        if (persistenceRetired) {
            retirementFailure?.let { throw it }
            return@withLock
        }
        val caller=currentCoroutineContext()[Job]
        var failure: Throwable? = if (closed) checkpointFailure else null
        // Once retirement owns this local boundary, caller cancellation cannot
        // abandon its disk commit. It is propagated after the real result is
        // recorded, never cached as another caller's cancellation.
        withContext(NonCancellable) {
            if (!closed) {
                try { flushOpenPersistence() }
                catch (cause: Throwable) { failure=retirementStorageFailure(cause) }
            }
            close()
            closingJobs.distinct().filter { it !== caller }.forEach { it.join() }
            cancelledSendPersistenceFailure?.let { cause ->
                if (failure == null) failure=retirementStorageFailure(cause)
                else if (failure !== cause) failure?.addSuppressed(cause)
            }
            try { (persistence as? AwaitableWorkbenchPersistence)?.let { store -> withContext(persistenceDispatcher) { store.closeStore() } } }
            catch (cause: Throwable) {
                if (failure == null) failure=retirementStorageFailure(cause) else failure?.addSuppressed(cause)
            }
            retirementFailure=failure
            persistenceRetired=true
        }
        caller?.ensureActive()
        failure?.let { throw it }
    }

    private fun retirementStorageFailure(cause: Throwable): Throwable =
        if (cause is CancellationException) java.io.IOException("LOCAL_SAVE_INTERRUPTED", cause) else cause

    fun cancel() = close()

    fun updateDebouncePolicy(policy:DebouncePolicy) { batcher.updatePolicy(policy) }

    private val batcher = DebounceBatcher(
        scope = workScope,
        policy = debouncePolicy,
        onFlush = { conversationScope, conversationId, messages ->
            submitBatch(conversationScope, conversationId, messages)
        },
    )

    init {
        persistence?.load()?.let { saved ->
            saved.composerDrafts.forEach { composerDrafts[it.threadId] = it }
            saved.pendingSubmissions.forEach { recoveredAttachmentSubmissions[it.conversationId] = it.toDraftSubmission() }
            val restoreComposer = restoreLastThread || saved.threadId == null
            if (!restoreLastThread && saved.threadId != null) deferredThreadCheckpoint = saved
            saved.cancellations.forEach { rememberCancelledGeneration(it.conversationId, it.generationId) }
            saved.messageGenerations.forEach { messageGenerations[it.conversationId to it.messageId] = MessageGeneration(it.generationId, it.revision) }
            saved.pendingFolderAssignments.forEach { pendingFolderAssignments[it.conversationId] = it.folderId }
            folderAssignmentScope = scopeFactory()
            unconfirmedConversationCreation = saved.pendingConversationCreation?.let {
                ConversationCreationAttempt(scopeFactory(), it.clientId, it.folderId, it.mayHaveBeenSent)
            }
            deletedThreads.addAll(saved.deletedThreadIds)
            threadsSnapshotRevision=saved.threadsSnapshotRevision
            hydrateInitialSendAtoms(buildSet {
                saved.threadId?.let(::add)
                saved.submission?.conversationId?.let(::add)
                saved.localRecoveryDrafts.forEach { add(it.conversationId) }
                saved.batches.forEach { add(it.conversationId) }
            }, saved.localRecoveryDrafts.map { it.clientMessageId }.toSet())
            restoreLocalRecoveryDrafts(saved.localRecoveryDrafts)
            saved.batches.forEach { b -> if (b.sealed) frozenBatches[b.batchId]=b else b.messages.forEach { collectingUnits[it.clientMessageId.value]=b.conversationId to it } }
            activeThreadId = saved.threadId.takeIf { restoreLastThread }
            val openedSavedThread = activeThreadId != null
            if (openedSavedThread) {
                // 可读镜像负责证明完整性，检查点只先恢复已见记录和编辑状态。
                beginHistoryOpening(saved.hasCompleteHistory || persistence !is AwaitableWorkbenchPersistence)
            }
            if (restoreLastThread) {
                mirrored.putAll(
                    saved.messages
                        .mapNotNull(::projectForMirror)
                        .associateBy { it.id }
                )
                restoreMirroredRevisions(saved.messages,saved.revisions)
            }
            handledEventIds.addAll(saved.eventIds)
            userRenamedThreads.addAll(saved.renamedThreads)
            draftRevision = if (restoreComposer) saved.draftRevision else 0
            failedSubmission = saved.submission?.toDraftSubmission() ?: recoveredAttachmentSubmissions[activeThreadId]
            saved.threadId?.let(::reconcileDeletedRecoveryUnits)
            val displayedSubmission = failedSubmission?.takeIf { it.conversationId == activeThreadId }
            val displayedOutcomeUnknown = displayedSubmission?.let { submission ->
                activeThreadId?.let { atomsFor(it)[submission.clientMessageId]?.submissionState } ==
                    LocalSubmissionState.OUTCOME_UNKNOWN
            } == true
            val restoredRows = renderTimeline()
            val showRestoredHistory = openingHistoryEpoch != threadEpoch ||
                (!canReadRemoteHistory() && restoredRows.isNotEmpty())
            if (openedSavedThread && showRestoredHistory) {
                openingHistoryEpoch = null
                rememberOpeningPresentationRows(restoredRows)
            }
            val cleanSavedThreads = saved.threads.map { it.copy(title = ContextInjectionFilter.sanitizeTitleText(it.title)) }
            _state.value = _state.value.copy(threads = if (cleanSavedThreads.isEmpty()) Loadable.Empty else Loadable.Ready(saved.organization.sort(cleanSavedThreads)),
                organization=saved.organization, pendingFolderAssignments=pendingFolderAssignments.toMap(),
                activeThreadId = activeThreadId, activeThreadTitle = if (restoreLastThread) ContextInjectionFilter.sanitizeTitleText(saved.title) else "",
                timelineRequestEpoch = threadEpoch,
                timelineOpenedAtNs = if (openedSavedThread) System.nanoTime() else 0,
                timelineDataSource = "local".takeIf { openedSavedThread && showRestoredHistory },
                draftVersion=saved.draftVersion,
                draft = if (restoreComposer) {
                    if (saved.draftExplicit) saved.draft else saved.draft.ifBlank { displayedSubmission?.text.orEmpty() }
                } else "",
                attachments = if (restoreComposer) {
                    val owned = saved.composerDrafts.firstOrNull { it.threadId == activeThreadId }?.attachments ?: saved.attachments
                    val restored = attachmentCoordinator?.restoredDrafts().orEmpty().associateBy { it.id }
                    owned.map { restored[it.id] ?: it }
                } else emptyList(),
                pendingBatch=saved.batches.filter { it.conversationId==activeThreadId }.flatMap { b ->
                    b.messages.filterNot { atomsFor(b.conversationId)[it.clientMessageId.value]?.isDeleted == true }.map { m ->
                        TimelineEntry(
                            "local_"+m.clientMessageId.value,
                            "user",
                            m.command?.rawText ?: m.text,
                            true,
                            atomsFor(b.conversationId)[m.clientMessageId.value]?.timestamp ?: 0L,
                            true,
                            b.batchId,
                        )
                    }
                },
                historyHydrated = !openedSavedThread || sendAtomPersistence == null || openingHistoryEpoch != threadEpoch,
                timeline = when {
                    !showRestoredHistory -> Loadable.Loading
                    restoredRows.isEmpty() -> Loadable.Empty
                    else -> Loadable.Ready(restoredRows)
                },
                composer = if (restoreComposer && displayedSubmission != null) ComposerState.FAILED else ComposerState.EDITING,
                hasRecoverableSubmissions = recoveredAttachmentSubmissions.containsKey(activeThreadId) || frozenBatches.values.any { it.conversationId == activeThreadId } || collectingUnits.values.any { it.first == activeThreadId } ||
                    activeThreadId?.let { recoverableOrdinaryAtoms(it).isNotEmpty() } == true,
                notice = if (!restoreComposer || displayedOutcomeUnknown) null else if (displayedSubmission != null) "SEND_OUTCOME_UNKNOWN:点击发送可查询并重试原消息" else if (frozenBatches.values.any { it.conversationId == activeThreadId } || collectingUnits.values.any { it.first == activeThreadId }) "SEND_OUTCOME_UNKNOWN:请确认并查询待处理批次" else null)
            attachmentCoordinator?.let { coordinator ->
                _state.value.attachments.forEach { observeAttachment(coordinator,it.id.value) }
            }
            onActiveThreadChanged(activeThreadId)
            if (activeThreadId != null) { observeThreadEvents(); activeThreadId?.let(::reloadTimeline) }
        }
        refreshThreads()
        if (supportsConversationManagement) observeThreadEvents()
        workScope.launch { activeWork.ids.collect { update { it } } }
        observeAgentQuestions()
        loadCatalog()
        observeStreamHealth()
        recoverKnownMedia()
        (repository as? GenerationTracker)?.let { tracker ->
            generationJob = tracker.observations()?.let { snapshots ->
                workScope.launch { snapshots.collect { applyGenerationSnapshot(tracker, it) } }
            }
        }
    }

    private suspend fun applyGenerationSnapshot(tracker: GenerationTracker, snapshot: GenerationSnapshot) {
        val threadId = activeThreadId ?: return
        val authoritative = tracker.generationSnapshot != null
        if (authoritative && snapshot.conversationId != threadId) return
        val id = snapshot.generationId ?: observedTurn(threadId).takeIf { snapshot.state.isTurnTerminal() }
        if (!canPublishGeneration(threadId, id, snapshot, authoritative)) return
        if (snapshot.state.isTurnTerminal() && !awaitCurrentTerminal(tracker, snapshot, threadId, id)) return
        publishGenerationObservation(threadId, snapshot.copy(generationId = id), authoritative)
    }

    private fun canPublishGeneration(threadId: String, id: String?, snapshot: GenerationSnapshot, authoritative: Boolean): Boolean = when {
        isPreviousTurn(threadId, id) -> false
        snapshot.state.isActiveTrackedTurn() -> !isRetiredProgress(threadId, id) &&
            snapshot.state.withStopConnection(remoteConversationOnline) == snapshot.state
        snapshot.state == GenerationState.IDLE && authoritative ->
            snapshot.isIdleFor(threadId) && snapshot != _state.value.generationSnapshot && !keepStateOnIdleSnapshot(threadId)
        else -> true
    }

    private suspend fun awaitCurrentTerminal(
        tracker: GenerationTracker, snapshot: GenerationSnapshot, threadId: String, generationId: String?,
    ): Boolean {
        if (generationId == null && !localTurnClientsByThread[threadId].isNullOrEmpty()) return false
        val epoch = threadEpoch
        val requestRevision = generationFactRevision
        // 等待终态之前已到达的事件落盘，避免输入恢复早于时间线结算。
        (repository as? com.openandroidintelligence.conversation.ports.EventCommitBarrier)?.awaitPendingEventCommits()
        activeEventApplyCount.first { it == 0 }
        if (threadEpoch != epoch || activeThreadId != threadId || generationFactRevision != requestRevision) return false
        val latest = tracker.generationSnapshot?.value
        return if (latest != null) snapshot.terminalStillApplies(latest, generationId)
        else tracker.generationState?.value == snapshot.state
    }

    private fun keepStateOnIdleSnapshot(threadId: String): Boolean {
        val id = observedTurn(threadId)
        val awaitingCancel = requestedCancellations[threadId to id]?.factRevision == generationFactRevision
        return !remoteConversationOnline || (id == null && !localTurnClientsByThread[threadId].isNullOrEmpty()) ||
            _state.value.generation.preservesOutcomeWhenTrackerIsIdle(awaitingCancel, hasUnconfirmedCancellation(threadId))
    }

    private fun hasUnconfirmedCancellation(threadId: String): Boolean =
        unconfirmedCancellationRevision == generationFactRevision && observedTurn(threadId) != null

    private fun publishGenerationObservation(threadId: String, snapshot: GenerationSnapshot, authoritative: Boolean) {
        val id = snapshot.generationId
        val pending = requestedCancellations[threadId to (id ?: observedTurn(threadId))]
            ?.takeIf { it.factRevision == generationFactRevision }
        pending?.observe(snapshot)
        val generation = snapshot.observedState(pending, threadId to id in cancelledGenerations, authoritative).withStopConnection(remoteConversationOnline)
        if (_state.value.generation == GenerationState.CANCEL_REQUESTED && generation == GenerationState.OUTCOME_UNKNOWN)
            unconfirmedCancellationRevision = generationFactRevision
        val clients = if (generation.isTurnTerminal()) {
            settleObservedGeneration(threadId, id, generation, snapshot.failure)
        } else emptySet()
        if (authoritative && openingHistoryEpoch == threadEpoch && id != null) openingPresentationIdentities += "generation:$id"
        if (snapshot.state != GenerationState.IDLE) observeGenerationIdentity(id)
        publishGenerationSettlement(threadId, generation, clients, snapshot.takeIf { authoritative })
    }

    private fun publishGenerationSettlement(
        threadId: String, generation: GenerationState, clients: Set<String>, snapshot: GenerationSnapshot? = null,
        refreshTimeline: Boolean = generation.isTurnTerminal(), notice: (String?) -> String? = { it },
    ) = update { state ->
        if (snapshot?.confirmsGenerationChange(threadId) == true) {
            val latest = (repository as? GenerationTracker)?.generationSnapshot?.value
            if (state.activeThreadId != threadId || !snapshot.isStillPublishable(latest)) return@update state
            inactiveGenerations.record(threadId, state.generationSnapshot?.generationId, snapshot.generationId)
        }
        val pending = settledPendingBatch(threadId, state.pendingBatch, terminalClients = clients)
        state.copy(generation = generation, pendingBatch = pending, notice = notice(state.notice),
            generationSnapshot = snapshot ?: state.generationSnapshot,
            timeline = if (refreshTimeline || pending.size != state.pendingBatch.size) Loadable.Ready(renderTimeline(pending))
            else state.timeline)
    }

    private fun settleObservedGeneration(
        threadId: String, generationId: String?, generation: GenerationState, failure: ConversationFailure?,
        receipt: VerifiedConversationEvent.MessageStatus? = null,
    ): Set<String> {
        val clientId = receipt?.clientMessageId?.value
        val clients = terminalClientIds(threadId, generationId, clientId, belongsToCurrentTurn = true)
        val occurredAt = receipt?.occurredAt ?: 0L
        if (generation == GenerationState.FAILED) recordTurnFailure(threadId, generationId, clients.firstOrNull(), failure,
            receipt?.errorCode, occurredAt, fromLiveEvent = receipt != null)
        if (generation == GenerationState.CANCELLED && generationId != null) rememberCancelledGeneration(threadId, generationId)
        finishStreaming(threadId, generationId, generation, occurredAt, clientId, belongsToCurrentTurn = true)
        return clients
    }

    private fun recoverKnownMedia() {
        val durable=persistence as? AwaitableWorkbenchPersistence ?: return
        if (media == null || closed) return
        workScope.launch {
            try {
                // 启动补存逐个入队并等待，避免大量旧引用一次性创建无界数量的任务。
                withContext(persistenceDispatcher) { durable.loadKnownMediaMessages() }.forEach { message ->
                    val threadId=message.conversationId?.value ?: return@forEach
                    message.parts.filterIsInstance<com.openandroidintelligence.conversation.model.MessagePart.Attachment>().forEach { part ->
                        if (closed) return@launch
                        val key=historicalAttachmentKey(threadId,part.draftId.value)
                        val knownSize = part.sizeBytes
                        val knownDigest = part.sha256
                        if (knownSize != null && knownDigest != null) try {
                            withContext(mediaDispatcher) { media.restoreKnownOriginal(threadId,part.draftId.value,knownSize,knownDigest) }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { update { it.copy(notice="LOCAL_MEDIA_RECOVERY_FAILED:LOCAL_MEDIA_UNAVAILABLE") } }
                        scheduleHistoricalMedia(threadId,listOf(message.copy(parts=listOf(part))))
                        mediaJobs[key]?.join()
                        attachmentCoordinator?.restoredDrafts()?.firstOrNull { attachmentCoordinator.remoteAttachmentId(it.id.value)==part.draftId.value }
                            ?.let { localArchiveJobs[it.id.value]?.join() }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (!closed) update { it.copy(notice="LOCAL_MEDIA_RECOVERY_FAILED:${errorCodeOf(failure)}") } }
        }
    }

    /** 回执流中断时补读历史，重试耗尽时提示用户。 */
    private fun observeStreamHealth() {
        val source = streamHealthSource ?: return
        healthJob?.cancel()
        healthJob = workScope.launch {
            launch {
                source.streamFailureDetail.collect { detail -> update { it.copy(streamFailureDetail = detail) } }
            }
            launch {
                source.streamFailure.collect { failure ->
                    if (failure != null) _state.update { it.copy(notice = "EVENTS_FAILED:$failure") }
                    else _state.update { state -> state.copy(notice = state.notice?.takeUnless { it.startsWith("EVENTS_FAILED:NATIVE_EVENT_SYNC_FAILED:") }) }
                }
            }
            source.streamHealth.collect { health ->
                val previous = _state.value.streamHealth
                update { state -> state.copy(
                    streamHealth = health,
                    notice = state.notice?.takeUnless {
                        health == com.openandroidintelligence.conversation.model.StreamHealth.LIVE && it == STREAM_FAILED_NOTICE
                    },
                ) }
                if (previous == com.openandroidintelligence.conversation.model.StreamHealth.LIVE &&
                    health != com.openandroidintelligence.conversation.model.StreamHealth.LIVE
                ) {
                    activeThreadId?.let(::reloadTimeline)
                }
                if (health == com.openandroidintelligence.conversation.model.StreamHealth.LIVE && previous != health) {
                    refreshThreads()
                    repository.retryAllPendingDeliveries()
                }
                if (health == com.openandroidintelligence.conversation.model.StreamHealth.FAILED) {
                    update { it.copy(notice = it.notice?.takeIf { notice -> notice.startsWith("EVENTS_FAILED:NATIVE_EVENT_SYNC_FAILED:") }
                        ?: STREAM_FAILED_NOTICE) }
                }
            }
        }
    }

    /** 首帧超时先补读历史，持续无回复时再提示用户。 */
    private fun armReplyWatchdog(conversationId: String, clientMessageIds: Collection<String>, generationId: String?) {
        if (!replyTimeouts.enabled) return
        val target = ReplyWatchdogTarget(conversationId, clientMessageIds.toSet(), generationId)
        replyWatchdog?.cancel()
        awaitingReply = target
        replyWatchdog = workScope.launch {
            delay(replyTimeouts.firstReplyMillis)
            if (awaitingReply !== target) return@launch
            // The event for this reply may have been produced while the stream
            // was down; the timeline is the authoritative answer either way.
            if (activeThreadId == conversationId) reloadTimeline(conversationId)
            delay((replyTimeouts.giveUpMillis - replyTimeouts.firstReplyMillis).coerceAtLeast(0L))
            if (awaitingReply !== target) return@launch
            awaitingReply = null
            update { state ->
                if (state.activeThreadId != conversationId) return@update state
                state.copy(
                    notice = "REPLY_TIMEOUT:NO_REPLY_RECEIVED",
                    generation = if (state.generation == GenerationState.RUNNING) {
                        GenerationState.RUNNING
                    } else {
                        GenerationState.OUTCOME_UNKNOWN
                    },
                )
            }
        }
    }

    private fun disarmReplyWatchdog() {
        replyWatchdog?.cancel()
        replyWatchdog = null
        awaitingReply = null
    }

    /** Older turns may still publish after a follow-up has armed its watchdog. */
    private fun disarmReplyWatchdogFor(
        conversationId: String,
        generationId: String?,
        clientMessageId: String? = null,
        belongsToCurrentTurn: Boolean = false,
    ) {
        val target = awaitingReply ?: return
        if (target.conversationId != conversationId) return
        val isExactMessage = clientMessageId != null && clientMessageId in target.clientMessageIds
        val hasGenerationIds = generationId != null && target.generationId != null
        val isExactGeneration = hasGenerationIds && generationId == target.generationId
        if (isExactMessage || isExactGeneration || (!hasGenerationIds && belongsToCurrentTurn)) {
            disarmReplyWatchdog()
        }
    }

    fun retryTimeline() {
        activeThreadId?.let(::reloadTimeline) ?: refreshThreads()
    }

    fun loadOlderHistory() {
        if (closed || retiring || !_state.value.historyWindow.canLoadOlder) return
        val thread = activeThreadId ?: return
        val target = OlderHistoryTarget(thread, threadEpoch, scopeFactory())
        val read = historyWindow.beginOlder(canReadRemoteHistory()) ?: return
        update { it }
        historyWindow.track(read, workScope.launch { readOlderHistory(target, read) })
    }

    internal fun expandSamePageHistory(threadId: String?, epoch: Long, startId: String) {
        val thread = activeThreadId ?: return
        if (closed || retiring || threadId != thread || epoch != threadEpoch) return
        val batch = historyWindow.takeSamePageTurn(startId) ?: return
        applyOlderHistory(thread, batch, emptySet())
        update { it.copy(timeline = historyTimelineLoadable(thread, renderTimeline())) }
    }

    internal fun dismissOlderHistoryFailure(id: Long) {
        if (historyWindow.dismissFailure(id)) update { it }
    }

    fun retryPendingDeliveries() {
        activeThreadId?.let(::schedulePendingDeliveryDrain)
    }

    fun refreshThreads() {
        if (closed || _state.value.managingThreads) return
        retryFolderAssignments()
        val epoch=++threadRequestEpoch
        val mutationEpoch=organizationMutationEpoch
        val requestedScope=scopeFactory()
        val requestedThreadEpoch=threadEpoch
        val requestedActiveId=activeThreadId
        update { if (it.threads is Loadable.Ready || it.threads is Loadable.Empty) it else it.copy(threads = Loadable.Loading) }
        workScope.launch {
            try {
                val local = (persistence as? AwaitableWorkbenchPersistence)?.let { store ->
                    val started = System.nanoTime()
                    withContext(persistenceDispatcher) { store.loadConversations() }.also {
                        GatewayLog.protocolEvidence("local.list_read", mapOf("elapsedNs" to System.nanoTime() - started,
                            "source" to "local", "found" to (it != null)))
                    }
                }
                if (closed || epoch != threadRequestEpoch || requestedScope != scopeFactory()) return@launch
                if (local != null && _state.value.threads !is Loadable.Ready) {
                    val cached = _state.value.organization.sort(
                        local.conversations
                            .filterNot { it.id.value in deletedThreads }
                            .map { it.copy(title = ContextInjectionFilter.sanitizeTitleText(it.title)) }
                    )
                    update { it.copy(threads = if (cached.isEmpty()) Loadable.Empty else Loadable.Ready(cached)) }
                }
                if (!canReadConversations()) {
                    if (local == null && _state.value.threads !is Loadable.Ready && _state.value.threads !is Loadable.Empty) {
                        val connecting = _state.value.streamHealth in setOf(
                            com.openandroidintelligence.conversation.model.StreamHealth.CONNECTING,
                            com.openandroidintelligence.conversation.model.StreamHealth.RECONNECTING,
                        )
                        if (!connecting) update { it.copy(threads=Loadable.Failed("AGENT_OFFLINE")) }
                    }
                    return@launch
                }
                val remoteStarted = System.nanoTime()
                val page=repository.completeConversations(requestedScope)
                GatewayLog.protocolEvidence("remote.list_synced", mapOf("elapsedNs" to System.nanoTime() - remoteStarted,
                    "source" to "remote", "authoritative" to page.authoritative))
                val organization=if (supportsConversationManagement) repository.readOrganization() else _state.value.organization
                if (closed || epoch != threadRequestEpoch || mutationEpoch != organizationMutationEpoch || requestedScope != scopeFactory()) return@launch
                // Snapshot tokens identify coherent pages; host digest values have
                // no numerical order. Request/mutation epochs above reject late reads.
                threadsSnapshotRevision=page.snapshotRevision
                val installedOrganization=organization.takeUnless { it.revision < _state.value.organization.revision } ?: _state.value.organization
                // 缓存页只能补齐已知会话，缺席不能作为删除证据。
                if (page.authoritative) page.conversations.forEach { summary ->
                    creationsAwaitingCatalog.remove(requestedScope to summary.id.value)
                }
                val catalogSummaries = if (page.authoritative) page.conversations else
                    (( _state.value.threads as? Loadable.Ready)?.value.orEmpty() + page.conversations).distinctBy { it.id }
                // 原生会话已创建且可打开时，尚未进入持久化目录不等同于被删除。
                val summaries = (catalogSummaries + creationsAwaitingCatalog.filterKeys { it.first == requestedScope }.values)
                    .distinctBy { it.id }
                val threads=installedOrganization.sort(
                    summaries
                        .filterNot { it.id.value in deletedThreads }
                        .map { it.copy(title = ContextInjectionFilter.sanitizeTitleText(it.title)) }
                )
                update { state -> state.copy(organization=installedOrganization,
                    selectedFolderId=state.selectedFolderId?.takeIf { id -> installedOrganization.folders.any { it.folderId == id } },
                    threads=if (threads.isEmpty()) Loadable.Empty else Loadable.Ready(threads),
                    // A title event's list refresh must honor the same manual-rename protection.
                    activeThreadTitle=if (activeThreadId in userRenamedThreads) state.activeThreadTitle
                        else threads.firstOrNull { it.id.value == activeThreadId }?.title ?: state.activeThreadTitle) }
                val active=activeThreadId
                if (supportsConversationManagement && page.authoritative && active != null && requestedActiveId == active && requestedThreadEpoch == threadEpoch &&
                    bootstrapJob?.isActive != true && !_state.value.creatingThread &&
                    threads.none { it.id.value == active }) {
                    leaveManagedThread(active)
                }
                if (restoreLastThread && activeThreadId == null && bootstrapJob?.isActive != true && !_state.value.creatingThread && _state.value.draft.isBlank() &&
                    _state.value.attachments.isEmpty() && pendingSubmission == null && failedSubmission == null) {
                    threads.firstOrNull { !it.archived }?.let { openThread(it.id.value) }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (epoch != threadRequestEpoch || requestedScope != scopeFactory()) return@launch
                update { state ->
                    if (state.threads is Loadable.Ready || state.threads is Loadable.Empty) state.copy(notice="THREAD_SYNC_FAILED:${errorCodeOf(failure)}")
                    else state.copy(threads=Loadable.Failed(errorCodeOf(failure)))
                }
            }
        }
    }

    private fun onCommandCatalogConnectivityChanged(online: Boolean): Unit = synchronized(catalogLock) {
        catalogTarget = null
        ++catalogRequestEpoch
        catalogLoadJob?.cancel()
        catalogEventJob?.cancel()
        if (online) loadCatalog() else update { it.copy(catalog = Loadable.Idle) }
    }

    fun loadCatalog(): Unit = synchronized(catalogLock) {
        if (closed || retiring || !remoteConversationOnline || !canReadConversations()) return
        val current = _state.value
        val requested = CatalogTarget(scopeFactory(), current.activeThreadId, current.timelineRequestEpoch)
        val target = catalogTarget?.takeIf { it == requested } ?: requested
        val changedTarget = target !== catalogTarget
        if (changedTarget) {
            catalogTarget = target
            catalogEventJob?.cancel()
        }
        val epoch = ++catalogRequestEpoch
        val eventRevision = catalogEventRevision
        catalogLoadJob?.cancel()
        if (changedTarget || _state.value.catalog !is Loadable.Ready) {
            publishCommandCatalog(target, Loadable.Loading)
        }
        if (changedTarget) {
            catalogEventJob = workScope.launch {
                catalogRepository.observe(target.scope.gatewayId, target.conversationId).collect { catalog ->
                    synchronized(catalogLock) {
                        if (isCurrentCatalogTarget(target)) {
                            catalogEventRevision++
                            publishCommandCatalog(target, catalog.toCatalogState())
                        }
                    }
                }
            }
        }
        catalogLoadJob = workScope.launch {
            if (!synchronized(catalogLock) { isCurrentCatalogTarget(target) }) return@launch
            val result = try {
                Result.success(catalogRepository.get(target.scope.gatewayId, languageCode, target.conversationId))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cause: Exception) {
                Result.failure(cause)
            }
            synchronized(catalogLock) {
                if (epoch == catalogRequestEpoch && eventRevision == catalogEventRevision) {
                    publishCommandCatalog(target, result.toLoadable { it.commands.isEmpty() })
                }
            }
        }
    }

    private fun isCurrentCatalogTarget(target: CatalogTarget, state: WorkbenchUiState = _state.value): Boolean =
        !closed && !retiring && remoteConversationOnline && canReadConversations() && catalogTarget === target &&
            scopeFactory() == target.scope && activeThreadId == target.conversationId &&
            state.activeThreadId == target.conversationId && state.timelineRequestEpoch == target.navigationEpoch

    private fun publishCommandCatalog(target: CatalogTarget, catalog: Loadable<AgentCommandCatalog>) {
        // 切换会话与发布目录竞争时，按同一帧状态重新校验归属。
        update { state -> if (isCurrentCatalogTarget(target, state)) state.copy(catalog = catalog) else state }
    }

    private fun AgentCommandCatalog.toCatalogState(): Loadable<AgentCommandCatalog> =
        if (commands.isEmpty()) Loadable.Empty else Loadable.Ready(this)

    /** 宿主交接期间，旧界面已到达的导航和输入仍交给同一会话上下文的新控制器。 */
    fun redirectRetiredNavigation(openThread: (String) -> Unit, editDraft: (String) -> Unit) {
        retiredThreadSelection = openThread
        retiredDraftEditing = editDraft
    }

    /** 助手已创建的会话可能还没出现在宿主目录中，交接时带上已有的创建凭据。 */
    fun openThreadFromAssistant(sender: WorkbenchController, threadId: String): Boolean {
        val scope = scopeFactory()
        if (closed || sender.localConversationScope != scope || sender.state.value.activeThreadId != threadId ||
            threadId in deletedThreads
        ) return false
        val target = scope to threadId
        sender.creationsAwaitingCatalog[target]?.let { creationsAwaitingCatalog.putIfAbsent(target, it) }
        if (activeThreadId == threadId) retryTimeline() else openThread(threadId)
        return activeThreadId == threadId
    }

    fun openThread(threadId: String) {
        val clickedAt = System.nanoTime()
        if (!canOpenThread(threadId)) return
        val openEpoch = prepareThreadOpening(threadId, clickedAt)
        timelineJob = workScope.launch {
            if (!restoreLocalTimeline(threadId) || !canContinueRemoteHistory(openEpoch)) return@launch
            if (isObservedHistory(threadId)) return@launch
            loadPendingDeliveries(threadId)
            restoreOpeningApprovalFallbacks(threadId, openEpoch)
            if (!canContinueRemoteHistory(openEpoch)) return@launch
            syncRecentHistory(threadId, openEpoch, firstOpen = true)
        }
        observeThreadEvents()
    }

    private suspend fun CoroutineScope.restoreOpeningApprovalFallbacks(threadId: String, epoch: Long) {
        timelineLoadResult {
            repository.pendingApprovalFallbacks(threadId).forEach { fallback ->
                if (isCurrentTimelineRequest(threadId, epoch)) rememberApprovalFallback(fallback)
            }
        }.onFailure { failure ->
            // 审批仍可由实时事件送达，读取失败只记录诊断。
            GatewayLog.w("OaiWorkbench", "pending approval fallback read failed: ${failure.javaClass.simpleName}")
        }
    }

    private fun canOpenThread(threadId: String): Boolean {
        if (closed) { retiredThreadSelection?.invoke(threadId); return false }
        if (threadId in deletedThreads) return false
        return activeThreadId != threadId
    }

    private fun prepareThreadOpening(threadId: String, clickedAt: Long): Long {
        cancelLocalRecoveryDraft(restoreComposer = false)
        rememberActiveTimeline()
        rememberComposerDraft()
        val memory = timelineSnapshots[scopeFactory() to threadId]?.takeIf { it.hydrated }
        val restored = deferredThreadCheckpoint?.takeIf { it.threadId == threadId }
        deferredThreadCheckpoint = null
        prepareOpeningSubmission()
        val hasLegacyCache = persistence !is AwaitableWorkbenchPersistence && !restored?.messages.isNullOrEmpty()
        val openEpoch = beginHistoryOpening(memory != null || hasLegacyCache)
        activeThreadId = threadId
        val savedComposer = composerDrafts[threadId]
        restoreOpeningDraftState(threadId, savedComposer, restored)
        onActiveThreadChanged(threadId)
        if (sendAtomPersistence==null) sendAtomsByThread.putIfAbsent(threadId,linkedMapOf())
        clearOpeningMirror()
        memory?.let { restoreOpeningCache(threadId, it) }
        restored?.let { saved ->
            draftRevision = saved.draftRevision
            restoreOpeningMessages(threadId, saved.messages, saved.revisions)
        }
        timelineJob?.cancel()
        disarmReplyWatchdog()
        val waiting = waitingAttachmentSubmissions.values.filter { it.submission.conversationId == threadId }
        pendingSubmission = waiting.lastOrNull()?.submission
        publishThreadOpening(threadId, clickedAt, memory, restored, savedComposer, waiting)
        loadCatalog()
        GatewayLog.protocolEvidence("timeline.opened", mapOf("conversationId" to threadId, "epoch" to threadEpoch,
            "source" to if (memory != null) "memory" else "pending", "clickedAtNs" to clickedAt))
        attachmentCoordinator?.let { coordinator ->
            _state.value.attachments.forEach { observeAttachment(coordinator, it.id.value) }
        }
        return openEpoch
    }

    private fun prepareOpeningSubmission() {
        attachmentTargetRevision++
        if (pendingSubmission?.clientMessageId in waitingAttachmentSubmissions) pendingSubmission = null
        else cancelPendingSubmission()
    }

    private fun restoreOpeningDraftState(threadId: String, savedComposer: SavedComposerDraft?, restored: WorkbenchCheckpoint?) {
        failedSubmission = recoveredAttachmentSubmissions[threadId] ?: failedSubmission?.takeIf { it.conversationId == threadId }
        draftRevision = savedComposer?.revision ?: restored?.draftRevision ?: 0L
    }

    private fun clearOpeningMirror() {
        mirrored.clear(); streamPresentations.clear()
        renderedEntryCache.clear()
        mirroredRevisions.clear()
        messageStatusRevisions.clear()
        messageStatusesById.clear()
        messageStatusesByClientId.clear()
        // 切换会话只清活动消息；账号级审批卡片和其他会话的缩略图需要保留。
    }

    private fun restoreOpeningCache(threadId: String, saved: CachedTimeline) {
        saved.arrivalOrders.forEach { (msgId, order) ->
            mirroredArrivalOrder.putIfAbsent(threadId to msgId, order)
        }
        messageStatusRevisions.putAll(saved.statusRevisions)
        messageStatusesById.putAll(saved.statusesById)
        messageStatusesByClientId.putAll(saved.statusesByClient)
        restoreOpeningMessages(threadId, saved.messages, saved.revisions)
    }

    private fun restoreOpeningMessages(threadId: String, messages: List<TimelineMessage>, revisions: Map<String, Long>) {
        messages.filter { it.isFailureDiagnostic() }.forEach { row ->
            row.generationId?.let { rememberExecutionTerminal(threadId, it, GenerationState.FAILED) }
        }
        mirrored.putAll(
            messages
                .mapNotNull(::projectForMirror)
                .onEach { recordMessageArrival(threadId, it.id) }
                .associateBy { it.id }
        )
        restoreMirroredRevisions(messages,revisions)
    }

    private fun publishThreadOpening(
        threadId: String, clickedAt: Long, memory: CachedTimeline?, restored: WorkbenchCheckpoint?,
        savedComposer: SavedComposerDraft?, waiting: List<FrozenAttachmentSubmission>,
    ) {
        val waitingRows = waiting.mapNotNull { it.visibleEntry }
        val attachments = restored?.attachments ?: savedComposer?.attachments.orEmpty()
        update {
            it.copy(
                activeThreadId = threadId,
                draftEpoch = it.draftEpoch + 1,
                timelineOpenedAtNs = clickedAt,
                timelineRequestEpoch = threadEpoch,
                timelineDataSource = if (memory != null) "memory" else null,
                activeThreadTitle = threadTitleOf(threadId),
                draft = openingDraftText(threadId, restored, savedComposer),
                attachments = attachments.withRestoredAttachments(waiting.flatMap { it.attachments.values }),
                historyHydrated = memory != null || sendAtomPersistence==null,
                timeline = if (memory != null) renderTimeline(waitingRows).let { rows ->
                    if (rows.isEmpty()) Loadable.Empty else Loadable.Ready(rows)
                } else Loadable.Loading,
                pendingBatch = waitingRows,
                pendingDeliveries = emptyList(),
                // 生成状态、输入状态和通知属于原会话，切换时不得带入新会话。
                generation = GenerationState.IDLE,
                composer = if (waiting.isNotEmpty()) ComposerState.WAITING_ATTACHMENTS else ComposerState.EDITING,
                notice = null,
            )
        }
    }

    private fun openingDraftText(threadId: String, restored: WorkbenchCheckpoint?, savedComposer: SavedComposerDraft?): String =
        restored?.let { saved ->
            if (saved.draftExplicit) saved.draft else saved.draft.ifBlank {
                failedSubmission?.takeIf { it.conversationId == threadId }?.text.orEmpty()
            }
        } ?: savedComposer?.text.orEmpty()

    private fun canContinueRemoteHistory(epoch: Long): Boolean = canReadRemoteHistory() && threadEpoch == epoch

    private fun isObservedHistory(threadId: String): Boolean =
        (_state.value.timeline is Loadable.Ready || _state.value.timeline is Loadable.Empty) &&
            (repository as? com.openandroidintelligence.conversation.ports.EventSynchronizedHistory)?.observesHistory(threadId) == true

    private fun CoroutineScope.isCurrentTimelineRequest(threadId: String, epoch: Long): Boolean =
        isActive && activeThreadId == threadId && threadEpoch == epoch

    private fun projectRemoteHistoryMessage(threadId: String, rawMessage: TimelineMessage): TimelineMessage? {
        if (rawMessage.isDeleted || snapshotDeletedIdsByThread[threadId]?.contains(rawMessage.id) == true) return null
        return projectForMirror(rawMessage) ?: run {
            mirrored.remove(rawMessage.id)
            mirroredRevisions.remove(rawMessage.id)
            null
        }
    }

    private fun shouldIngestHistoryMessage(message: TimelineMessage): Boolean {
        val currentRevision = mirroredRevisions[message.id] ?: 0L
        return !mirrored.containsKey(message.id) || replacesUnverifiedProjection(message) ||
            (message.contentRevision?.let { it > currentRevision } == true) || (message.state == "CONFIRMED" && currentRevision == 0L)
    }

    private fun historyTimelineLoadable(threadId: String, rendered: List<TimelineEntry>): Loadable<List<TimelineEntry>> =
        if (rendered.isEmpty() && creationReceiptRow(threadId) == null && approvalRowsForActiveThread().isEmpty()) {
            Loadable.Empty
        } else {
            Loadable.Ready(rendered)
        }

    /** Creates a Gateway-owned conversation without sending a slash command. */
    fun createThread() {
        GatewayLog.protocolEvidence("create.clicked", mapOf("closed" to closed,
            "controllerActive" to controllerJob.isActive, "managingThreads" to _state.value.managingThreads,
            "creatingThread" to _state.value.creatingThread, "bootstrapping" to (bootstrapJob?.isActive == true)))
        if (closed || retiring || _state.value.managingThreads || _state.value.creatingThread || bootstrapJob?.isActive == true) return
        attachmentTargetRevision++
        val sourceThreadId = activeThreadId
        val sourceEpoch = threadEpoch
        val targetFolderId = _state.value.selectedFolderId
        cancelPendingSubmission()
        update { it.copy(creatingThread=true,creationSourceThreadId=sourceThreadId,notice=null) }
        creationSendJob = workScope.launch {
            try {
                val conversation = createGatewayConversation(targetFolderId)
                currentCoroutineContext().ensureActive()
                update { it.copy(creatingThread=false,creationSourceThreadId=null) }
                refreshThreads()
                // Navigation while HTTP is in flight belongs to the user.
                if (threadEpoch == sourceEpoch && activeThreadId == sourceThreadId) {
                    val transferredComposer = SavedComposerDraft(conversation.id.value,_state.value.draft,draftRevision,_state.value.editableAttachments)
                    composerDrafts[conversation.id.value] = transferredComposer
                    openThread(conversation.id.value)
                    update { it.copy(activeThreadTitle=ContextInjectionFilter.sanitizeTitleText(conversation.title)) }
                    GatewayLog.protocolEvidence("create.ui_applied", mapOf("conversationId" to conversation.id.value))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (cause: Exception) {
                update { it.copy(creatingThread=false,creationSourceThreadId=null,
                    notice="CONVERSATION_CREATE_FAILED:${errorCodeOf(cause)}") }
                refreshThreads()
            }
        }
    }

    fun cancelThreadCreation() {
        if (!_state.value.creatingThread) return
        creationSendJob?.cancel()
        if (pendingCreation != null) abandonAgentThreadCreation("CONVERSATION_CREATE_CANCELLED:USER_CANCELLED")
        update { it.copy(creatingThread=false,creationSourceThreadId=null,notice="CONVERSATION_CREATE_CANCELLED:USER_CANCELLED") }
    }

    /**
     * Remembers where a `/new` sent from one thread ended up.
     *
     * The phone does not author conversations, so the only honest receipt is one
     * for a thread this phone actually sent the command from; without a source
     * there is nothing to attach the receipt to.
     */
    private fun rememberCreationReceipt(sourceThreadId: String?, createdThreadId: String) {
        if (sourceThreadId == null || sourceThreadId == createdThreadId) return
        creationReceipts.remove(sourceThreadId)
        creationReceipts[sourceThreadId] = CreationReceipt(createdThreadId, System.currentTimeMillis())
        while (creationReceipts.size > MAX_CREATION_RECEIPTS) {
            val eldest = creationReceipts.keys.firstOrNull() ?: break
            creationReceipts.remove(eldest)
        }
    }

    /** 既有新对话回执与通知共用同一句话。 */
    private val newConversationNotice = "已创建新对话"
    private fun creationReceiptRow(threadId: String): TimelineEntry? {
        val receipt = creationReceipts[threadId] ?: return null
        return TimelineEntry(
            key = "system_new_created_${receipt.threadId}",
            sender = "system",
            text = newConversationNotice,
            isUser = false,
            timestamp = receipt.createdAt,
            pendingAcceptance = false,
            batchGroupId = null,
            systemThreadId = receipt.threadId,
        )
    }

    /**
     * Every approval card this phone has been shown, keyed by approval id.
     *
     * The cards deliberately outlive the thread they arrived in: leaving a
     * conversation and coming back must show the same card with the same
     * countdown and the same outcome, and a settled card must never come back as
     * a question. The map is bounded so a long session cannot grow without end.
     */

    /**
     * Records one approval the Gateway asked for (contract §7.2).
     *
     * A replay of an event the phone already applied changes nothing, and a
     * second `requested` for a card that is already settled is ignored: the
     * Gateway has had its say, and re-opening the question locally would put a
     * live button under a command that is no longer waiting.
     */
    private fun rememberApprovalRequest(
        event: com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.ApprovalRequested,
    ): Unit = synchronized(approvalLock) {
        // A Gateway that cannot take a decision gets no card at all: drawing one
        // would put live buttons under a command whose answer has nowhere to go
        // (contract §4 — never fake a card that cannot be submitted).
        if (closed || !supportsApprovalCards) return
        val existing = approvalCards[event.request.approvalId.value]
        if (existing != null) return
        approvalCards[event.request.approvalId.value] = ApprovalCardState.Waiting(event.request)
        while (approvalCards.size > MAX_APPROVAL_CARDS) {
            val eldest = approvalCards.keys.firstOrNull() ?: break
            approvalCards.remove(eldest)
        }
        reRenderApprovalRows()
    }

    private fun rememberApprovalFallback(
        event: com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.ApprovalTextFallback,
    ): Unit = synchronized(approvalLock) {
        if (closed) return
        val rawId = event.approvalId?.value ?: event.eventId
        val safeId = rawId.replace(Regex("[^A-Za-z0-9._~-]"), "_").take(120)
            .ifBlank { "approval_fallback" }
        val request = com.openandroidintelligence.conversation.model.ApprovalRequest(
            approvalId = com.openandroidintelligence.conversation.model.ApprovalId(safeId),
            conversationId = event.conversationId,
            command = event.command,
            reason = event.reason,
            options = emptyList(),
            timeoutSeconds = 0L,
            requestedAt = event.occurredAt,
            expiresAt = Long.MAX_VALUE,
        )
        approvalFallbacks[safeId] = ApprovalCardState.TextOnly(
            request = request,
            commands = event.commands,
            diagnosticCode = event.diagnosticCode,
        )
        while (approvalFallbacks.size > MAX_APPROVAL_CARDS) {
            approvalFallbacks.remove(approvalFallbacks.keys.first())
        }
        reRenderApprovalRows()
    }

    /**
     * Applies how one approval ended.
     *
     * Only the Gateway may settle a card. Its answer also wins over a press that
     * is still in flight: the user sees the outcome the Gateway recorded rather
     * than the one the phone was hoping for.
     */
    private fun applyApprovalResolution(
        event: com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.ApprovalResolved,
    ): Unit = synchronized(approvalLock) {
        if (closed) return
        val key = event.approvalId.value
        val fallback = approvalFallbacks[key]
        if (fallback != null) {
            if (event.conversationId != null && event.conversationId != fallback.request.conversationId) return
            approvalFallbacks.remove(key)
            approvalCards[key] = ApprovalCardState.Resolved(
                request = fallback.request,
                outcome = event.outcome,
                decidedAt = event.decidedAt,
            )
            reRenderApprovalRows()
            return
        }
        val card = approvalCards[key] ?: return
        if (event.conversationId != null && event.conversationId != card.request.conversationId) return
        if (card is ApprovalCardState.Resolved && card.outcome != ApprovalOutcome.UNKNOWN) {
            return
        }
        approvalCards[key] = ApprovalCardState.Resolved(
            request = card.request,
            outcome = event.outcome,
            decidedAt = event.decidedAt,
        )
        reRenderApprovalRows()
    }

    private data class QuestionTarget(val conversationId: String, val epoch: Long, val scope: ConversationScope)

    private fun questionTarget(state: WorkbenchUiState): QuestionTarget? = state.activeThreadId?.let {
        QuestionTarget(it, state.timelineRequestEpoch, scopeFactory())
    }

    private fun ownsQuestionTarget(target: QuestionTarget, state: WorkbenchUiState): Boolean =
        !closed && !retiring && activeThreadId == target.conversationId && threadEpoch == target.epoch &&
            questionTarget(state) == target

    private fun observeAgentQuestions() {
        workScope.launch {
            _state.map(::questionTarget).distinctUntilChanged().collectLatest { target ->
                if (target == null || !ownsQuestionTarget(target, _state.value)) return@collectLatest
                flow { emitAll(repository.observeAgentQuestions(target.conversationId)) }
                    .catch { emit(emptyList()) }
                    .collect { cards ->
                        val currentCards = cards.filter { it.conversationId == target.conversationId }.distinctBy { it.id }
                        _state.update { state ->
                            if (ownsQuestionTarget(target, state)) state.copy(agentQuestions = currentCards) else state
                        }
                    }
            }
        }
    }

    /** 从卡片来源会话发起动作。仓储认领提交权后，状态仍以观察流为准。 */
    fun submitQuestionAction(
        conversationId: String,
        navigationEpoch: Long,
        questionId: AgentQuestionId,
        action: AgentQuestionAction,
    ) {
        val target = QuestionTarget(conversationId, navigationEpoch, scopeFactory())
        // 进入仓储认领时仍在本次点击的调用栈上，避免助理会话释放后才开始写入。
        workScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!isActive) return@launch
            val state = _state.value
            if (!ownsQuestionTarget(target, state) || !state.isOnline) return@launch
            val card = state.agentQuestions.firstOrNull { it.conversationId == conversationId && it.id == questionId }
                ?: return@launch
            if (card.deadlineAtMillis?.let { clock() >= it } == true) return@launch
            val allowed = when (action) {
                is AgentQuestionAction.Answer -> card.canEditAnswers && !card.replyUnsupported && card.form.accepts(action.answers)
                AgentQuestionAction.Cancel -> card.state == AgentQuestionState.PENDING && card.canCancel
            }
            if (allowed) repository.submitQuestionAction(conversationId, questionId, action)
        }
    }

    /**
     * One button press, sent through the approval's own endpoint.
     *
     * The whole group locks before anything is sent: two presses for one card
     * would be two decisions, and the Gateway is the only thing allowed to say
     * which one counted. A failed press becomes a live card again with a
     * structured notice — it is never painted as the decision the user asked for.
     */
    fun decideApproval(approvalId: String, choice: ApprovalChoice) {
        val requestedScope = scopeFactory()
        val submitting = synchronized(approvalLock) {
            if (closed || retiring) return
            if (!supportsApprovalCards) {
                update { it.copy(notice = ApprovalNotices.UNSUPPORTED) }
                return
            }
            val card = approvalCards[approvalId]
            if (card !is ApprovalCardState.Waiting || card.request.conversationId?.value != activeThreadId) return
            if (choice == ApprovalChoice.UNKNOWN || card.request.options.none { it.choice == choice }) return
            if (card.request.countdownAt(clock()).expired) {
                update { it.copy(notice = ApprovalNotices.EXPIRED) }
                return
            }
            ApprovalCardState.Submitting(card.request, choice).also {
                approvalCards[approvalId] = it
                reRenderApprovalRows()
            }
        }
        workScope.launch {
            val result = submitApprovalDecision(submitting.request.approvalId, choice)
            GatewayLog.protocolEvidence("approval.submission", mapOf(
                "outcome" to result.outcome.name,
                "code" to result.errorCode?.takeIf { APPROVAL_ERROR_CODE.matches(it) },
            ))
            applyApprovalSubmission(approvalId, requestedScope, submitting, result)
        }
    }

    private suspend fun submitApprovalDecision(approvalId: ApprovalId, choice: ApprovalChoice): ApprovalSubmissionResult =
        try {
            repository.submitApprovalDecision(approvalId, choice)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: RemoteRpcException) {
            val outcome = if (cause.deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT)
                ApprovalSubmissionOutcome.FAILED else ApprovalSubmissionOutcome.OUTCOME_UNKNOWN
            ApprovalSubmissionResult(outcome, errorCode = cause.code)
        } catch (_: Exception) {
            ApprovalSubmissionResult(ApprovalSubmissionOutcome.OUTCOME_UNKNOWN, errorCode = "APPROVAL_SUBMISSION_EXCEPTION")
        }

    private fun applyApprovalSubmission(
        approvalId: String,
        requestedScope: ConversationScope,
        card: ApprovalCardState.Submitting,
        result: ApprovalSubmissionResult,
    ): Unit = synchronized(approvalLock) {
        if (closed || scopeFactory() != requestedScope || approvalCards[approvalId] !== card) return
        val latest = when (result.outcome) {
            // 仅有收件回执时继续等事件。带权威结果的回执可直接落定卡片。
            ApprovalSubmissionOutcome.SUBMITTED -> result.settledOutcome ?: return
            ApprovalSubmissionOutcome.ALREADY_RESOLVED -> result.settledOutcome
                ?: result.choice?.toOutcome() ?: ApprovalOutcome.UNKNOWN
            ApprovalSubmissionOutcome.EXPIRED -> result.settledOutcome ?: ApprovalOutcome.TIMED_OUT
            ApprovalSubmissionOutcome.NOT_FOUND, ApprovalSubmissionOutcome.OUTCOME_UNKNOWN -> ApprovalOutcome.UNKNOWN
            ApprovalSubmissionOutcome.UNSUPPORTED, ApprovalSubmissionOutcome.FAILED -> {
                approvalCards[approvalId] = ApprovalCardState.Waiting(card.request)
                reRenderApprovalRows()
                if (activeThreadId == card.request.conversationId?.value) update {
                    it.copy(notice = if (result.outcome == ApprovalSubmissionOutcome.UNSUPPORTED)
                        ApprovalNotices.UNSUPPORTED else ApprovalNotices.FAILED)
                }
                return
            }
        }
        approvalCards[approvalId] = ApprovalCardState.Resolved(card.request, latest, result.decidedAt)
        reRenderApprovalRows()
    }

    /** The rows the active thread's approval cards contribute, oldest first. */
    private fun approvalRowsForActiveThread(): List<TimelineEntry> = synchronized(approvalLock) {
        val threadId = activeThreadId ?: return emptyList()
        (approvalCards.values + approvalFallbacks.values)
            .filter { card -> card.request.conversationId?.value == threadId }
            .map { card ->
                TimelineEntry(
                    key = approvalTimelineKey(card.request.approvalId.value),
                    sender = "system",
                    text = card.request.command,
                    isUser = false,
                    timestamp = card.request.requestedAt,
                    pendingAcceptance = false,
                    batchGroupId = null,
                    approval = card,
                )
            }
            .sortedBy { it.timestamp }
    }

    private fun reRenderApprovalRows() {
        update { state ->
            if (state.timeline is Loadable.Ready || state.timeline is Loadable.Empty) {
                state.copy(timeline = Loadable.Ready(renderTimeline(state.pendingBatch)))
            } else {
                state
            }
        }
    }

    private fun mirrorCommandInSourceThread(sourceThreadId: String, clientMessageId: String, messageId: String) {
        if (activeThreadId != sourceThreadId) return
        mirrored[messageId] = TimelineMessage(
            id = messageId,
            sender = "user",
            parts = listOf(com.openandroidintelligence.conversation.model.MessagePart.Command(NEW_CONVERSATION_COMMAND)),
            timestamp = System.currentTimeMillis(),
            conversationId = ConversationId(sourceThreadId),
        )
        mirroredRevisions.putIfAbsent(messageId, 0L)
        update { state ->
            if (state.activeThreadId != sourceThreadId) state
            else state.copy(timeline = Loadable.Ready(renderTimeline(state.pendingBatch)))
        }
    }

    private fun armCreationWatchdog() {
        if (!newConversationTimeouts.enabled) return
        val waiting = pendingCreation ?: return
        // A new request starts a new wait: a grace armed for the previous one
        // must not end it.
        creationGraceJob?.cancel()
        creationGraceJob = null
        creationWatchdog?.cancel()
        creationWatchdog = workScope.launch {
            delay(newConversationTimeouts.timeoutMillis)
            if (pendingCreation !== waiting) return@launch
            abandonAgentThreadCreation("CONVERSATION_CREATE_TIMEOUT:NO_COMMAND_RESULT")
        }
    }

    private fun disarmCreationWatchdog() {
        creationWatchdog?.cancel()
        creationWatchdog = null
        creationGraceJob?.cancel()
        creationGraceJob = null
    }

    /**
     * Stops trusting that a command result is still on its way.
     *
     * The Agent finished a turn in the thread `/new` was sent from and nothing
     * arrived that names a created conversation. A host that owns the command
     * entry answers with `conversation.command.result`; one that merely passed
     * `/new` on to the Agent never will. Waiting the full timeout after the Agent
     * has visibly answered is exactly the "creating forever" spinner, so the wait
     * ends here — honestly, without inventing a conversation.
     */
    private fun armCreationGrace() {
        if (!newConversationTimeouts.enabled) return
        if (creationGraceJob?.isActive == true) return
        val waiting = pendingCreation ?: return
        creationGraceJob = workScope.launch {
            delay(newConversationTimeouts.commandResultGraceMillis)
            if (pendingCreation !== waiting) return@launch
            abandonAgentThreadCreation("CONVERSATION_CREATE_NO_RESULT:AGENT_REPLIED_WITHOUT_RESULT")
        }
    }

    /**
     * Whether one event is evidence that the `/new` turn is over.
     *
     * Only a reply newer than the thread's state when the command was sent counts:
     * a reconnect replays the account backlog, and history is not evidence about
     * this request. The reply also has to belong to the thread the command was
     * sent from — an answer in some other conversation says nothing about this one.
     *
     * A streaming host publishes the reply as deltas and then a completion; both
     * carry the reply's own timestamp, so either frame is enough to recognise it.
     */
    private fun maybeArmCreationGrace(conversationId: String?, message: TimelineMessage) {
        val waiting = pendingCreation ?: return
        if (conversationId != waiting.sourceThreadId) return
        if (message.sender != "assistant" || message.state != "CONFIRMED") return
        if (message.timestamp <= waiting.replyBaselineTimestamp) return
        armCreationGrace()
    }

    /**
     * The same evidence, read instead of pushed.
     *
     * A reply can also reach the phone through a timeline read — a reconnect, a
     * health-driven reload, a manual retry — and the wait has to end the same way.
     */
    private fun maybeArmCreationGraceFromTimeline(threadId: String) {
        val waiting = pendingCreation ?: return
        if (threadId != waiting.sourceThreadId) return
        // Without a baseline the thread was empty when the command was sent, and a
        // reply read back from it cannot be told apart from one that predates the
        // request: the slower watchdog is the honest answer there.
        if (waiting.replyBaselineTimestamp <= 0L) return
        val newestReply = mirrored.values
            .filter { it.sender == "assistant" && it.state == "CONFIRMED" }
            .maxOfOrNull { it.timestamp }
            ?: return
        if (newestReply > waiting.replyBaselineTimestamp) armCreationGrace()
    }

    private fun abandonAgentThreadCreation(notice: String) {
        val waiting = pendingCreation ?: return
        pendingCreation = null
        // The wait is over either way; a late answer belongs to a request the
        // user has already been told ended, so it must not still move them.
        rememberSettledCreation(waiting)
        disarmCreationWatchdog()
        update { it.copy(creatingThread = false, creationSourceThreadId = null, notice = notice) }
    }

    private fun rememberSettledCreation(waiting: PendingCreation) {
        // Answers parked for this wait die with it: a send judged failed leaves
        // the decision to the user rather than completing it behind their back.
        settledCreations.addLast(SettledCreation(waiting.sourceThreadId, waiting.sourceMessageId))
        while (settledCreations.size > MAX_SETTLED_CREATIONS) settledCreations.removeFirst()
    }

    /**
     * Applies the Agent's answer to `/new`.
     *
     * Only a `created-conversation` outcome naming a conversation is authority
     * to switch, and only while the user is still where the request started:
     * hijacking the screen after they moved on would be the same
     * disagreement in the opposite direction.
     */
    private fun applyAgentThreadCreation(
        event: com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.CommandResult,
    ) {
        val waiting = pendingCreation ?: return
        val eventSource = event.sourceConversationId?.value
        if (eventSource != null && eventSource != waiting.sourceThreadId) return
        // An answer that names a source message while ours is still unnamed
        // cannot be told apart honestly, so it waits for the send response
        // instead of being judged on the conversation alone.
        if (waiting.sourceMessageId == null && !event.sourceMessageId.isNullOrBlank()) {
            if (waiting.parkedResults.none { it.eventId == event.eventId } &&
                waiting.parkedResults.size < MAX_PARKED_CREATION_RESULTS
            ) waiting.parkedResults += event
            return
        }
        if (!isThisCreationAnswer(event, waiting)) return
        when (event.outcome) {
            com.openandroidintelligence.conversation.ports.CommandOutcome.CREATED_CONVERSATION -> {
                val newThreadId = event.conversationId?.value
                if (newThreadId.isNullOrBlank()) {
                    abandonAgentThreadCreation("CONVERSATION_CREATE_FAILED:MISSING_CONVERSATION_ID")
                    return
                }
                // The receipt is kept either way: the user may already have
                // moved on, and the conversation that was created must stay
                // reachable from the thread that asked for it.
                rememberCreationReceipt(waiting.sourceThreadId, newThreadId)
                pendingCreation = null
                disarmCreationWatchdog()
                if (activeThreadId != waiting.sourceThreadId) {
                    update { it.copy(creatingThread = false, creationSourceThreadId = null, notice = newConversationNotice) }
                    refreshThreads()
                    return
                }
                switchToAgentCreatedThread(newThreadId)
            }
            com.openandroidintelligence.conversation.ports.CommandOutcome.REJECTED ->
                abandonAgentThreadCreation("CONVERSATION_CREATE_FAILED:REJECTED")
            com.openandroidintelligence.conversation.ports.CommandOutcome.UNSUPPORTED ->
                abandonAgentThreadCreation("CONVERSATION_CREATE_UNSUPPORTED:COMMAND_REJECTED")
            com.openandroidintelligence.conversation.ports.CommandOutcome.OUTCOME_UNKNOWN ->
                abandonAgentThreadCreation("CONVERSATION_CREATE_FAILED:OUTCOME_UNKNOWN")
        }
    }

    /**
     * Whether one command result is the answer to the request still pending.
     *
     * The event stream is account-wide, so `/new` results produced elsewhere —
     * another device, another thread of this account — arrive here too. A
     * result that names a different source is not ours and must not move the
     * screen; a result with no source at all is accepted only because a
     * Gateway that predates the field cannot be told apart from ours.
     */
    private fun isThisCreationAnswer(
        event: com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.CommandResult,
        waiting: PendingCreation,
    ): Boolean {
        val source = event.sourceConversationId?.value
        if (source != null && source != waiting.sourceThreadId) return false
        val sourceMessage = event.sourceMessageId
        if (!sourceMessage.isNullOrBlank() && waiting.sourceMessageId != null &&
            sourceMessage != waiting.sourceMessageId
        ) return false
        return true
    }

    /**
     * Judges the answers that arrived before the send response did.
     *
     * Once the Gateway has named the `/new` message, every parked result can
     * finally be matched against it; the first one that is ours decides, and
     * the rest are dropped because one request has one answer.
     */
    private fun replayParkedCreationResults(waiting: PendingCreation) {
        val parked = waiting.parkedResults.toList()
        waiting.parkedResults.clear()
        parked.firstOrNull { isThisCreationAnswer(it, waiting) }?.let(::applyAgentThreadCreation)
    }

    /** The single way a Gateway-named conversation becomes the open one. */
    private fun switchToAgentCreatedThread(newThreadId: String) {
        openThread(newThreadId)
        syncThreadMetadata(newThreadId)
        update {
            it.copy(
                creatingThread = false,
                creationSourceThreadId = null,
                notice = newConversationNotice,
            )
        }
    }

    /**
     * Pulls the conversation the Gateway named, so what the user reads comes
     * from the Gateway rather than from what the phone assumed.
     */
    private fun syncThreadMetadata(threadId: String) {
        workScope.launch {
            val detail = runCatching { repository.readConversation(threadId) }.getOrNull()
            refreshThreads()
            if (detail == null) return@launch
            if (activeThreadId == threadId && !isThreadUserRenamed(threadId)) {
                update { it.copy(activeThreadTitle = ContextInjectionFilter.sanitizeTitleText(detail.title)) }
            }
        }
    }

    /** Creates the first thread through the same authoritative Gateway endpoint. */
    private fun bootstrapConversationForFirstMessage(optimisticEntry: TimelineEntry?): Deferred<Result<String>> {
        bootstrapJob?.takeIf { it.isActive }?.let { return it }
        val sourceEpoch = threadEpoch
        return workScope.async {
            try {
                val conversation = createGatewayConversation()
                if (activeThreadId != null || threadEpoch != sourceEpoch) {
                    refreshThreads()
                    return@async Result.success(conversation.id.value)
                }
                activeThreadId = conversation.id.value
                onActiveThreadChanged(conversation.id.value)
                mirrored.clear(); streamPresentations.clear()
                renderedEntryCache.clear()
                mirroredRevisions.clear()
                timelineJob?.cancel()
                update { state ->
                    // The first send was already frozen and shown before the
                    // create request. Its identity stays visible while its
                    // durable send record is written for the new conversation.
                    val pending = optimisticEntry?.let(::listOf).orEmpty()
                    state.copy(activeThreadId = conversation.id.value, activeThreadTitle = ContextInjectionFilter.sanitizeTitleText(conversation.title),
                        timelineRequestEpoch = threadEpoch,
                        timeline = if (pending.isEmpty()) Loadable.Empty else Loadable.Ready(renderTimeline(pending)),
                        pendingBatch = pending, notice = null)
                }
                loadCatalog()
                observeThreadEvents()
                refreshThreads()
                Result.success(conversation.id.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cause: Exception) {
                Result.failure(cause)
            }
        }.also { bootstrapJob = it }
    }

    fun editDraft(text: String) {
        if (closed) { retiredDraftEditing?.invoke(text); return }
        val previous = _state.value
        val opensCommands = text.startsWith("/") && (!previous.draft.startsWith("/") ||
            previous.catalog is Loadable.Idle || (text != previous.draft && (previous.catalog as? Loadable.Failed)?.retryable == true))
        cancelUnfrozenSubmission()
        draftRevision++
        userDraftUpdate = true
        try { update { it.copy(draft = text) } } finally { userDraftUpdate = false }
        if (opensCommands) loadCatalog()
    }

    fun editDraft(text: String, expectedEpoch: Long) {
        if (expectedEpoch != _state.value.draftEpoch) return
        if (closed) {
            val version = retiredDraftVersion ?: _state.value.draftVersion
            retiredDraftVersion = version + 1
            retiredVersionedDraftEditing?.invoke(text, version) ?: retiredDraftEditing?.invoke(text)
            return
        }
        editDraft(text)
    }

    fun editDraftAtVersion(text: String, expectedVersion: Long) {
        if (!closed && _state.value.draftVersion == expectedVersion) editDraft(text)
    }

    fun redirectRetiredDraftEditing(editDraft: (String,Long) -> Unit) {
        retiredVersionedDraftEditing = editDraft
    }

    /** 编辑器的同步快照只有在同一草稿代次内才可冻结。 */
    fun submitComposerDraft(text: String, expectedEpoch: Long,
        delivery: com.openandroidintelligence.conversation.ports.MessageDeliveryMode): Long? {
        if (closed || expectedEpoch != _state.value.draftEpoch) return null
        if (_state.value.draft != text) editDraft(text, expectedEpoch)
        sendDraft(delivery)
        return _state.value.draftEpoch.takeIf { it != expectedEpoch }
    }

    /** 修改下一条草稿时，保留已进入时间线的上一条提交。 */
    private fun cancelUnfrozenSubmission() {
        if (pendingSubmission?.optimisticEntry == null && _state.value.composer != ComposerState.WAITING_ATTACHMENTS)
            cancelPendingSubmission()
    }

    fun cancelPendingSubmission() = cancelPendingSubmission(pendingSubmission)

    private fun cancelPendingSubmission(cancelled: DraftSubmission?) {
        if (cancelled?.recoveryTarget != null) { cancelLocalRecoveryDraft(); return }
        cancelled?.let { removePendingSubmission(it.clientMessageId) }
        if (pendingSubmission?.clientMessageId == cancelled?.clientMessageId) pendingSubmission = null
        if (_state.value.composer == ComposerState.WAITING_ATTACHMENTS)
            update { it.cancelWaitingDraft(cancelled, pendingSubmission != null, draftRevision, ::renderPendingTimeline) }
    }

    private fun renderPendingTimeline(pending: List<TimelineEntry>) = renderTimeline(pending)

    private fun removePendingSubmission(clientId: String) {
        activeWork.cancelPending(clientId)
        waitingAttachmentSubmissions.remove(clientId)
        recoveredAttachmentSubmissions.entries.removeAll { (_, saved) -> saved.clientMessageId == clientId }
    }

    /** 接纳附件选择并开始准备，拒绝时由调用方结算这次导入。 */
    fun addAttachment(selection: com.openandroidintelligence.conversation.ports.LocalAttachmentSelection): Boolean {
        if (closed || _state.value.managingThreads || _state.value.activeThreadArchived) return false
        if (availableAttachmentSlots == 0) {
            update { it.copy(notice = "每条消息最多添加 $MAX_COMPOSER_ATTACHMENTS 个附件，请先移除附件或发送后再添加") }
            return false
        }
        val coordinator = attachmentCoordinator ?: run {
            update { it.copy(notice = "ATTACHMENT_UNAVAILABLE:NO_COORDINATOR") }
            return false
        }
        cancelUnfrozenSubmission()
        draftRevision++
        val target = attachmentTargetRevision to threadEpoch
        attachmentPreparations.update { it + 1 }
        workScope.launch {
            try {
                val draft = coordinator.prepare(selection)
                val draftId = draft.id.value
                if (closed || target != (attachmentTargetRevision to threadEpoch)) {
                    coordinator.discard(draftId)
                    return@launch
                }
                selection.previewBytes?.let { attachmentPreviews[draftId] = it }
                update { state ->
                    state.copy(attachments = state.attachments + draft)
                }
                observeAttachment(coordinator,draftId)
            } finally {
                attachmentPreparations.update { it - 1 }
            }
        }
        return true
    }

    /**
     * 交接前等待草稿附件全部就绪（`VERIFIED`），最多等 [timeoutMillis]。
     *
     * 规格 §3.4：交接只接管已校验的附件；仍有附件在暂存/上传/校验时必须等它完成
     * （有上限），超时或校验失败按严格交接处理。若不等待就直接迁移，未就绪的附件会留在
     * 助手包装器的所有权里，浮层关闭时被连同暂存文件一起丢弃——用户看到的是「附件在
     * 浮层里好好的，上滑进 App 就没了」。
     *
     * 只看**会被迁移的那批附件**：`inFlightAttachmentIds` 属于已经提交给 Agent 的发送，
     * 它们不在草稿里，也不该拖住交接。
     *
     * 还必须等**尚未进草稿的那批导入**结束（[pendingAttachmentImports]）：照片选择器
     * 返回后立刻上滑时，URI 解析还在 IO 线程上，草稿列表此刻是空的。只看列表会把这
     * 一刻判成「没有附件要交接」，主进程接受后浮层关闭，解析结果回来时客户端已被移除，
     * 刚选的文件既没迁移也没有提示。
     *
     * @return true 表示草稿附件现在全部可以迁移（空列表且无导入中同样为 true）。
     */
    suspend fun awaitHandoffAttachments(timeoutMillis: Long): Boolean {
        if (timeoutMillis <= 0L) return false
        return withTimeoutOrNull(timeoutMillis) {
            val settled = combine(_state, pendingAttachmentImports) { state, imports -> state to imports }
                .first { (state, imports) ->
                    val handoff = state.editableAttachments
                    // 导入未结束就不能下结论：列表此刻的空是「还没到」而不是「没有」。
                    imports == 0 && (
                        handoff.all { it.state == AttachmentState.VERIFIED } ||
                            handoff.any { it.state in ATTACHMENT_UPLOAD_ERRORS }
                        )
                }
            settled.second == 0 && settled.first.editableAttachments.all { it.state == AttachmentState.VERIFIED }
        } ?: false
    }

    /**
     * 接管助手浮层里的草稿与附件（「上滑进入主 App」的交接）。
     *
     * 只搬运状态，不发送、不新建会话：调用方必须在 [openThread] 之后再调用本方法，
     * 并以助手草稿为准覆盖输入栏（那是用户刚在浮层里编辑的那一份）。三条禁忌：
     * - **不写 `composerDrafts`**：它在 `openThread` 时被当成权威快照，会把接管结果盖掉；
     * - **不建 `waitingAttachmentSubmissions`**：否则校验一完成就会替用户自动发送；
     * - **不放进 `inFlightAttachmentIds`**：那会让附件在输入栏不可见、也无法提交。
     *
     * 合并规则：**助手侧非空才覆盖**。
     * - 文字：助手草稿为空时保留主 App 输入栏里已有的内容。用户在 App 里写了一半
     *   「hello」、又从浮层上滑过来时，覆盖会把那段字直接抹掉，而浮层里本来就没有
     *   任何东西要交接——这不是「以助手为准」，而是凭空删除用户输入。
     * - 附件：同理，助手侧没有草稿附件时保留主 App 现有附件列表；助手侧有附件时以
     *   助手侧为准（它才是本次交接要搬运的内容），主 App 原有附件由用户自行取舍，
     *   不在这里悄悄合并两份来源，避免同一批文件出现两次。
     *
     * 未 VERIFIED 的附件不迁移：上传/校验仍在浮层所属进程手里，带过来只会是一条
     * 永不推进的引用。调用方必须先等它们就绪（[awaitHandoffAttachments]），这里保留
     * 兜底计数，返回未能迁移的附件数。
     *
     * @param attachments 助手侧草稿附件（按时间顺序）。
     * @return 未能迁移的附件数量。
     */
    fun adoptAssistantDraft(
        draftText: String,
        attachments: List<com.openandroidintelligence.conversation.model.AttachmentDraft>,
    ): Int {
        if (closed) return attachments.size
        val verified = attachments.filter { it.state == AttachmentState.VERIFIED }
        val skipped = attachments.size - verified.size
        val kept = verified
            .fold(emptyList<com.openandroidintelligence.conversation.model.AttachmentDraft>()) { accepted, next ->
                // 槽位按主 App 自己的上限收口：多出来的部分同样算「未迁移」，不能静默丢弃。
                if (accepted.size >= MAX_COMPOSER_ATTACHMENTS) accepted else accepted + next
            }
        val coordinator = attachmentCoordinator
        update { state ->
            state.copy(
                draft = draftText.takeIf(String::isNotBlank) ?: state.draft,
                // 助手侧没有附件 = 没有要交接的附件：保留主 App 现有附件列表。
                attachments = if (kept.isEmpty()) state.attachments else kept,
            )
        }
        if (coordinator != null) kept.forEach { observeAttachment(coordinator, it.id.value) }
        return skipped + (verified.size - kept.size)
    }

    data class AssistantHandoffEditorSnapshot(val revision: Long, val text: String, val attachmentIds: List<String>)

    /** 读取指定会话的接收版本，准备交接时无需切换当前工作台。 */
    fun assistantHandoffEditorSnapshot(threadId: String?): AssistantHandoffEditorSnapshot? {
        if (closed || retiring || threadId in deletedThreads) return null
        if (threadId == activeThreadId) {
            val state = _state.value
            return AssistantHandoffEditorSnapshot(draftRevision, state.draft, state.editableAttachments.map { it.id.value })
        }
        val saved = composerDrafts[threadId]
        val checkpoint = deferredThreadCheckpoint?.takeIf { it.threadId == threadId }
        return AssistantHandoffEditorSnapshot(
            saved?.revision ?: checkpoint?.draftRevision ?: 0L,
            saved?.text ?: checkpoint?.draft.orEmpty(),
            (saved?.attachments ?: checkpoint?.attachments.orEmpty()).map { it.id.value },
        )
    }

    fun isAssistantHandoffReady(): Boolean =
        !closed && !retiring && pendingAttachmentImports.value == 0 && attachmentPreparations.value == 0

    /**
     * 交给主 App 的草稿快照：文字 + 尚未发送的附件。
     *
     * 只读，不改任何状态；已随发送冻结的附件由原提交持有。
     */
    fun assistantDraftForHandoff(): AssistantDraftSnapshot {
        val state = _state.value
        return AssistantDraftSnapshot(
            text = state.draft,
            attachments = state.editableAttachments,
        )
    }

    /** The same live gate is used before recording and before submitting its attachment. */
    fun canSendVoiceAttachment(expectedThreadId: String?): Boolean = attachmentCoordinator != null && !closed && !retiring && allowSending && remoteConversationOnline && remoteSendSupported && activeThreadId == expectedThreadId &&
            !_state.value.managingThreads && !_state.value.activeThreadArchived &&
            !creationBlocksActiveThread() && pendingSubmission == null &&
            _state.value.composer !in setOf(ComposerState.SUBMITTING,ComposerState.WAITING_ATTACHMENTS) &&
            _state.value.generation !in setOf(GenerationState.QUEUED,GenerationState.RUNNING,GenerationState.CANCEL_REQUESTED)

    /** A voice recording is one attachment-only submission and never consumes the text draft. */
    suspend fun sendVoiceAttachment(
        selection: com.openandroidintelligence.conversation.ports.LocalAttachmentSelection,
        expectedThreadId: String?,
    ): Boolean {
        val coordinator = attachmentCoordinator ?: return false
        val epoch = threadEpoch
        fun ready() = canSendVoiceAttachment(expectedThreadId) && threadEpoch == epoch
        if (!ready()) return false
        var draftId: String? = null
        var sendJob: Job? = null
        var submitted = false
        var voiceClientId: String? = null
        val previousGeneration = _state.value.generation
        val attempt = VoiceAttempt()
        suspend fun cleanUnsentVoice() {
            val id = draftId ?: return
            val clientId = voiceClientId
            if (!closed && clientId != null) attempt.conversationId?.let { target ->
                sendAtomsMutex.withLock {
                    val latest = loadSendAtomsOnIo(target)
                    val remaining = latest.filterNot { it.clientMessageId.value == clientId && it.submissionState != LocalSubmissionState.ACCEPTED }
                    if (latest != remaining) saveAtoms(target,remaining)
                    sendAtomsByThread[target] = remaining.associateByTo(linkedMapOf()) { it.clientMessageId.value }
                    activeWork.finishSubmission(clientId, remaining.firstOrNull { atom -> atom.clientMessageId.value == clientId })
                }
            }
            if (failedSubmission?.clientMessageId == clientId) failedSubmission = null
            update { state ->
                val pending = state.pendingBatch.filterNot { it.key == "local_$clientId" }
                state.copy(attachments=state.attachments.filterNot { it.id.value == id },pendingBatch=pending,
                    composer=if (threadEpoch == epoch) ComposerState.EDITING else state.composer,
                    generation=if (threadEpoch == epoch) previousGeneration else state.generation,
                    timeline=if (state.timeline is Loadable.Ready) Loadable.Ready(renderTimeline(pending)) else state.timeline)
            }
            // Once closing starts, a prepared identity may already be durable; keep its only source for recovery.
            if (!closed || attempt.conversationId == null) coordinator.discard(id)
            persistCheckpoint()
        }
        try {
            val draft = coordinator.prepare(selection)
            draftId = draft.id.value
            val verified = coordinator.observe(draftId).first { it.state in setOf(
                AttachmentState.VERIFIED,AttachmentState.RETRYABLE_FAILURE,AttachmentState.TERMINAL_FAILURE,
                AttachmentState.OUTCOME_UNKNOWN,AttachmentState.CANCELLED,
            ) }
            if (verified.state != AttachmentState.VERIFIED) error(verified.errorMessage ?: "VOICE_UPLOAD_FAILED")
            if (!ready()) return false
            val currentDraft = coordinator.restoredDrafts().firstOrNull { it.id == draft.id }
                ?: draft.copy(state=AttachmentState.VERIFIED)
            update { it.copy(attachments=it.attachments + currentDraft.copy(state=AttachmentState.VERIFIED)) }
            val submission = DraftSubmission("",listOf(draftId),-1L,expectedThreadId,isolatedThreadEpoch=epoch,voiceAttempt=attempt)
            voiceClientId = submission.clientMessageId
            beginLegacyTurn(expectedThreadId)
            generationFactRevision++
            pendingSubmission = submission
            attachmentTargetRevision++
            beginLocalSubmission(submission.clientMessageId, submission.conversationId)
            submitted = true
            sendJob = submitWhenAttachmentsVerified()
            sendJob?.join()
            val target = attempt.conversationId ?: expectedThreadId ?: activeThreadId
            return target?.let {
                val atom = atomsFor(it)[submission.clientMessageId]
                attempt.requestStarted && atom != null && atom.submissionState in setOf(
                    LocalSubmissionState.PREPARED,
                    LocalSubmissionState.ACCEPTED,
                )
            } ?: false
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                sendJob?.cancelAndJoin()
                val target = attempt.conversationId ?: expectedThreadId ?: activeThreadId
                val atom = target?.let { thread -> voiceClientId?.let { atomsFor(thread)[it] } }
                // An uncertain POST still needs its original for an explicit recovery.
                // Only an archived original (or a request never sent) permits deleting staging.
                if (submitted && attempt.requestStarted) draftId?.let { id ->
                    val archived = target?.let { thread -> coordinator.remoteAttachmentId(id)?.let { remote ->
                        historicalAttachmentKey(thread,remote) in preSubmittedMedia
                    } } == true
                    if (atom == null || atom.submissionState == LocalSubmissionState.ACCEPTED || archived) coordinator.discard(id)
                }
                if (threadEpoch == epoch) update { state ->
                    val pending = state.pendingBatch.filterNot { it.key == "local_$voiceClientId" }
                    state.copy(attachments=state.attachments.filterNot { it.id.value==draftId },
                        composer=ComposerState.EDITING,pendingBatch=pending,
                        timeline=if (state.timeline is Loadable.Ready) Loadable.Ready(renderTimeline(pending)) else state.timeline,
                        generation=if (atom?.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN) GenerationState.OUTCOME_UNKNOWN
                            else if (atom == null) previousGeneration else state.generation,
                        notice=if (atom?.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN) "VOICE_SEND_OUTCOME_UNKNOWN" else "VOICE_SEND_CANCELLED")
                }
                else update { state -> state.copy(attachments=state.attachments.filterNot { it.id.value==draftId }) }
            }
            throw cancelled
        } catch (failure: Exception) {
            if (activeThreadId == expectedThreadId && threadEpoch == epoch)
                update { it.copy(notice="VOICE_SEND_FAILED:${errorCodeOf(failure)}") }
            return false
        } finally {
            if (!submitted) draftId?.let { id -> withContext(NonCancellable) { coordinator.discard(id) } }
            else if (!attempt.requestStarted) withContext(NonCancellable) { cleanUnsentVoice() }
            else {
                // The voice message owns its recovery source; the shared composer owns only its original draft.
                // Failed/unknown send atoms keep the source for an explicit retry, never a later text send.
                val ownsFailure = failedSubmission?.clientMessageId == voiceClientId
                update { state -> state.copy(
                    attachments=state.attachments.filterNot { it.id.value == draftId },
                    composer=if (threadEpoch == epoch && ownsFailure && state.composer == ComposerState.FAILED) ComposerState.EDITING else state.composer,
                ) }
                persistCheckpoint()
            }
        }
    }

    private fun observeAttachment(coordinator: com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator,draftId: String) {
        attachmentJobs[draftId]?.cancel()
        attachmentJobs[draftId] = workScope.launch {
            coordinator.observe(draftId).collect { draftState ->
                fun updated(draft: AttachmentDraft) = draft.withUploadState(draftState)
                val changedPlaceholder = updateWaitingAttachment(draftId, ::updated)
                localSendRecovery.updateAttachment(draftId, ::updated)
                // 非活动会话的输入草稿也持有快照，不能在回切时恢复旧上传状态。
                composerDrafts.entries.forEach { entry ->
                    val saved = entry.value
                    if (saved.attachments.any { it.id.value == draftId }) {
                        entry.setValue(saved.copy(attachments = saved.attachments.map {
                            if (it.id.value == draftId) updated(it) else it
                        }))
                    }
                }
                update { state ->
                    val next = state.copy(attachments = state.attachments.map { current ->
                        if (current.id.value == draftId) updated(current) else current
                    })
                    changedPlaceholder?.let { next.withWaitingAttachmentRow(it) { pending, deliveries -> renderTimeline(pending, deliveries) } }
                        ?: next
                }
                submitWhenAttachmentsVerified()
            }
        }
    }

    private fun updateWaitingAttachment(draftId: String, transform: (AttachmentDraft) -> AttachmentDraft): FrozenAttachmentSubmission? {
        val (clientId, frozen) = waitingAttachmentSubmissions.entries.firstOrNull { draftId in it.value.attachments } ?: return null
        val draft = transform(frozen.attachments.getValue(draftId))
        val changed = frozen.copy(attachments = frozen.attachments + (draftId to draft))
        waitingAttachmentSubmissions[clientId] = changed
        return changed.takeIf { it.submission.conversationId == activeThreadId && it.visibleEntry != frozen.visibleEntry }
    }

    /**
     * Removes an attachment draft and cancels its upload job.
     */
    fun removeAttachment(draftId: String) {
        if (_state.value.composerAttachments.none { it.id.value == draftId }) return
        val failedUpload = waitingAttachmentSubmissions.values.firstOrNull { draftId in it.submission.attachmentIds }
        if (failedUpload != null) cancelPendingSubmission(failedUpload.submission) else cancelUnfrozenSubmission()
        draftRevision++
        attachmentJobs.remove(draftId)?.cancel()
        attachmentPreviews.remove(draftId)
        attachmentCoordinator?.let { coordinator ->
            workScope.launch {
                try {
                    coordinator.discard(draftId)
                } catch (cause: CancellationException) {
                    throw cause
                } catch (cause: Exception) {
                    update { it.copy(notice = "ATTACHMENT_CLEANUP_FAILED:${errorCodeOf(cause)}") }
                }
            }
        }
        update { state ->
            state.copy(attachments = state.attachments.filterNot { it.id.value == draftId })
        }
    }

    /** 受理后先归档本地原件，成功才释放上传暂存；归档失败不重复发送已受理消息。 */
    private suspend fun releaseSubmittedAttachment(threadId: String,draftId: String) {
        val initialKey=attachmentCoordinator?.remoteAttachmentId(draftId)?.let { historicalAttachmentKey(threadId,it) }
        initialKey?.let { key ->
            atomsFor(threadId).values.firstOrNull { atom -> atom.parts.any { part ->
                part is com.openandroidintelligence.conversation.model.MessagePart.Attachment && part.draftId.value==key.attachmentId
            } }?.messageId?.let { mediaOwners[key]=it }
        }
        val initialEpoch=initialKey?.let { mediaEpochs[it] ?: 0L }
        val currentJob=currentCoroutineContext()[Job]
        localArchiveJobs[draftId]?.takeIf { it.isActive && it !== currentJob }?.let {
            it.join()
            if (attachmentCoordinator?.remoteAttachmentId(draftId) == null) return
        }
        if (initialKey != null && !mediaTaskCurrent(initialKey,initialEpoch!!)) return
        currentJob?.let { localArchiveJobs[draftId]=it }
        attachmentJobs.remove(draftId)?.cancel()
        update { state -> state.copy(attachments = state.attachments.filterNot { it.id.value == draftId }) }
        attachmentCoordinator?.let coordinatorBlock@ { coordinator ->
            val remoteId = coordinator.remoteAttachmentId(draftId)
            val archiveKey=remoteId?.let { historicalAttachmentKey(threadId,it) }
            try {
                if (archiveKey != null && archiveKey in deletedMedia) {
                    coordinator.releaseAfterSubmit(draftId)
                    return@coordinatorBlock
                }
                if (media != null) {
                    if (archiveKey == null || archiveKey !in preSubmittedMedia) coordinator.archiveSubmitted(threadId,draftId,media)
                    archiveKey?.let archiveBlock@ { key ->
                        if (initialEpoch == null || !mediaTaskCurrent(key,initialEpoch)) return@archiveBlock
                        mediaPresentation[key] = (mediaPresentation[key] ?: MediaPresentation()).copy(
                            localState=com.openandroidintelligence.conversation.model.AttachmentLocalState.SAVED,localError=null)
                    }
                }
                if (initialKey != null && !mediaTaskCurrent(initialKey,initialEpoch!!)) return@coordinatorBlock
                coordinator.releaseAfterSubmit(draftId)
                attachmentPreviews.remove(draftId)
            } catch (cause: CancellationException) { throw cause }
            catch (cause: Exception) {
                if (closed || (initialKey != null && !mediaTaskCurrent(initialKey,initialEpoch!!))) return@coordinatorBlock
                archiveKey?.let { key ->
                    mediaPresentation[key]=(mediaPresentation[key] ?: MediaPresentation()).copy(
                        localState=com.openandroidintelligence.conversation.model.AttachmentLocalState.FAILED,localError=errorCodeOf(cause)) }
                reportOtherPersistenceFailure(PersistenceFailurePhase.ATTACHMENT_ARCHIVE, cause)
                update { it.copy(notice = "LOCAL_SAVE_FAILED:${errorCodeOf(cause)}") }
            }
        }
        repaintMedia(threadId)
    }

    /** 用户已确认发送的原件先持久归档；任何失败都发生在消息请求之前。 */
    private suspend fun archiveBeforeMessageSubmit(threadId:String,draftIds:List<String>) {
        if (draftIds.isEmpty() || media == null) return
        val coordinator=attachmentCoordinator ?: throw LocalArchiveFailure(IllegalStateException("ATTACHMENT_ARCHIVE_UNAVAILABLE"))
        try { draftIds.forEach { draftId ->
            coordinator.archiveSubmitted(threadId,draftId,media)
            currentCoroutineContext().ensureActive()
            coordinator.remoteAttachmentId(draftId)?.let { id -> preSubmittedMedia.add(historicalAttachmentKey(threadId,id)) }
        } }
        catch (cancelled:CancellationException) { throw cancelled }
        catch (failure:Exception) { throw LocalArchiveFailure(failure) }
    }

    private suspend fun ensureArchivedMessageParts(threadId:String,attachmentIds:List<String>) {
        val port=media ?: return
        attachmentIds.forEach { id ->
            if (port.localMetadata(threadId,id) == null) {
                val local=attachmentCoordinator?.restoredDrafts()?.firstOrNull { attachmentCoordinator.remoteAttachmentId(it.id.value)==id }
                    ?: throw LocalArchiveFailure(IllegalStateException("LOCAL_MEDIA_SOURCE_UNAVAILABLE"))
                archiveBeforeMessageSubmit(threadId,listOf(local.id.value))
            }
        }
    }

    private data class RetriedAttachmentRefs(val remoteIds:List<String>,val localDraftIds:List<String>)

    /** 只在确认原消息未受理后执行手动重试，保留文件来源和客户端消息身份。 */
    private suspend fun retrySubmittedAttachments(threadId:String,atom:LocalSendAtom):RetriedAttachmentRefs {
        val oldParts=atom.parts.filterIsInstance<com.openandroidintelligence.conversation.model.MessagePart.Attachment>()
        val port=media ?: return RetriedAttachmentRefs(oldParts.map { it.draftId.value },emptyList())
        if (oldParts.isEmpty()) return RetriedAttachmentRefs(emptyList(),emptyList())
        val coordinator=attachmentCoordinator ?: throw LocalArchiveFailure(IllegalStateException("ATTACHMENT_RECOVERY_UNAVAILABLE"))
        val frozenIds=failedSubmission?.takeIf { it.clientMessageId==atom.clientMessageId.value }?.attachmentIds.orEmpty()
        val (localIds, replacements) = coordinator.recoverSubmittedParts(threadId, oldParts, frozenIds, port).unzip()
        archiveBeforeMessageSubmit(threadId,localIds)
        var next=0
        val parts=atom.parts.map { part -> if (part is com.openandroidintelligence.conversation.model.MessagePart.Attachment) replacements[next++] else part }
        changeSendAtom(threadId,atom.clientMessageId.value) { old ->
            if (old?.isDeleted == true || old?.submissionState==LocalSubmissionState.ACCEPTED) old else old?.copy(parts=parts,submissionErrorCode=null)
        }
        flushPendingPersistence()
        return RetriedAttachmentRefs(replacements.map { it.draftId.value },localIds)
    }

    /** 重试输入栏中的失败附件。 */
    fun retryAttachment(draftId: String) {
        val coordinator = attachmentCoordinator ?: return
        if (closed || !_state.value.isOnline) return
        val target = activeThreadId
        val expectedClientId = attachmentRetryClientId(target, draftId)
        workScope.launch {
            var clientId = expectedClientId
            try {
                val atom = attachmentRetryAtom(target, expectedClientId, draftId, coordinator)
                if (atom != null) clientId = atom.clientMessageId.value
                if (reconcileAttachmentRetry(atom, draftId)) return@launch
                coordinator.retryAttachmentSource(target, draftId, media, atom)
            } catch (cancelled:CancellationException) { throw cancelled }
            catch (failure:Exception) {
                publishAttachmentRetryFailure(clientId, target, failure)
            }
        }
    }

    private fun attachmentRetryClientId(thread: String?, draftId: String): String? =
        listOfNotNull(failedSubmission, pendingSubmission).firstOrNull {
            it.conversationId == thread && draftId in it.attachmentIds
        }?.clientMessageId

    private suspend fun attachmentRetryAtom(
        thread: String?, clientId: String?, draftId: String,
        coordinator: com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator,
    ): LocalSendAtom? {
        if (thread == null) return null
        hydrateSendAtoms(thread)
        if (clientId != null) return atomsFor(thread)[clientId]
        // COMMIT_UNKNOWN 时协调器尚无可提交引用，从原会话的归档查回持久消息身份。
        val reference = coordinator.remoteAttachmentId(draftId)
            ?: media?.submittedMetadata(thread, draftId)?.attachmentId ?: return null
        return recoverableOrdinaryAtoms(thread).matchUnsentAttachment(reference)
    }

    private suspend fun publishAttachmentRetryFailure(clientId: String?, thread: String?, failure: Exception) {
        val notice = "ATTACHMENT_RECOVERY_FAILED:${errorCodeOf(failure)}"
        if (clientId != null && thread != null && thread !in deletedThreads) {
            changeSendAtom(thread, clientId) { old ->
                old?.takeIf { it.canRecordAttachmentRecoveryError() }?.copy(submissionErrorCode = notice)
            }
        }
        if (activeThreadId != thread) return
        update { state -> state.copy(notice = notice,
            timeline = if (clientId != null && thread != null) Loadable.Ready(renderTimeline(state.pendingBatch)) else state.timeline) }
    }

    private suspend fun reconcileAttachmentRetry(atom: LocalSendAtom?, draftId: String): Boolean {
        if (atom == null || isConfirmedNotDelivered(atom)) return false
        val thread = atom.conversationId.value
        val query = repository as? com.openandroidintelligence.conversation.ports.MessageOutcomeQuery
            ?: error("MESSAGE_QUERY_UNAVAILABLE")
        val known = query.queryMessage(thread, atom.clientMessageId) ?: return false
        if (!known.isDeleted) {
            acceptSendAtom(thread, atom.clientMessageId.value, known.id)
            releaseSubmittedAttachment(thread, draftId)
        }
        if (activeThreadId == thread) reloadTimeline(thread)
        return true
    }

    /** 附件和斜杠命令单独发送，普通文本可合并，但保留每条消息的身份。 */
    fun sendDraft() = sendDraft(MessageDeliveryMode.NORMAL)
    fun sendDraft(delivery: MessageDeliveryMode) { enqueueDraft(delivery) }

    /** 返回已经进入本地时间线的消息身份，供助手确认这一次发送。 */
    fun enqueueDraft(delivery: com.openandroidintelligence.conversation.ports.MessageDeliveryMode =
        com.openandroidintelligence.conversation.ports.MessageDeliveryMode.NORMAL): String? {
        val clickedAt = System.nanoTime()
        if (!allowSending) { update { it.copy(notice="OFFLINE_MIRROR:重新连接后可发送，草稿已保留") }; return null }
        val recoveryTarget = localRecoveryTargetForClick(delivery)
        if (!remoteSendSupported || (!remoteConversationOnline && recoveryTarget == null)) {
            update { it.copy(notice="AGENT_OFFLINE") }
            return null
        }
        val current = _state.value
        if (!current.historyHydrated) {
            update { it.copy(notice="LOCAL_HISTORY_LOADING:正在恢复本地会话，草稿已保留") }
            return null
        }
        if (!current.canSend) return null
        if (creationBlocksActiveThread()) {
            // A send during the wait would land in the thread being left —
            // exactly the mismatch this flow exists to prevent.
            update { it.copy(notice = "CONVERSATION_CREATING:SEND_BLOCKED") }
            return null
        }
        val draftAttachments = current.editableAttachments
        val effectiveDelivery = delivery.forGeneration(current.generation)
        val selection = selectDraftSubmission(current.draft, draftAttachments, effectiveDelivery)
        if (recoveryTarget != null && !isNewRecoveryDraft(selection)) return null
        val frozen = selection.copy(recoveryTarget = recoveryTarget)
        acceptDraft(frozen, current.generation, draftAttachments, clickedAt)
        return frozen.clientMessageId
    }

    private fun localRecoveryTargetForClick(delivery: MessageDeliveryMode): RecoverySendTarget? {
        if (remoteConversationOnline || activeThreadId == null || delivery != MessageDeliveryMode.NORMAL) return null
        if (!localSendRecovery.isActive) endLocalSendRecovery()
        if (!isAssistantHandoffReady()) return null
        return localSendRecovery.capture(scopeFactory(), threadEpoch)
    }

    private fun acceptDraft(submission: DraftSubmission, generation: GenerationState, drafts: List<AttachmentDraft>, clickedAt: Long) {
        attachmentTargetRevision++
        val recoveryTarget = submission.recoveryTarget
        if (recoveryTarget != null) localSendRecovery.keep(recoveryTarget.scope, submission, drafts)
        else if (submission.delivery == MessageDeliveryMode.NORMAL) {
            activeThreadId?.let { localTurnClientsByThread[it] = setOf(submission.clientMessageId) }
        }
        GatewayLog.protocolEvidence("send.clicked", mapOf("clientMessageId" to submission.clientMessageId,
            "conversationId" to submission.conversationId, "clickedAtNs" to clickedAt))
        publishFrozenDraft(submission, generation, drafts)
        if (recoveryTarget == null) submitWhenAttachmentsVerified()
    }

    private fun selectDraftSubmission(
        text: String, attachments: List<AttachmentDraft>, delivery: MessageDeliveryMode,
    ): DraftSubmission {
        val ids = attachments.map { it.id.value }
        val previous = failedSubmission?.takeIf {
            it.text == text && it.attachmentIds == ids && it.conversationId == activeThreadId
        }
        if (previous != null && canReuseFailedDraft(previous, delivery)) return previous.copy(revision = draftRevision, delivery = delivery)
        val recovered = activeThreadId?.let(::recoverableOrdinaryAtoms).orEmpty()
            .matchFailedAttachmentDraft(delivery, text, ids, attachmentCoordinator)
        return if (recovered != null) {
            DraftSubmission(text, ids, draftRevision, activeThreadId, recovered.clientMessageId.value, delivery = delivery)
        } else DraftSubmission(text, ids, draftRevision, activeThreadId, delivery = delivery)
    }

    private fun isNewRecoveryDraft(submission: DraftSubmission): Boolean =
        failedSubmission?.clientMessageId != submission.clientMessageId &&
            submission.conversationId?.let { atomsFor(it)[submission.clientMessageId] } == null

    private fun canReuseFailedDraft(submission: DraftSubmission, mode: MessageDeliveryMode): Boolean =
        submission.canRetryWith(mode, draftRevision, submission.conversationId?.let { atomsFor(it)[submission.clientMessageId] })

    private fun refreshLocalSendRecovery(online: Boolean) {
        if (!localSendRecovery.isActive || !remoteSendSupported || (online && localSendRecovery.clientId == null)) {
            endLocalSendRecovery()
            if (!remoteSendSupported) cancelLocalRecoveryDraft(restoreComposer = false)
            return
        }
        localSendRecoveryExpiry?.cancel()
        localSendRecoveryExpiry = workScope.launch {
            delay(localSendRecovery.remainingMillis)
            if (!localSendRecovery.isActive) endLocalSendRecovery()
        }
        if (online) submitWhenAttachmentsVerified()
    }

    private fun endLocalSendRecovery() {
        localSendRecoveryExpiry?.cancel()
        localSendRecoveryExpiry = null
        localSendRecovery.closeWindow()
        if (pendingSubmission?.recoveryTarget?.deadline != null) cancelLocalRecoveryDraft()
        if (_state.value.localSendRecoveryActive) update { it }
    }

    private fun cancelLocalRecoveryDraft(restoreComposer: Boolean = true) {
        val id = localSendRecovery.clientId ?: return
        localSendRecovery.clientId = null
        val pending = pendingSubmission?.takeIf { it.clientMessageId == id } ?: return
        pendingSubmission = null
        waitingAttachmentSubmissions.remove(id)
        activeWork.cancelPending(id)
        restoreUnsentRecoveryDraft(pending, restoreComposer)
    }

    private fun restoreUnsentRecoveryDraft(submission: DraftSubmission, restoreComposer: Boolean = true) {
        val id = submission.clientMessageId
        val draft = localSendRecovery.find(id) ?: return
        val state = _state.value
        val inOriginal = draft.scope == scopeFactory() && draft.saved.conversationId == activeThreadId
        val inComposer = restoreComposer && inOriginal && state.draft.isEmpty() && draftRevision == submission.revision
        localSendRecovery.markFailed(id)
        if (inComposer) {
            localSendRecovery.forget(id)
            failedSubmission = draft.saved.submission()
        }
        if (inOriginal) {
            val pending = state.pendingBatch.filterNot { it.clientMessageId?.value == id }
            update { it.withFailedRecoveryDraft(draft.saved, pending, inComposer, renderTimeline(pending)) }
        } else persistCheckpoint()
    }

    fun retryLocalRecoveryDraft(clientId: String) {
        val draft = localSendRecovery.find(clientId) ?: return
        if (!draft.failed || draft.scope != scopeFactory() || draft.saved.conversationId != activeThreadId ||
            !state.value.canRetryLocalRecovery || creationBlocksActiveThread()) return
        val attachments = draft.saved.attachments.associateBy { it.id.value }
        val target = RecoverySendTarget(draft.scope, threadEpoch, deadline = null)
        val submission = draft.saved.submission().copy(revision = -1L, recoveryTarget = target)
        localSendRecovery.markWaiting(clientId)
        pendingSubmission = submission
        beginLocalSubmission(clientId, submission.conversationId)
        if (attachments.isNotEmpty()) waitingAttachmentSubmissions[clientId] = FrozenAttachmentSubmission(submission, attachments)
        update { it.copy(attachments = it.attachments.withRestoredAttachments(attachments.values),
            composer = ComposerState.WAITING_ATTACHMENTS, notice = null) }
        attachmentCoordinator?.let { coordinator -> attachments.keys.forEach { observeAttachment(coordinator, it) } }
        submitWhenAttachmentsVerified()
    }

    private fun restoreLocalRecoveryDrafts(drafts: List<SavedLocalRecoveryDraft>) {
        val currentScope = scopeFactory()
        val existingAttachments = attachmentCoordinator?.restoredDrafts().orEmpty().associateBy { it.id }
        drafts.filter { draft ->
            draft.conversationId !in deletedThreads && atomsFor(draft.conversationId)[draft.clientMessageId].canRestoreLocalRecovery()
        }.forEach { draft ->
            localSendRecovery.restore(currentScope, draft.copy(attachments = draft.attachments.map { existingAttachments[it.id] ?: it }))
        }
    }

    private fun canReleaseRecoveryDraft(submission: DraftSubmission): Boolean {
        val target = submission.recoveryTarget ?: return true
        if (!localSendRecovery.validates(target, scopeFactory(), threadEpoch) || !remoteSendSupported) {
            cancelLocalRecoveryDraft()
            return false
        }
        return remoteConversationOnline
    }

    private fun releaseRecoveryDraft(submission: DraftSubmission): Long? {
        if (submission.recoveryTarget == null) return null
        localSendRecovery.clientId = null
        beginLegacyTurn(activeThreadId)
        generationFactRevision++
        return localSendRecovery.connectionRevision
    }

    private suspend fun submitVerifiedMessage(
        submission: DraftSubmission, threadId: String, message: OutgoingMessage, revision: Long?, isRetry: Boolean,
    ): com.openandroidintelligence.conversation.ports.MessageAcceptance {
        val target = submission.recoveryTarget
        if (target == null || revision == null) {
            if (isRetry) persistDispatchBoundary(threadId, listOf(message.clientMessageId))
            else submission.voiceAttempt?.requestStarted = true
            return submitMessageToRepository(threadId, message)
        }
        val window = RecoveryDispatch {
            if (!canDispatchRecoveryDraft(target, threadId, revision)) 0L
            else target.deadline?.minus(localSendRecoveryClock()) ?: Long.MAX_VALUE
        }
        check(window.remainingMillis() > 0) { "REMOTE_SUBMISSION_NOT_SENT" }
        persistDispatchBoundary(threadId, listOf(message.clientMessageId))
        check(window.remainingMillis() > 0) { "REMOTE_SUBMISSION_NOT_SENT" }
        return withContext(window) { submitMessageToRepository(threadId, message) }
            .also { localSendRecovery.forget(submission.clientMessageId) }
    }

    private fun canDispatchRecoveryDraft(target: RecoverySendTarget, threadId: String, revision: Long): Boolean =
        !closed && !retiring && remoteConversationOnline && remoteSendSupported && activeThreadId == threadId &&
            !state.value.activeThreadArchived && localSendRecovery.connectionRevision == revision &&
            localSendRecovery.validates(target, scopeFactory(), threadEpoch)

    private fun publishFrozenDraft(
        frozen: DraftSubmission, generation: GenerationState, draftAttachments: List<AttachmentDraft>,
    ) {
        val timestamp = activeThreadId?.let { atomsFor(it)[frozen.clientMessageId]?.timestamp } ?: System.currentTimeMillis()
        val localEntry = frozen.timelineEntry(timestamp, draftAttachments, attachmentPreviews)
        val pending = frozen.copy(optimisticEntry = localEntry, generationBeforeSubmit = generation,
            expectedGenerationId = (repository as? GenerationTracker)?.generationId?.value
                .takeIf { frozen.delivery == MessageDeliveryMode.STEER })
        pendingSubmission = pending
        val waiting = draftAttachments.takeIf { it.isNotEmpty() }?.let {
            FrozenAttachmentSubmission(pending, it.associateBy { draft -> draft.id.value })
        }
        if (waiting != null) waitingAttachmentSubmissions[frozen.clientMessageId] = waiting
        recoveredAttachmentSubmissions.remove(frozen.conversationId)
        beginLocalSubmission(frozen.clientMessageId, frozen.conversationId)
        if (frozen.recoveryTarget == null) {
            beginLegacyTurn(activeThreadId)
            generationFactRevision++
        }
        update { it.withFrozenDraft(if (waiting == null) localEntry else waiting.visibleEntry, frozen.recoveryTarget != null) }
        GatewayLog.protocolEvidence("T0.local_bubble", mapOf("clientMessageId" to frozen.clientMessageId,
            "conversationId" to frozen.conversationId))
    }

    private suspend fun submitMessageToRepository(
        threadId: String,
        message: OutgoingMessage,
    ): com.openandroidintelligence.conversation.ports.MessageAcceptance {
        if (message.delivery == MessageDeliveryMode.STEER) return repository.steerMessage(threadId, message)
        if (message.delivery == MessageDeliveryMode.NORMAL) {
            localTurnClientsByThread[threadId] = setOf(message.clientMessageId.value)
        }
        return repository.submitMessage(threadId, message)
    }

    private suspend fun applyQueueAdmissionReceipt(queued: PendingDelivery): Boolean {
        val target = queued.conversationId.value
        val clientId = queued.clientMessageId.value
        var recorded = false
        changeSendAtom(target, clientId) { it.withQueueAdmission().also { updated -> recorded = updated != null } }
        val atom = atomsFor(target)[clientId]
        val admitted = recorded && atom?.submissionState == LocalSubmissionState.QUEUED && atom.canApplyQueueAdmission()
        if (activeThreadId == target) update { state ->
            state.withQueueReceipt(queued, admitted, atom, ownsComposer = failedSubmission?.clientMessageId == clientId) { pending, deliveries ->
                renderTimeline(pending, deliveries)
            }
        }
        return admitted
    }

    /** A click freezes the draft; upload progress can release that same submission only once. */
    private fun submitWhenAttachmentsVerified(): Job? {
        var launched: Job? = null
        val pending = pendingSubmission
        val pendingIsWaiting = pending?.clientMessageId in waitingAttachmentSubmissions
        waitingAttachmentSubmissions.values.toList().forEach { frozen ->
            submitReadyDraft(frozen.submission, frozen.attachments)?.let { launched = it }
        }
        if (pending != null && !pendingIsWaiting &&
            (pending.attachmentIds.isEmpty() || pending.voiceAttempt != null))
            submitReadyDraft(pending, _state.value.attachments.associateBy { it.id.value })?.let { launched = it }
        return launched
    }

    private fun submitReadyDraft(submission: DraftSubmission, drafts: Map<String, AttachmentDraft>): Job? =
        if (canReleaseRecoveryDraft(submission)) submitVerifiedSubmission(submission, drafts) else null

    private fun submitVerifiedSubmission(submission: DraftSubmission,
        drafts: Map<String, com.openandroidintelligence.conversation.model.AttachmentDraft>): Job? {
        if (submission.attachmentIds.any { drafts[it]?.state != AttachmentState.VERIFIED }) return null
        var remoteIds = submission.attachmentIds.map { id ->
            attachmentCoordinator?.remoteAttachmentId(id) ?: run {
                cancelPendingSubmission(submission)
                update { it.copy(composer = ComposerState.FAILED, notice = "ATTACHMENT_NOT_VERIFIED:请重新选择附件") }
                return null
            }
        }
        if (submission.attachmentIds.isNotEmpty() && submission.voiceAttempt == null && submission.optimisticEntry != null)
            rememberVerifiedAttachmentSubmission(submission)
        val recoveryRevision = releaseRecoveryDraft(submission)
        waitingAttachmentSubmissions.remove(submission.clientMessageId)
        if (activeThreadId == submission.conversationId) failedSubmission = submission
        if (pendingSubmission?.clientMessageId == submission.clientMessageId) pendingSubmission = null
        beginVerifiedSubmission(submission)
        update { it.copy(
            composer = if (activeThreadId == submission.conversationId) ComposerState.SUBMITTING else it.composer,
            inFlightAttachmentIds = it.inFlightAttachmentIds + submission.attachmentIds,
        ) }
        return workScope.launch {
            var localEntryKey: String? = submission.optimisticEntry?.key
            var sendTarget: String? = submission.conversationId
            // Whether this send emptied the composer: only then may a failure
            // hand the text back. The draft revision cannot answer that,
            // because releasing the attachment drafts below advances it too.
            var draftWasCleared = submission.optimisticEntry != null
            try {
                if (submission.isolatedThreadEpoch != null &&
                    (threadEpoch != submission.isolatedThreadEpoch || activeThreadId != submission.conversationId)) return@launch
                val target = submission.conversationId ?: if (activeThreadId == null) {
                    bootstrapConversationForFirstMessage(submission.optimisticEntry).await().getOrThrow()
                } else {
                    // 空白页的已确认输入拥有独立创建意图，不能借用后来选择的会话。
                    createGatewayConversation().id.value.also { refreshThreads() }
                }
                sendTarget = target
                bindVerifiedSubmission(target, submission)
                if (recoveredAttachmentSubmissions.values.any { it.clientMessageId == submission.clientMessageId }) {
                    recoveredAttachmentSubmissions.entries.removeAll { it.value.clientMessageId == submission.clientMessageId }
                    recoveredAttachmentSubmissions[target] = submission.copy(conversationId=target)
                }
                submission.voiceAttempt?.conversationId = target
                hydrateSendAtoms(target)
                if (atomsFor(target)[submission.clientMessageId]?.isDeleted == true) {
                    failedSubmission=null
                    update { it.copy(composer=ComposerState.EDITING,timeline=Loadable.Ready(renderTimeline(it.pendingBatch))) }
                    return@launch
                }
                if (activeThreadId == target) failedSubmission = submission.copy(conversationId = target)
                persistCheckpoint()
                val submittedAttachments = submissionDisplayAttachments(submission, drafts)
                submittedAttachments.zip(remoteIds).forEach { (attachment, remoteId) ->
                    rememberHistoricalAttachment(target, attachment.copy(draftId = remoteId), ClientMessageId(submission.clientMessageId))
                }
                val entry = submission.optimisticEntry ?: TimelineEntry(
                    key = "local_" + submission.clientMessageId, sender = "user",
                    text = submission.text.ifBlank { if (submittedAttachments.isNotEmpty()) "" else "[附件]" }, isUser = true,
                    timestamp = System.currentTimeMillis(), pendingAcceptance = true,
                    batchGroupId = null,
                    attachments = submittedAttachments,
                    clientMessageId = ClientMessageId(submission.clientMessageId),
                    localPlaceholder = true,
                )
                var message = OutgoingMessage(
                    ClientMessageId(entry.key.removePrefix("local_")),
                    submission.text,
                    remoteIds,
                    delivery = submission.delivery,
                )
                val previousAtom = atomsFor(target)[message.clientMessageId.value]
                localEntryKey = entry.key
                changeSendAtom(target, message.clientMessageId.value) { previous -> previous ?: LocalSendAtom(
                    conversationId = ConversationId(target), clientMessageId = message.clientMessageId,
                    parts = buildList {
                        if (message.text.isNotEmpty()) add(com.openandroidintelligence.conversation.model.MessagePart.Text(message.text))
                        submittedAttachments.zip(remoteIds).forEach { (att, id) -> add(verifiedAttachmentPart(id,att.filename,att.mediaType,drafts[att.draftId])) }
                    }, timestamp = entry.timestamp, delivery = submission.delivery,
                    bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
                ) }
                flushPendingPersistence()
                recoveredAttachmentSubmissions.entries.removeAll { it.value.clientMessageId == submission.clientMessageId }
                persistCheckpoint()
                archiveBeforeMessageSubmit(target,submission.attachmentIds)
                if (submission.delivery == com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER &&
                    submission.expectedGenerationId != null && submission.expectedGenerationId !=
                    (repository as? com.openandroidintelligence.conversation.ports.GenerationTracker)?.generationId?.value)
                    error("STEERING_GENERATION_CHANGED")
                if (submission.isolatedThreadEpoch != null &&
                    (threadEpoch != submission.isolatedThreadEpoch || activeThreadId != target)) return@launch
                // 发送事实已经持久保存，再清空仍属于本次提交的草稿。
                if (activeThreadId == target && draftRevision == submission.revision) {
                    update { it.copy(draft = "") }
                    draftWasCleared = true
                }
                if (activeThreadId == target) update { state -> state.copy(
                    composer = if (remoteIds.isEmpty()) ComposerState.EDITING else ComposerState.SUBMITTING,
                    timeline = appendLocal(state.timeline, entry),
                    // 重试复用同一个 clientMessageId：先移除同 key 的旧占位行，避免重复渲染。
                    pendingBatch = state.pendingBatch.filterNot { it.key == entry.key } + entry,
                    generation = if (submission.keepsGenerationWhilePreparing(state.generation)) state.generation else GenerationState.QUEUED,
                ) }

                if (eventJob?.isActive != true) {
                    observeThreadEvents()
                }

                val currentTitle = _state.value.activeThreadTitle
                val needsAutoTitle = canSuggestTitleForSubmission(submission, target) &&
                    ConversationTitleResolver.isPlaceholderTitle(currentTitle) &&
                    !userRenamedThreads.contains(target)
                if (needsAutoTitle) {
                    val autoTitle = com.openandroidintelligence.conversation.title.ConversationTitlePolicy.generateTitle(
                        firstMessage = message,
                        attachmentNames = submittedAttachments.map { it.filename },
                    )
                    if (autoTitle.isNotBlank() && !ConversationTitleResolver.isPlaceholderTitle(autoTitle) && !userRenamedThreads.contains(target)) {
                        update { it.copy(activeThreadTitle = autoTitle) }
                        workScope.launch {
                            val saved = runCatching { repository.updateTitle(target, autoTitle) }.getOrDefault(false)
                            if (saved) {
                                refreshThreads()
                            } else if (activeThreadId == target &&
                                _state.value.activeThreadTitle == autoTitle &&
                                !userRenamedThreads.contains(target)
                            ) {
                                // The Gateway never stored this title, so the phone
                                // must not keep displaying it as if it had.
                                update { it.copy(activeThreadTitle = currentTitle) }
                            }
                        }
                    }
                }
                if (supportsMessageBatches && batcher.merges && submission.delivery == MessageDeliveryMode.NORMAL &&
                    !submission.text.trimStart().startsWith("/") && canBatchVerifiedSubmission(submission, remoteIds)
                ) {
                    collectingUnits[message.clientMessageId.value]=target to message
                    persistCheckpoint()
                    batcher.offer(scopeFactory(), target, message)
                } else {
                    flushPendingPersistence()
                    val acceptance = when {
                        previousAtom?.submissionState == LocalSubmissionState.ACCEPTED ->
                            com.openandroidintelligence.conversation.ports.MessageAcceptance(
                                requireNotNull(previousAtom.messageId), message.clientMessageId.value,
                            )
                        previousAtom != null -> {
                            // 只有已确认未送达的请求才可跳过查询，丢失回执仍需按原身份对账。
                            val known = if (isConfirmedNotDelivered(previousAtom)) null else {
                                val query = repository as? com.openandroidintelligence.conversation.ports.MessageOutcomeQuery
                                    ?: throw java.io.IOException("MESSAGE_QUERY_UNAVAILABLE")
                                try {
                                    query.queryMessage(target, message.clientMessageId)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (cause: Exception) {
                                    throw java.io.IOException("MESSAGE_QUERY_FAILED:${errorCodeOf(cause)}", cause)
                                }
                            }
                            hydrateSendAtoms(target,refresh=true)
                            if (known?.isDeleted == true) changeSendAtom(target,message.clientMessageId.value) { old ->
                                // 重试路径同样只认删除事实：远端 id 与本地已绑定身份不一致时
                                // 改写身份会把同一行拆成两条。
                                old?.identified(known.id)?.copy(parts=emptyList(),snapshotDeleted=true)
                            }
                            if (atomsFor(target)[message.clientMessageId.value]?.isDeleted == true) {
                                reconcileDeletedRecoveryUnits(target)
                                if (activeThreadId == target) update { it.copy(composer=ComposerState.EDITING,
                                    timeline=Loadable.Ready(renderTimeline(it.pendingBatch))) }
                                return@launch
                            }
                            val acceptedBeforeRetry=atomsFor(target)[message.clientMessageId.value]
                                ?.takeIf { it.submissionState==LocalSubmissionState.ACCEPTED }?.messageId
                            if (known == null && acceptedBeforeRetry == null) {
                                // 旧 VERIFIED 仅属于上次上传；等待本次恢复完成后才能使用新远端引用。
                                val retried=retrySubmittedAttachments(target,previousAtom)
                                remoteIds=retried.remoteIds
                                message=message.copy(attachmentIds=remoteIds)
                            }
                            val latest=atomsFor(target)[message.clientMessageId.value]
                            if (latest?.isDeleted == true) {
                                reconcileDeletedRecoveryUnits(target)
                                if (activeThreadId == target) update { it.copy(composer=ComposerState.EDITING,
                                    timeline=Loadable.Ready(renderTimeline(it.pendingBatch))) }
                                return@launch
                            }
                            val acceptedId=known?.id ?: latest?.takeIf { it.submissionState==LocalSubmissionState.ACCEPTED }?.messageId
                            if (acceptedId != null) {
                                com.openandroidintelligence.conversation.ports.MessageAcceptance(acceptedId, message.clientMessageId.value)
                            } else {
                                submitVerifiedMessage(submission, target, message, recoveryRevision, isRetry = true)
                            }
                        }
                        else -> {
                            if (submission.isolatedThreadEpoch != null &&
                                (threadEpoch != submission.isolatedThreadEpoch || activeThreadId != target)) return@launch
                            submitVerifiedMessage(submission, target, message, recoveryRevision, isRetry = false)
                        }
                    }
                    if (acceptance.delivery == com.openandroidintelligence.conversation.ports.MessageDeliveryMode.QUEUE) {
                        val admitted = applyQueueAdmissionReceipt(submission.queuedDelivery(target, remoteIds.size))
                        if (!acceptance.authoritative || !admitted) {
                            nativePendingSubmissions[submission.clientMessageId] = submission.provisionalAttachments(target, drafts)
                            settleNativePendingAttachments(target, submission.clientMessageId)
                            persistCheckpoint()
                            return@launch
                        }
                    } else if (acceptance.delivery ==
                        com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER
                    ) {
                        val statusToApply = if (acceptance.authoritative) com.openandroidintelligence.conversation.ports.AgentMessageStatus.COMPLETED
                            else com.openandroidintelligence.conversation.ports.AgentMessageStatus.DELIVERED
                        changeSendAtom(target, message.clientMessageId.value) { old ->
                            val updated = if (acceptance.authoritative) old?.identified(acceptance.messageId) else old
                            updated?.copy(
                                messageId = if (acceptance.authoritative) acceptance.messageId else old?.messageId,
                                delivery = com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER,
                                submissionState = LocalSubmissionState.ACCEPTED,
                                status = old?.status ?: statusToApply,
                                statusRevision = maxOf(old?.statusRevision ?: -1L, 0L),
                                submissionErrorCode = null,
                            )
                        }
                        acceptance.generationId?.let { gen ->
                            rememberMessageGeneration(target, acceptance.messageId, message.clientMessageId.value, gen)
                        }
                        activeWork.accepted(message.clientMessageId.value, target, acceptance.generationId)
                        if (acceptance.authoritative) {
                            activeWork.settledClient(target, message.clientMessageId.value)
                        } else {
                            nativePendingSubmissions[message.clientMessageId.value] = NativePendingSubmission(target, submission.attachmentIds)
                        }
                        if (activeThreadId == target) {
                            update { state ->
                                val remainingBatch = state.pendingBatch.filterNot { it.key == entry.key }
                                state.copy(
                                    composer = ComposerState.EDITING,
                                    timeline = Loadable.Ready(renderTimeline(remainingBatch)),
                                    pendingBatch = remainingBatch,
                                    notice = "STEERED:CURRENT_TURN",
                                )
                            }
                        }
                        persistCheckpoint()
                        return@launch
                    } else if (!acceptance.authoritative) {
                        nativePendingSubmissions[message.clientMessageId.value] = submission.provisionalAttachments(target, drafts)
                        // An SSE receipt may race the local initiation return.
                        if (atomsFor(target)[message.clientMessageId.value]?.submissionState == LocalSubmissionState.ACCEPTED) {
                            nativePendingSubmissions.remove(message.clientMessageId.value)
                            submission.attachmentIds.forEach { releaseSubmittedAttachment(target, it) }
                            if (failedSubmission?.clientMessageId == submission.clientMessageId) failedSubmission = null
                        }
                        updateProvisionalAcceptanceState(target, submission.clientMessageId) { it.copy(notice = null) }
                        persistCheckpoint()
                        return@launch
                    } else {
                        acceptSendAtom(target, message.clientMessageId.value, acceptance.messageId, generationId = acceptance.generationId)
                    if (activeThreadId == target) {
                        val statusReceipt = messageStatusesByClientId[message.clientMessageId.value]
                        if (atomsFor(target)[message.clientMessageId.value]?.isDeleted != true && !mirrored.containsKey(acceptance.messageId)) {
                            ingestMirroredMessage(
                                threadId = target,
                                rawMessage = TimelineMessage(
                                    id = acceptance.messageId, sender = "user",
                                    parts = buildList {
                                        if (message.text.isNotEmpty()) add(com.openandroidintelligence.conversation.model.MessagePart.Text(message.text))
                                        submittedAttachments.zip(remoteIds).forEach { (att, remoteId) ->
                                            add(verifiedAttachmentPart(remoteId,att.filename,att.mediaType,drafts[att.draftId]))
                                        }
                                    },
                                    timestamp = entry.timestamp,
                                    state = statusReceipt?.status?.wireValue ?: "queued",
                                    errorCode = statusReceipt?.errorCode?.wireValue,
                                    failure = statusReceipt?.failure,
                                    clientMessageId = message.clientMessageId,
                                    bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
                                ),
                                revisionOverride = 0L,
                                presentationOrigin = StreamPresentationOrigin.SNAPSHOT,
                                removeIfFiltered = false,
                            )
                        }
                        mirroredRevisions.putIfAbsent(acceptance.messageId, 0L)
                        statusReceipt?.let { receipt -> messageStatusRevisions.putIfAbsent(acceptance.messageId, receipt.revision) }
                        update { state ->
                            val remainingBatch = state.pendingBatch.filterNot { row -> row.key == entry.key }
                            state.copy(
                                composer = ComposerState.EDITING,
                                timeline = Loadable.Ready(renderTimeline(remainingBatch)),
                                pendingBatch = remainingBatch,
                                notice = null,
                                generation = generationAfterAcceptance(target, listOf(message.clientMessageId.value), state.generation),
                            )
                        }
                        if (_state.value.generation !in setOf(GenerationState.COMPLETED, GenerationState.CANCELLED, GenerationState.FAILED)) {
                            armReplyWatchdog(target, listOf(message.clientMessageId.value), acceptance.generationId)
                        }
                    }
                    }
                }
                // Released only now: an attachment draft that was dropped
                // before the Gateway accepted the message left a failed send
                // with nothing to retry from.
                localSendRecovery.forget(submission.clientMessageId)
                submission.attachmentIds.forEach { releaseSubmittedAttachment(target,it) }
                if (failedSubmission?.clientMessageId == submission.clientMessageId) failedSubmission = null
                persistCheckpoint()
            } catch (cancelled: CancellationException) {
                sendTarget?.let { persistCancelledSendOutcomes(it,listOf(submission.clientMessageId)) }
                throw cancelled
            } catch (cause: Exception) {
                if (activeThreadId == sendTarget) failedSubmission = submission.copy(conversationId = sendTarget ?: submission.conversationId)
                val failure = (cause as? ConversationFailureException)?.failure
                val code = errorCodeOf(cause)
                val unknown = canHaveUnknownOutcome(failure, code) && (cause is java.io.IOException ||
                    sendTarget?.let { atomsFor(it)[submission.clientMessageId]?.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN } == true)
                sendTarget?.let { target -> changeSendAtom(target, submission.clientMessageId) { old ->
                    old?.takeIf { it.submissionState != LocalSubmissionState.ACCEPTED }?.copy(
                        submissionState = if (unknown) LocalSubmissionState.OUTCOME_UNKNOWN else LocalSubmissionState.FAILED,
                        submissionErrorCode = code, failure = failure)
                } }
                if (restoreRecoveryBeforeDispatch(submission, unknown)) return@launch
                if (activeThreadId != sendTarget) { restoreInactiveFailedDraft(sendTarget, submission, drafts); return@launch }
                // 未知结果保留原消息；输入框和错误提示仅更新其所属会话。
                update { state ->
                    val remainingBatch = if (localEntryKey == null) {
                        state.pendingBatch
                    } else {
                        state.pendingBatch.filterNot { it.key == localEntryKey }
                    }
                    state.copy(
                        composer = ComposerState.FAILED,
                        attachments = state.attachments.withRestoredAttachments(failedDraftAttachments(sendTarget, submission, drafts)),
                        notice = if (failure == null) "${if (unknown) "SEND_OUTCOME_UNKNOWN" else "SEND_FAILED"}:$code" else null,
                        generation = generationAfterSubmissionFailure(state.generation, unknown),
                        // The timeline belongs to whichever thread is open now:
                        // a send that failed after a thread switch must not
                        // repaint the conversation the user moved to.
                        timeline = if (sendTarget != null && state.activeThreadId == sendTarget) {
                            Loadable.Ready(renderTimeline(remainingBatch))
                        } else {
                            state.timeline
                        },
                        pendingBatch = remainingBatch,
                        // The text returns to the composer while it is still
                        // untouched, so a retry sends it again instead of
                        // leaving the user with nothing to send.
                        draft = if (state.activeThreadId == sendTarget && draftWasCleared && state.draft.isEmpty() &&
                            draftRevision == submission.revision) {
                            submission.text
                        } else {
                            state.draft
                        },
                    )
                }
            } finally {
                if (submission.attachmentIds.isNotEmpty()) {
                    finishAttachmentSubmission(submission)
                }
                activeWork.finishSubmission(submission.clientMessageId, sendTarget?.let { atomsFor(it)[submission.clientMessageId] })
            }
        }
    }

    private fun submissionDisplayAttachments(submission: DraftSubmission, drafts: Map<String, AttachmentDraft>) =
        submission.attachmentIds.map { id ->
            val draft = drafts[id]
            com.openandroidintelligence.conversation.model.TimelineAttachment(
                draftId = id,
                filename = draft?.filename.orEmpty(),
                mediaType = draft?.mediaType.orEmpty(),
                previewBytes = attachmentPreviews[id],
            )
        }

    private fun restoreRecoveryBeforeDispatch(submission: DraftSubmission, unknown: Boolean): Boolean {
        if (submission.recoveryTarget == null) return false
        if (unknown) localSendRecovery.forget(submission.clientMessageId)
        if (localSendRecovery.find(submission.clientMessageId) == null) return false
        restoreUnsentRecoveryDraft(submission)
        return true
    }

    private fun canHaveUnknownOutcome(failure: ConversationFailure?, code: String): Boolean =
        failure == null && !isConfirmedUnsentCode(code)

    private fun canBatchVerifiedSubmission(submission: DraftSubmission, remoteIds: List<String>): Boolean =
        remoteIds.isEmpty() && submission.recoveryTarget == null

    private fun rememberVerifiedAttachmentSubmission(submission: DraftSubmission) {
        if (submission.recoveryTarget == null) recoveredAttachmentSubmissions[submission.conversationId] = submission
    }

    private fun canSuggestTitleForSubmission(submission: DraftSubmission, threadId: String): Boolean =
        activeThreadId == threadId && submission.recoveryTarget == null

    private fun beginVerifiedSubmission(submission: DraftSubmission) {
        if (submission.attachmentIds.isNotEmpty()) {
            inFlightAttachmentSubmissions[submission.clientMessageId] = submission.conversationId to submission.attachmentIds
        }
        activeWork.started(submission.clientMessageId)
    }

    private fun bindVerifiedSubmission(threadId: String, submission: DraftSubmission) {
        if (submission.attachmentIds.isNotEmpty()) {
            inFlightAttachmentSubmissions[submission.clientMessageId] = threadId to submission.attachmentIds
        }
        // 语音在落盘期间就能显示排队，先登记请求身份供旧轮回执校验。
        if (submission.voiceAttempt != null) localTurnClientsByThread[threadId] = setOf(submission.clientMessageId)
        rememberOpeningSubmission(threadId, submission.clientMessageId)
    }

    private fun finishAttachmentSubmission(submission: DraftSubmission) {
        val threadId = inFlightAttachmentSubmissions.remove(submission.clientMessageId)?.first
        if (threadId != null && submission.voiceAttempt?.requestStarted == false) {
            localTurnClientsByThread.remove(threadId, setOf(submission.clientMessageId))
        }
        update { state -> state.copy(inFlightAttachmentIds = state.inFlightAttachmentIds - submission.attachmentIds.toSet()) }
    }

    private fun restoreInactiveFailedDraft(threadId: String?, submission: DraftSubmission, drafts: Map<String, AttachmentDraft>) {
        val restored = failedDraftAttachments(threadId, submission, drafts)
        if (restored.isNotEmpty()) composerDrafts[threadId] = restoreComposerAttachments(composerDrafts[threadId], threadId, submission, restored)
        persistCheckpoint()
    }

    private fun failedDraftAttachments(threadId: String?, submission: DraftSubmission, drafts: Map<String, AttachmentDraft>): List<AttachmentDraft> =
        submission.restorableAttachments(drafts, threadId in deletedThreads, threadId?.let { atomsFor(it)[submission.clientMessageId] })

    private suspend fun submitBatch(
        conversationScope: ConversationScope,
        conversationId: String,
        messages: List<OutgoingMessage>,
    ) {
        if (messages.isEmpty()) return
        messages.forEach { activeWork.started(it.clientMessageId.value) }
        try {
            hydrateSendAtoms(conversationId)
        } catch (failure: Exception) {
            messages.forEach { activeWork.finishSubmission(it.clientMessageId.value, atomsFor(conversationId)[it.clientMessageId.value]) }
            throw failure
        }
        if (messages.any { atomsFor(conversationId)[it.clientMessageId.value]?.isDeleted == true }) {
            recoverBatch(conversationId,messages,frozenBatches.values.firstOrNull { it.conversationId == conversationId && it.messages.map { m -> m.clientMessageId } == messages.map { m -> m.clientMessageId } }?.batchId)
            return
        }
        val batchId="batch_"+java.security.MessageDigest.getInstance("SHA-256").digest((conversationId+"\u0000"+messages.joinToString("\u0000") { it.clientMessageId.value }).toByteArray()).joinToString("") { "%02x".format(it) }
        if (!submittingBatches.add(batchId)) return
        val flushedKeys = messages.map { "local_" + it.clientMessageId.value }.toSet()
        var remotelyAccepted = false
        try {
            frozenBatches[batchId]=SavedBatch(batchId,conversationId,messages.toList())
            messages.forEach { msg -> changeSendAtom(conversationId, msg.clientMessageId.value) { old -> old?.copy(batchId = batchId) } }
            messages.forEach { collectingUnits.remove(it.clientMessageId.value) }
            persistCheckpoint()
            flushPendingPersistence()
            ensureArchivedMessageParts(conversationId,messages.flatMap { it.attachmentIds })
            // The batch already carries its conversation: re-deriving the target
            // from a side map is how a member used to end up in the wrong thread.
            beginLegacyTurn(conversationId)
            if (activeThreadId == conversationId) generationFactRevision++
            val normalClients = messages.filter { it.delivery == com.openandroidintelligence.conversation.ports.MessageDeliveryMode.NORMAL }
                .mapTo(linkedSetOf()) { it.clientMessageId.value }
            if (normalClients.isNotEmpty()) localTurnClientsByThread[conversationId] = normalClients
            persistDispatchBoundary(conversationId, messages.map { it.clientMessageId })
            val acceptance = repository.submitBatch(conversationId, com.openandroidintelligence.conversation.ports.MessageBatch(
                batchId = batchId, messages = messages, clientConversationId = conversationId,
            ))
            if (!acceptance.authoritative) {
                updateProvisionalAcceptanceState(conversationId)
                persistCheckpoint()
                return
            }
            remotelyAccepted = true
            messages.forEach { msg ->
                val id = acceptance.memberIds[msg.clientMessageId.value]?.takeIf { it.isNotBlank() } ?: error("SUBMIT_BATCH_FAILED:missing-member-ids")
                acceptSendAtom(conversationId, msg.clientMessageId.value, id, acceptance.batchId, acceptance.generationId)
            }
            frozenBatches.remove(batchId)
            if (activeThreadId != conversationId) { persistCheckpoint(); refreshThreads(); return }
            val pendingEntries = _state.value.pendingBatch
            messages.forEach { msg ->
                val localId = msg.clientMessageId.value
                if (atomsFor(conversationId)[localId]?.isDeleted == true) return@forEach
                if (mirrored.containsKey(acceptance.memberIds.getValue(localId))) return@forEach
                // The Gateway's id is the only key the mirror may use: a
                // member mirrored under its own local id showed up a second
                // time as soon as the same message reached the phone under
                // the id the Gateway had issued for it.
                val id = acceptance.memberIds.getValue(localId)
                val entry = pendingEntries.firstOrNull { it.key == "local_$localId" || it.key == localId }
                val timestamp = atomsFor(conversationId)[localId]?.timestamp ?: entry?.timestamp ?: 0L
                val parts = buildList {
                    if (msg.text.isNotEmpty()) add(com.openandroidintelligence.conversation.model.MessagePart.Text(msg.text))
                    entry?.attachments?.forEach { att ->
                        add(
                            com.openandroidintelligence.conversation.model.MessagePart.Attachment(
                                draftId = com.openandroidintelligence.conversation.model.AttachmentDraftId(att.draftId),
                                filename = att.filename,
                                mediaType = att.mediaType,
                            )
                        )
                    }
                }
                ingestMirroredMessage(
                    threadId = conversationId,
                    rawMessage = TimelineMessage(
                        id = id,
                        sender = "user",
                        parts = parts,
                        timestamp = timestamp,
                        state = atomsFor(conversationId)[localId]?.status?.wireValue ?: "queued",
                        errorCode = atomsFor(conversationId)[localId]?.errorCode?.wireValue,
                        batchId = acceptance.batchId,
                        clientMessageId = msg.clientMessageId,
                        bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
                    ),
                    revisionOverride = 0L,
                    presentationOrigin = StreamPresentationOrigin.SNAPSHOT,
                    removeIfFiltered = false,
                )
                if (!mirroredRevisions.containsKey(id)) {
                    mirroredRevisions[id] = 0L
                }
            }
            update { state ->
                val remainingBatch = state.pendingBatch.filterNot { it.key in flushedKeys }
                state.copy(
                    timeline = Loadable.Ready(renderTimeline(remainingBatch)),
                    pendingBatch = remainingBatch,
                    notice = null,
                    generation = generationAfterAcceptance(conversationId, messages.map { it.clientMessageId.value }, state.generation),
                )
            }
            if (_state.value.generation !in setOf(GenerationState.COMPLETED, GenerationState.CANCELLED, GenerationState.FAILED)) {
                armReplyWatchdog(conversationId, messages.map { it.clientMessageId.value }, acceptance.generationId)
            }
            refreshThreads()
        } catch (cancelled: CancellationException) {
            persistCancelledSendOutcomes(conversationId,messages.map { it.clientMessageId.value })
            throw cancelled
        } catch (cause: Exception) {
            var unknown = remotelyAccepted || cause is java.io.IOException
            var failureCode = errorCodeOf(cause)
            try {
                messages.forEach { msg ->
                    changeSendAtom(conversationId, msg.clientMessageId.value) { old ->
                        old?.takeIf { it.submissionState != LocalSubmissionState.ACCEPTED }?.copy(
                            submissionState = if (unknown) LocalSubmissionState.OUTCOME_UNKNOWN else LocalSubmissionState.FAILED,
                            submissionErrorCode = errorCodeOf(cause),
                            failure = (cause as? ConversationFailureException)?.failure)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (storageFailure: Exception) {
                unknown = true
                failureCode = "LOCAL_SEND_PERSIST_FAILED:${errorCodeOf(storageFailure)}"
            }
            if (activeThreadId == conversationId) {
                update { state -> state.copy(
                    notice = if (unknown || cause !is ConversationFailureException)
                        "${if (unknown) "SEND_OUTCOME_UNKNOWN" else "SEND_FAILED"}:$failureCode" else null,
                    generation = generationAfterSubmissionFailure(state.generation, unknown),
                    timeline = Loadable.Ready(renderTimeline(state.pendingBatch)),
                ) }
            }
        } finally {
            submittingBatches.remove(batchId)
            messages.forEach { activeWork.finishSubmission(it.clientMessageId.value, atomsFor(conversationId)[it.clientMessageId.value]) }
        }
    }

    private fun recoverableOrdinaryAtoms(threadId: String): List<LocalSendAtom> {
        val batchMembers = collectingUnits.filterValues { it.first == threadId }.keys +
            frozenBatches.values.filter { it.conversationId == threadId }.flatMap { batch -> batch.messages.map { it.clientMessageId.value } }
        return atomsFor(threadId).values.filter {
            !it.isDeleted && it.bodyOrigin != MessageBodyOrigin.UNVERIFIED && it.batchId == null && it.clientMessageId.value !in batchMembers &&
                it.submissionState in setOf(LocalSubmissionState.OUTCOME_UNKNOWN, LocalSubmissionState.FAILED)
        }
    }

    /** 用户确认恢复当前会话，保留原身份、内容及批次归属。 */
    fun retryPendingSubmissions() {
        if (!_state.value.isOnline || !_state.value.historyHydrated) return
        val current = activeThreadId ?: run { resumeFrozenUpload(null); return }
        reconcileDeletedRecoveryUnits(current)
        val ready=frozenBatches.values.filter { it.conversationId == current }
        val unsealed=collectingUnits.values.filter { it.first == current }.groupBy { it.first }
        val ordinary = recoverableOrdinaryAtoms(current).toList()
        if (recoveredAttachmentSubmissions[current]?.clientMessageId?.let { client ->
                ordinary.none { it.clientMessageId.value == client } } == true) resumeFrozenUpload(current)
        (ready.flatMap { it.messages } + unsealed.values.flatten().map { it.second }).forEach {
            beginLocalSubmission(it.clientMessageId.value, current); activeWork.started(it.clientMessageId.value)
        }
        ordinary.forEach { beginLocalSubmission(it.clientMessageId.value, current); activeWork.started(it.clientMessageId.value) }
        workScope.launch {
            ready.forEach { b -> recoverBatch(b.conversationId, b.messages, b.batchId) }
            unsealed.forEach { (id,units) ->
                if (batcher.hasPending(id)) batcher.flush(id) else recoverBatch(id, units.map { it.second }, null)
            }
            ordinary.forEach { atom -> recoverOrdinary(atom) }
        }
    }

    private fun resumeFrozenUpload(threadId: String?) {
        val frozen = recoveredAttachmentSubmissions[threadId] ?: return
        val restored = attachmentCoordinator?.restoredDrafts().orEmpty().associateBy { it.id.value }
        val saved = composerDrafts[threadId]?.attachments.orEmpty().associateBy { it.id.value }
        val drafts = frozen.attachmentIds.mapNotNull { id -> (restored[id] ?: saved[id])?.let { id to it } }.toMap()
        if (drafts.size != frozen.attachmentIds.size) {
            update { it.copy(notice="ATTACHMENT_RECOVERY_UNAVAILABLE") }
            return
        }
        waitingAttachmentSubmissions[frozen.clientMessageId] = FrozenAttachmentSubmission(frozen,drafts)
        if (activeThreadId == threadId) update { it.copy(attachments = it.attachments.withRestoredAttachments(drafts.values)) }
        frozen.attachmentIds.forEach { id -> attachmentCoordinator?.let { observeAttachment(it,id) } }
        beginLocalSubmission(frozen.clientMessageId, threadId)
        submitWhenAttachmentsVerified()
        persistCheckpoint()
    }

    private suspend fun recoverOrdinary(atom: LocalSendAtom) {
        val threadId = atom.conversationId.value
        if (atom.isDeleted || atomsFor(threadId)[atom.clientMessageId.value]?.isDeleted == true) return
        var querying = true
        var remotelyAccepted = false
        var recoveringAttachments = false
        val recoveredDraftRevision = draftRevision
        val recoveredDraftOwner = failedSubmission?.takeIf {
            it.clientMessageId == atom.clientMessageId.value && it.revision == recoveredDraftRevision
        } != null
        try {
            val query = repository as? com.openandroidintelligence.conversation.ports.MessageOutcomeQuery
                ?: throw java.io.IOException("MESSAGE_QUERY_UNAVAILABLE")
            val known = if (isConfirmedNotDelivered(atom)) null else query.queryMessage(threadId, atom.clientMessageId)
            hydrateSendAtoms(threadId,refresh=true)
            querying = false
            if (known?.isDeleted == true || atomsFor(threadId)[atom.clientMessageId.value]?.isDeleted == true) {
                reconcileDeletedRecoveryUnits(threadId)
                if (activeThreadId == threadId) update { it.copy(timeline=Loadable.Ready(renderTimeline(it.pendingBatch))) }
                else persistCheckpoint()
                return
            }
            val text = atom.parts.joinToString("") { part -> when (part) {
                is com.openandroidintelligence.conversation.model.MessagePart.Text -> part.value
                is com.openandroidintelligence.conversation.model.MessagePart.Command -> part.rawText
                else -> ""
            } }
            var attachmentIds = atom.parts.filterIsInstance<com.openandroidintelligence.conversation.model.MessagePart.Attachment>().map { it.draftId.value }
            flushPendingPersistence()
            val acceptedBeforeRetry=atomsFor(threadId)[atom.clientMessageId.value]
                ?.takeIf { it.submissionState==LocalSubmissionState.ACCEPTED }?.messageId
            val retried=if (known == null && acceptedBeforeRetry == null) {
                recoveringAttachments = true
                retrySubmittedAttachments(threadId,atom).also { recoveringAttachments = false }
            } else RetriedAttachmentRefs(attachmentIds,emptyList())
            attachmentIds=retried.remoteIds
            if (atomsFor(threadId)[atom.clientMessageId.value]?.isDeleted == true) {
                reconcileDeletedRecoveryUnits(threadId)
                if (activeThreadId == threadId) update { it.copy(timeline=Loadable.Ready(renderTimeline(it.pendingBatch))) }
                return
            }
            val acceptedFromEvent=atomsFor(threadId)[atom.clientMessageId.value]?.takeIf { it.submissionState==LocalSubmissionState.ACCEPTED }?.messageId
            val messageId = known?.id ?: acceptedFromEvent ?: run {
                beginLegacyTurn(threadId)
                if (activeThreadId == threadId) generationFactRevision++
                persistDispatchBoundary(threadId, listOf(atom.clientMessageId))
                val acceptance = submitMessageToRepository(threadId,
                    OutgoingMessage(atom.clientMessageId, text, attachmentIds, delivery = atom.delivery))
                if (acceptance.delivery == com.openandroidintelligence.conversation.ports.MessageDeliveryMode.QUEUE) {
                    applyQueueAdmissionReceipt(PendingDelivery(atom.clientMessageId, ConversationId(threadId), text,
                        attachmentIds.size, PendingDeliveryState.QUEUED))
                    persistCheckpoint()
                    return
                }
                if (acceptance.delivery == com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER) {
                    val statusToApply = if (acceptance.authoritative) com.openandroidintelligence.conversation.ports.AgentMessageStatus.COMPLETED
                        else com.openandroidintelligence.conversation.ports.AgentMessageStatus.DELIVERED
                    changeSendAtom(threadId, atom.clientMessageId.value) { old ->
                        val updated = if (acceptance.authoritative) old?.identified(acceptance.messageId) else old
                        updated?.copy(
                            messageId = if (acceptance.authoritative) acceptance.messageId else old?.messageId,
                            delivery = com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER,
                            submissionState = LocalSubmissionState.ACCEPTED,
                            status = old?.status ?: statusToApply,
                            statusRevision = maxOf(old?.statusRevision ?: -1L, 0L),
                            submissionErrorCode = null,
                        )
                    }
                    acceptance.generationId?.let { gen ->
                        rememberMessageGeneration(threadId, acceptance.messageId, atom.clientMessageId.value, gen)
                    }
                    activeWork.accepted(atom.clientMessageId.value, threadId, acceptance.generationId)
                    if (acceptance.authoritative) {
                        activeWork.settledClient(threadId, atom.clientMessageId.value)
                    } else {
                        nativePendingSubmissions[atom.clientMessageId.value] = NativePendingSubmission(threadId, retried.localDraftIds)
                    }
                    if (activeThreadId == threadId) update { state -> state.copy(composer=ComposerState.EDITING,
                        timeline=Loadable.Ready(renderTimeline(state.pendingBatch)),notice="STEERED:CURRENT_TURN") }
                    persistCheckpoint()
                    return
                }
                if (!acceptance.authoritative) {
                    nativePendingSubmissions[atom.clientMessageId.value] = NativePendingSubmission(threadId, retried.localDraftIds)
                    updateProvisionalAcceptanceState(threadId)
                    persistCheckpoint()
                    return
                }
                acceptance.messageId
            }
            remotelyAccepted = true
            acceptSendAtom(threadId, atom.clientMessageId.value, messageId)
            if (failedSubmission?.clientMessageId == atom.clientMessageId.value) failedSubmission = null
            if (activeThreadId == threadId) {
                val matchingDraft = draftRevision == recoveredDraftRevision &&
                    recoveredDraftOwner && _state.value.draft == text &&
                    _state.value.attachments.map { attachmentCoordinator?.remoteAttachmentId(it.id.value) } == attachmentIds
                update { state ->
                    val pending = state.pendingBatch.filterNot { it.key == "local_${atom.clientMessageId.value}" }
                    state.copy(timeline = Loadable.Ready(renderTimeline(pending)), pendingBatch = pending,
                        draft = if (matchingDraft) "" else state.draft, composer = ComposerState.EDITING,
                        generation = generationAfterAcceptance(threadId, listOf(atom.clientMessageId.value), state.generation), notice = null)
                }
                _state.value.attachments.filter { attachmentCoordinator?.remoteAttachmentId(it.id.value) in attachmentIds }
                    .map { it.id.value }.plus(retried.localDraftIds).distinct().forEach { releaseSubmittedAttachment(threadId,it) }
            } else persistCheckpoint()
            if (activeThreadId != threadId) retried.localDraftIds.forEach { releaseSubmittedAttachment(threadId,it) }
        } catch (cancelled: CancellationException) {
            if (!querying) persistCancelledSendOutcomes(threadId,listOf(atom.clientMessageId.value))
            throw cancelled
        } catch (cause: Exception) {
            // 恢复附件尚未返回时，原 prompt 未发送的事实不能被这次附件错误覆盖。
            val confirmedBeforeRetry = recoveringAttachments && isConfirmedNotDelivered(atom)
            val code = if (confirmedBeforeRetry) requireNotNull(atom.submissionErrorCode) else errorCodeOf(cause)
            val unknown = !isConfirmedDeliveryFailureCode(code) && (querying || remotelyAccepted || cause is java.io.IOException)
            changeSendAtom(threadId, atom.clientMessageId.value) { old -> old?.takeIf { it.submissionState != LocalSubmissionState.ACCEPTED }?.copy(
                submissionState = if (unknown) LocalSubmissionState.OUTCOME_UNKNOWN else LocalSubmissionState.FAILED,
                submissionErrorCode = code) }
            if (activeThreadId == threadId) update { it.copy(
                notice = "${if (unknown) "SEND_OUTCOME_UNKNOWN" else "SEND_FAILED"}:$code",
                generation = if (unknown) GenerationState.OUTCOME_UNKNOWN else GenerationState.IDLE,
                timeline = Loadable.Ready(renderTimeline(it.pendingBatch))) }
        } finally {
            activeWork.finishSubmission(atom.clientMessageId.value, atomsFor(threadId)[atom.clientMessageId.value])
        }
    }

    private suspend fun recoverBatch(threadId: String, messages: List<OutgoingMessage>, frozenId: String?) {
        val query = repository as? com.openandroidintelligence.conversation.ports.MessageOutcomeQuery
        if (query == null) {
            if (activeThreadId == threadId) update { it.copy(notice = "SEND_OUTCOME_UNKNOWN:MESSAGE_QUERY_UNAVAILABLE") }
            messages.forEach { activeWork.finishSubmission(it.clientMessageId.value, atomsFor(threadId)[it.clientMessageId.value]) }
            return
        }
        try {
            val liveMessages=messages.filterNot { atomsFor(threadId)[it.clientMessageId.value]?.isDeleted == true }
            val known = liveMessages.map { message ->
                val atom = atomsFor(threadId)[message.clientMessageId.value]
                if (isConfirmedNotDelivered(atom)) null else query.queryMessage(threadId, message.clientMessageId)
            }
            hydrateSendAtoms(threadId,refresh=true)
            val hasDeletedMember=messages.any { atomsFor(threadId)[it.clientMessageId.value]?.isDeleted == true }
            if (known.all { it != null }) {
                liveMessages.zip(known).forEach { (message, accepted) -> acceptSendAtom(threadId, message.clientMessageId.value, accepted!!.id) }
                frozenId?.let(frozenBatches::remove)
                messages.forEach { collectingUnits.remove(it.clientMessageId.value) }
                persistCheckpoint()
                if (activeThreadId == threadId) reloadTimeline(threadId)
            } else if (hasDeletedMember) {
                reconcileDeletedRecoveryUnits(threadId)
                if (activeThreadId == threadId) update { it.copy(notice="SEND_OUTCOME_UNKNOWN:原批次含已删除消息，只能查询其余成员，禁止重发") }
                else persistCheckpoint()
            } else if (known.any { it != null }) {
                if (activeThreadId == threadId) update { it.copy(notice = "SEND_OUTCOME_UNKNOWN:BATCH_CONFIRMATION_INCOMPLETE") }
            } else {
                val retriedDrafts=mutableListOf<String>()
                val retriedMessages=messages.map { message ->
                    if (message.attachmentIds.isEmpty()) message else {
                        val atom=atomsFor(threadId)[message.clientMessageId.value] ?: error("LOCAL_SEND_ATOM_MISSING")
                        val refs=retrySubmittedAttachments(threadId,atom)
                        retriedDrafts+=refs.localDraftIds
                        message.copy(attachmentIds=refs.remoteIds)
                    }
                }
                if (messages.any { atomsFor(threadId)[it.clientMessageId.value]?.let { atom ->
                    atom.isDeleted || atom.submissionState==LocalSubmissionState.ACCEPTED } == true }) {
                    reconcileDeletedRecoveryUnits(threadId)
                    if (activeThreadId == threadId) update { it.copy(notice="SEND_OUTCOME_UNKNOWN:原批次已有受理或删除事实，请重新查询确认") }
                    return
                }
                submitBatch(scopeFactory(), threadId, retriedMessages)
                if (messages.all { atomsFor(threadId)[it.clientMessageId.value]?.submissionState==LocalSubmissionState.ACCEPTED }) {
                    retriedDrafts.distinct().forEach { releaseSubmittedAttachment(threadId,it) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: Exception) {
            if (activeThreadId == threadId) update { it.copy(notice = "SEND_OUTCOME_UNKNOWN:${errorCodeOf(cause)}") }
        } finally {
            messages.forEach { activeWork.finishSubmission(it.clientMessageId.value, atomsFor(threadId)[it.clientMessageId.value]) }
        }
    }

    /** Fills the composer with a command; the user still confirms the send. */
    fun selectCommand(command: String) {
        val withSlash = if (command.startsWith("/")) command else "/$command"
        update {
            val rest = if (it.draft.contains(' ')) it.draft.substringAfter(' ') else ""
            val newDraft = if (rest.isEmpty()) "$withSlash " else "$withSlash $rest"
            it.copy(draft = newDraft)
        }
    }

    private fun displayOrigin(
        threadId: String,
        origin: StreamPresentationOrigin,
        messageId: String? = null,
        generationId: String? = null,
        clientId: String? = null,
    ): StreamPresentationOrigin {
        val timeline = _state.value.timeline
        if (origin == StreamPresentationOrigin.SNAPSHOT || threadId != activeThreadId ||
            unverifiedRecentHistoryEpoch == threadEpoch || (timeline !is Loadable.Ready && timeline !is Loadable.Empty) ||
            messageId?.let { "message:$it" in openingPresentationIdentities } == true ||
            generationId?.let { "generation:$it" in openingPresentationIdentities } == true ||
            clientId?.let { "client:$it" in openingPresentationIdentities } == true
        ) return StreamPresentationOrigin.SNAPSHOT
        return origin
    }

    private fun beginLegacyTurn(threadId: String?) { threadId?.let(legacyTerminalBarriers::remove) }

    private fun retireLegacyMessage(threadId: String, messageId: String) {
        retiredLegacyMessageIds.add(threadId to messageId)
        while (retiredLegacyMessageIds.size > 4096) retiredLegacyMessageIds.remove(retiredLegacyMessageIds.first())
    }

    /** 主动发送的身份独立于宿主首帧；空 generation 不是旧回执的通行证。 */
    private val localTurnClientsByThread = linkedMapOf<String, Set<String>>()

    private fun terminalBelongsToCurrentTurn(
        threadId: String,
        generationId: String?,
        clientMessageId: String? = null,
        sourceMessageId: String? = null,
    ): Boolean {
        if (activeThreadId != threadId) return false
        val currentGeneration = terminalTurnIdentity(threadId)
        if (currentGeneration != null && generationId != null && currentGeneration != generationId) return false
        val clients = localTurnClientsByThread[threadId]
        if (clients == null) {
            if (currentGeneration == null || generationId != null) return true
            return clientMessageId != null && (messageGenerations[threadId to clientMessageId]?.id == currentGeneration ||
                sourceMessageId?.let { id -> mirrored[id]?.generationId == currentGeneration } == true)
        }
        if (clientMessageId != null) {
            if (clientMessageId !in clients) return false
            val sourceClient = sourceMessageId?.let { mirrored[it]?.clientMessageId?.value }
            if (sourceClient != null && sourceClient != clientMessageId) return false
            val source = atomsFor(threadId)[clientMessageId]?.messageId?.takeUnless { it == clientMessageId }
            if (source != null && sourceMessageId != null && source != sourceMessageId) return false
            val knownGeneration = messageGenerations[threadId to clientMessageId]?.id
            return generationId == null || knownGeneration == null || knownGeneration == generationId
        }
        return generationId != null && (currentGeneration == generationId || clients.any { clientId ->
            messageGenerations[threadId to clientId]?.id == generationId ||
                atomsFor(threadId)[clientId]?.messageId?.let { messageGenerations[threadId to it]?.id } == generationId
        })
    }

    private fun terminalTurnIdentity(threadId: String): String? = trackedGenerationId(threadId) ?: observedTurn(threadId)

    private fun trackedGenerationId(threadId: String): String? {
        val tracker = repository as? GenerationTracker ?: return null
        val source = tracker.generationSnapshot ?: return tracker.generationId.value
        return source.value.generationId.takeIf { source.value.conversationId == threadId }
    }

    private fun isRetiredProgress(threadId: String, generationId: String?): Boolean =
        if (generationId == null) threadId in legacyTerminalBarriers
        else threadId to generationId in finishedGenerations || inactiveGenerations.contains(threadId, generationId)

    private fun terminalClientIds(
        threadId: String,
        generationId: String?,
        clientMessageId: String? = null,
        belongsToCurrentTurn: Boolean,
    ): Set<String> = buildSet {
        clientMessageId?.let(::add)
        if (belongsToCurrentTurn) addAll(localTurnClientsByThread[threadId].orEmpty())
        if (generationId != null) {
            atomsFor(threadId).values.filter { atom ->
                messageGenerations[threadId to atom.clientMessageId.value]?.id == generationId
            }.forEach { add(it.clientMessageId.value) }
        }
    }

    /** 收尾同一轮流式内容，保留已经收到的正文。 */
    private fun finishStreaming(
        threadId: String,
        generationId: String?,
        terminal: GenerationState,
        occurredAt: Long = 0L,
        clientMessageId: String? = null,
        belongsToCurrentTurn: Boolean = terminalBelongsToCurrentTurn(threadId, generationId, clientMessageId),
    ) {
        if (generationId != null) {
            activeWork.terminal(threadId, generationId)
            rememberExecutionTerminal(threadId, generationId, terminal)
        }
        if (belongsToCurrentTurn) retireLegacyTurn(threadId, occurredAt)
        if (activeThreadId != threadId) return
        timelineEvents.finishStreamingMessages(mirrored, generationId, terminal, includesLegacyStream = belongsToCurrentTurn)
        disarmReplyWatchdogFor(threadId, generationId, clientMessageId,
            belongsToCurrentTurn && timelineReplies.isInCurrentTurn(occurredAt))
        if (terminal.isTurnTerminal()) schedulePendingDeliveryDrain(threadId)
    }

    private fun retireLegacyTurn(threadId: String, occurredAt: Long) {
        localTurnClientsByThread.remove(threadId)
        val terminalTime = occurredAt.takeIf { it > 0L }
            ?: mirrored.values.filter { it.sender == "assistant" }.maxOfOrNull { it.timestamp } ?: 0L
        legacyTerminalBarriers.remove(threadId)
        legacyTerminalBarriers[threadId] = terminalTime
        while (legacyTerminalBarriers.size > 4096) legacyTerminalBarriers.remove(legacyTerminalBarriers.keys.first())
        mirrored.values.filter { it.sender == "assistant" && it.generationId == null }.forEach { retireLegacyMessage(threadId, it.id) }
    }

    private suspend fun loadPendingDeliveries(threadId: String) {
        if (!canReadConversations()) return
        val deliveries = repository.readPendingDeliveries(threadId) ?: return
        if (activeThreadId == threadId) update { it.copy(pendingDeliveries = deliveries) }
    }

    private fun schedulePendingDeliveryDrain(threadId: String) {
        if (closed || retiring || pendingDeliveryDrainJobs[threadId]?.isActive == true) return
        pendingDeliveryDrainJobs[threadId] = workScope.launch {
            try {
                repository.retryPendingDeliveries(threadId)
                loadPendingDeliveries(threadId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val text = failure.queueDrainNotice(conversationNoticeText)
                if (text != null) update { state -> if (state.activeThreadId == threadId) state.copy(notice = text) else state }
            } finally {
                pendingDeliveryDrainJobs.remove(threadId)
            }
        }
    }

    fun stopGeneration() {
        if (closed) return
        val threadId = activeThreadId ?: return
        val tracker = repository as? GenerationTracker
        val captured = tracker?.generationSnapshot?.value
        if (captured != null && captured.conversationId != threadId) return
        val id = tracker.capturedStopId(captured)
        if (id == null || captured?.isIdleOrTerminal() == true) {
            reconcileStopWithoutActiveIdentity(tracker, captured, threadId)
        } else if (canCancelGeneration(threadId, id)) {
            requestGenerationCancellation(CancellationTarget(threadId, id, threadEpoch), tracker)
        }
    }

    private fun canCancelGeneration(threadId: String, id: String): Boolean =
        _state.value.generation != GenerationState.CANCEL_REQUESTED && !isPreviousTurn(threadId, id) &&
            !isRetiredProgress(threadId, id) && threadId to id !in requestedCancellations

    private fun reconcileStopWithoutActiveIdentity(tracker: GenerationTracker?, snapshot: GenerationSnapshot?, threadId: String) {
        if (tracker != null && snapshot != null && (snapshot.state.isTurnTerminal() || snapshot.isIdleFor(threadId))) {
            workScope.launch {
                if (tracker.generationSnapshot?.value == snapshot) applyGenerationSnapshot(tracker, snapshot)
            }
        } else if (remoteConversationOnline && _state.value.generation.isTurnProgress()) {
            reloadTimeline(threadId)
        }
    }

    private fun requestGenerationCancellation(target: CancellationTarget, tracker: GenerationTracker?) {
        val key = target.threadId to target.generationId
        observeGenerationIdentity(target.generationId)
        val pending = PendingCancellation(generationFactRevision)
        requestedCancellations[key] = pending
        update { it.copy(generation = GenerationState.CANCEL_REQUESTED) }
        workScope.launch {
            var result: CancelGenerationResult? = null
            try {
                result = target.request(repository)
                if (result.outcome == CancelGenerationOutcome.CANCELLED) {
                    rememberCancelledGeneration(target.threadId, target.generationId)
                    flushPendingPersistence()
                }
            } finally {
                requestedCancellations.remove(key)
                if (target.ownsResult(closed, activeThreadId, threadEpoch, generationFactRevision, tracker, pending)) {
                    applyCancelResult(target, pending, result ?: CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN),
                        tracker?.generationSnapshot?.value)
                } else if (activeThreadId == target.threadId) update { it.copy(timeline = Loadable.Ready(renderTimeline(it.pendingBatch))) }
            }
        }
    }

    private fun applyCancelResult(
        target: CancellationTarget, pending: PendingCancellation, result: CancelGenerationResult, snapshot: GenerationSnapshot?,
    ) {
        val threadId = target.threadId
        val id = target.generationId
        val confirmed = threadId to id in cancelledGenerations
        val outcome = pending.resolve(result.outcome, confirmed).withStopConnection(remoteConversationOnline)
        val idle = snapshot.takeIf { remoteConversationOnline && it?.isIdleFor(threadId) == true }
            .takeIf { outcome == GenerationState.OUTCOME_UNKNOWN || outcome == GenerationState.CANCEL_REQUESTED }
        val generation = if (idle != null) GenerationState.IDLE else outcome
        unconfirmedCancellationRevision = generationFactRevision.takeIf { outcome == GenerationState.OUTCOME_UNKNOWN }
        val receipt = pending.terminalReceipt
        val clients = if (generation.isTurnTerminal()) {
            settleObservedGeneration(threadId, id, generation, receipt?.failure ?: pending.trackerFailure, receipt)
        } else emptySet()
        publishGenerationSettlement(threadId, generation, clients, idle, true) {
            result.noticeAfter(if (result.lostTargetIdentity) generation else outcome, it, conversationNoticeText)
        }
        if (generation == GenerationState.OUTCOME_UNKNOWN && remoteConversationOnline) reloadTimeline(threadId)
    }

    fun clearRetainedMediaPreviews() {
        historicalAttachments.evictAll()
        // 退出账号/释放界面时原图同样不能留在堆里：它比缩略图大一个量级。
        originalImages.evictAll()
        val rows = renderTimeline()
        update { it.copy(timeline=if(rows.isEmpty()) Loadable.Empty else Loadable.Ready(rows)) }
    }

    private fun invalidateMediaTask(key: HistoricalAttachmentKey) {
        mediaEpochs[key]=Math.addExact(mediaEpochs[key] ?: 0L,1L)
        mediaJobs.remove(key)?.cancel(); downloadJobs.remove(key)?.cancel(); originalJobs.remove(key)?.cancel()
        localArchiveJobs.keys.filter { attachmentCoordinator?.remoteAttachmentId(it) == key.attachmentId }.toList()
            .forEach { localArchiveJobs.remove(it)?.cancel() }
        historicalAttachments.remove(key); mediaPresentation.remove(key)
        // LruCache 的淘汰回调会把字节清零；这里只是提前释放当前打开过的原图。
        originalImages.remove(key)
    }
    private fun mediaTaskCurrent(key: HistoricalAttachmentKey,epoch: Long): Boolean {
        val owner=mediaOwners[key]
        val deletedOwner=owner?.let { mediaDeletions[MediaMessageKey(key.scope,key.threadId,it)] } != null
        return !closed && key !in deletedMedia && !deletedOwner && scopeFactory()==key.scope && (mediaEpochs[key] ?: 0L)==epoch
    }

    private fun cancelMessageMedia(threadId: String,messageId: String,revision: Long? = null) {
        val messageKey=MediaMessageKey(scopeFactory(),threadId,messageId)
        val old=mediaDeletions[messageKey]
        if (old != null && (old.revision == null || (revision != null && revision <= old.revision))) return
        if (revision != null && revision < (mediaContentRevisions[messageKey] ?: -1L)) return
        mediaDeletions[messageKey]=MediaDeletion(revision)
        if (revision != null) mediaContentRevisions[messageKey]=revision
        mediaOwners.filter { it.key.scope==messageKey.scope && it.key.threadId == threadId && it.value == messageId }.keys.toList().forEach { key ->
            deletedMedia.add(key)
            invalidateMediaTask(key)
        }
    }

    /** 附件保存独立于消息读取；已保存原件优先读本地，队列不阻塞会话首屏和事件确认。 */
    private fun scheduleHistoricalMedia(threadId: String,messages: List<TimelineMessage>) {
        val port = media ?: return
        messages.forEach { message ->
            if (message.isDeleted) { cancelMessageMedia(threadId,message.id); return@forEach }
            val messageKey=MediaMessageKey(scopeFactory(),threadId,message.id)
            val revision=message.contentRevision
            val barrier=mediaDeletions[messageKey]
            if (snapshotDeletedIdsByThread[threadId]?.contains(message.id)==true ||
                (barrier != null && (barrier.revision == null || revision == null || revision <= barrier.revision))) return@forEach
            if (revision != null && revision < (mediaContentRevisions[messageKey] ?: -1L)) return@forEach
            if (barrier != null) {
                mediaDeletions.remove(messageKey)
                val ids=message.parts.filterIsInstance<com.openandroidintelligence.conversation.model.MessagePart.Attachment>().map { it.draftId.value }.toSet()
                mediaOwners.filter { it.key.scope==messageKey.scope && it.key.threadId==threadId && it.value==message.id && it.key.attachmentId in ids }
                    .keys.toList().forEach { key -> deletedMedia.remove(key); invalidateMediaTask(key) }
            }
            if (revision != null) mediaContentRevisions[messageKey]=revision
            message.parts.filterIsInstance<com.openandroidintelligence.conversation.model.MessagePart.Attachment>().forEach attachmentLoop@ { attachment ->
                val key = historicalAttachmentKey(threadId,attachment.draftId.value)
                mediaOwners[key] = message.id
                if (key in deletedMedia || mediaJobs[key]?.isActive == true || closed) return@attachmentLoop
                val epoch=mediaEpochs[key] ?: 0L
                val localDraft = attachmentCoordinator?.restoredDrafts()?.firstOrNull {
                    attachmentCoordinator.remoteAttachmentId(it.id.value) == attachment.draftId.value
                }
                if (localDraft != null) {
                    if (localArchiveJobs[localDraft.id.value]?.isActive != true) localArchiveJobs[localDraft.id.value] = workScope.launch {
                        val atoms=loadSendAtomsOnIo(threadId)
                        val accepted=atoms.any { atom ->
                            atom.submissionState == LocalSubmissionState.ACCEPTED &&
                                ((message.clientMessageId != null && atom.clientMessageId == message.clientMessageId) || atom.messageId == message.id)
                        }
                        if (accepted) releaseSubmittedAttachment(threadId,localDraft.id.value)
                        else if (port.localMetadata(threadId,attachment.draftId.value) == null) {
                            // 本地未知结果仍有重试义务：可以保存副本，但不能提前释放唯一上传暂存。
                            try { attachmentCoordinator.archiveSubmitted(threadId,localDraft.id.value,port) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) {
                                if (mediaTaskCurrent(key,epoch)) {
                                    mediaPresentation[key]=(mediaPresentation[key] ?: MediaPresentation()).copy(
                                        localState=com.openandroidintelligence.conversation.model.AttachmentLocalState.FAILED,localError=errorCodeOf(failure))
                                    repaintMedia(threadId)
                                }
                                return@launch
                            }
                        }
                        if (mediaTaskCurrent(key,epoch)) reloadLocalMedia(threadId,message,attachment,port,key,epoch)
                    }
                    return@attachmentLoop
                }
                mediaJobs[key] = workScope.launch {
                    mediaParallelism.withPermit {
                        try {
                            val metadata = port.localMetadata(threadId,attachment.draftId.value)
                                ?: port.ensureLocal(threadId,attachment.draftId.value)
                            if (mediaTaskCurrent(key,epoch)) publishLocalMedia(threadId,message,attachment,metadata,port,key,epoch)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            if (!mediaTaskCurrent(key,epoch)) return@withPermit
                            val error = errorCodeOf(failure)
                            val unavailable = error.contains("REMOTE_UNAVAILABLE") || error.contains("NOT_FOUND") || error.contains("EXPIRED")
                            mediaPresentation[key]=(mediaPresentation[key] ?: MediaPresentation()).copy(
                                localState=if (unavailable) com.openandroidintelligence.conversation.model.AttachmentLocalState.UNAVAILABLE
                                    else com.openandroidintelligence.conversation.model.AttachmentLocalState.FAILED,localError=error)
                            repaintMedia(threadId)
                        }
                    }
                }
            }
        }
    }

    private suspend fun reloadLocalMedia(threadId: String,message: TimelineMessage,
        attachment: com.openandroidintelligence.conversation.model.MessagePart.Attachment,
        port: com.openandroidintelligence.conversation.ports.HistoricalMediaPort,key: HistoricalAttachmentKey,epoch: Long = mediaEpochs[key] ?: 0L) {
        port.localMetadata(threadId,attachment.draftId.value)?.let { publishLocalMedia(threadId,message,attachment,it,port,key,epoch) }
    }

    private suspend fun publishLocalMedia(threadId: String,message: TimelineMessage,
        attachment: com.openandroidintelligence.conversation.model.MessagePart.Attachment,
        metadata: com.openandroidintelligence.conversation.ports.HistoricalMediaMetadata,
        port: com.openandroidintelligence.conversation.ports.HistoricalMediaPort,key: HistoricalAttachmentKey,epoch: Long = mediaEpochs[key] ?: 0L) {
        val preview = withContext(mediaDispatcher) { port.preview(threadId,attachment.draftId.value) }
        if (!mediaTaskCurrent(key,epoch)) { preview?.fill(0); return }
        rememberHistoricalAttachment(threadId,com.openandroidintelligence.conversation.model.TimelineAttachment(
            attachment.draftId.value,metadata.filename,metadata.mediaType,preview,true),message.clientMessageId,message.id)
        mediaPresentation[key]=(mediaPresentation[key] ?: MediaPresentation()).copy(
            localState=com.openandroidintelligence.conversation.model.AttachmentLocalState.SAVED,localError=null)
        repaintMedia(threadId)
    }

    private fun repaintMedia(threadId: String) {
        if (!closed && activeThreadId == threadId) update { it.copy(timeline=Loadable.Ready(renderTimeline(it.pendingBatch))) }
    }

    /**
     * 当前宿主是否装配了下载端口。
     *
     * 没有端口时“保存至本地”按钮不该出现：Dialog 会遮住宿主的 Snackbar，
     * 点了只弹一个用户看不到的 notice，等同于假装保存。
     */
    val downloadsSupported: Boolean get() = downloads != null

    fun downloadAttachment(attachmentId: String) {
        val threadId = activeThreadId ?: return
        val port = downloads ?: run { update { it.copy(notice="DOWNLOAD_UNAVAILABLE") }; return }
        val key = historicalAttachmentKey(threadId,attachmentId)
        if (closed || key in deletedMedia || downloadJobs[key]?.isActive == true) return
        val epoch=mediaEpochs[key] ?: 0L
        downloadJobs[key] = workScope.launch {
            mediaPresentation[key]=(mediaPresentation[key] ?: MediaPresentation()).copy(
                downloadState=com.openandroidintelligence.conversation.model.AttachmentDownloadState.DOWNLOADING,downloadError=null)
            repaintMedia(threadId)
            try {
                attachmentCoordinator?.restoredDrafts()?.firstOrNull {
                    attachmentCoordinator.remoteAttachmentId(it.id.value) == attachmentId
                }?.let { draft ->
                    val atoms=loadSendAtomsOnIo(threadId)
                    val accepted=atoms.any { atom -> atom.submissionState == LocalSubmissionState.ACCEPTED &&
                        atom.parts.any { part -> part is com.openandroidintelligence.conversation.model.MessagePart.Attachment && part.draftId.value == attachmentId } }
                    if (accepted) releaseSubmittedAttachment(threadId,draft.id.value)
                    else attachmentCoordinator.archiveSubmitted(threadId,draft.id.value,media ?: error("LOCAL_MEDIA_UNAVAILABLE"))
                }
                val result = port.download(threadId,attachmentId)
                if (!mediaTaskCurrent(key,epoch)) return@launch
                mediaPresentation[key]=(mediaPresentation[key] ?: MediaPresentation()).copy(
                    downloadState=com.openandroidintelligence.conversation.model.AttachmentDownloadState.SAVED,downloadError=null)
                repaintMedia(threadId)
                val recoveryNotice=if (result.recoveryWarningCode == null) "" else "；上次中断的下载尚未恢复，请稍后重试"
                update { it.copy(notice="已保存到下载/OpenAndroidIntelligence：${result.filename}$recoveryNotice") }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (!mediaTaskCurrent(key,epoch)) return@launch
                mediaPresentation[key]=(mediaPresentation[key] ?: MediaPresentation()).copy(
                    downloadState=com.openandroidintelligence.conversation.model.AttachmentDownloadState.FAILED,downloadError=errorCodeOf(failure))
                repaintMedia(threadId)
            }
        }
    }

    /**
     * 按需加载一张历史附件的原图。
     *
     * 缩略图随消息同步，原图却可能有几十 MB：只有用户真的打开大图预览时才去取。
     * 读取有 24MB 硬上限，解码后最长边压到 2048px、JPEG 85 再进缓存；缓存只保留
     * 最近 [originalImageCacheSize] 张，淘汰时清零。整个任务与缩略图/下载共用
     * [mediaEpochs] 与 [mediaTaskCurrent]：附件被删除、账号切换或控制器关闭之后，
     * 迟到的原图不能把界面重新点亮。
     */
    fun requestOriginalImage(attachmentId: String) {
        val threadId = activeThreadId ?: return
        if (closed) return
        val key = historicalAttachmentKey(threadId, attachmentId)
        // 已缓存的原图直接复用：重复打开预览不该再读一遍磁盘。
        if (key in deletedMedia || originalImages[key] != null || originalJobs[key]?.isActive == true) return
        val port = media
        val epoch = mediaEpochs[key] ?: 0L
        if (port == null) {
            // 没有媒体端口就没有原件可取：明确失败，而不是让界面一直转圈。
            originalJobs.remove(key)?.cancel()
            mediaPresentation[key] = (mediaPresentation[key] ?: MediaPresentation()).copy(
                originalState = OriginalImageState.FAILED,
                originalError = "LOCAL_MEDIA_UNAVAILABLE",
            )
            repaintMedia(threadId)
            return
        }
        mediaPresentation[key] = (mediaPresentation[key] ?: MediaPresentation()).copy(
            originalState = OriginalImageState.LOADING,
            originalError = null,
        )
        repaintMedia(threadId)
        val job = workScope.launch {
            // 端口用「原件代数」描述这一次读取属于哪一代；不实现的端口返回 null，不阻塞加载。
            val portEpoch = runCatching { port.originalEpoch(threadId, attachmentId) }.getOrNull()
            try {
                val raw = withContext(mediaDispatcher) {
                    // 先确保原件在本地，再打开它；顺序与下载链路一致。
                    port.ensureLocal(threadId, attachmentId)
                    port.openOriginal(threadId, attachmentId).use { input -> readOriginalBytes(input) }
                }
                val compressed = try {
                    withContext(mediaDispatcher) { originalImageCompressor(raw) }
                        ?: error("ORIGINAL_DECODE_FAILED")
                } finally {
                    // 原图字节可能带 EXIF/GPS；压缩成展示图之后立即清零，不在堆里留原件。
                    raw.fill(0)
                }
                if (!mediaTaskCurrent(key, epoch)) return@launch
                val commit = {
                    originalImages.put(key, compressed)
                    mediaPresentation[key] = (mediaPresentation[key] ?: MediaPresentation()).copy(
                        originalState = OriginalImageState.READY,
                        originalError = null,
                    )
                    repaintMedia(threadId)
                }
                if (portEpoch == null) {
                    commit()
                } else if (runCatching { port.withOriginalEpoch(threadId, attachmentId, portEpoch) { commit() } }.isFailure) {
                    // 读取期间原件被替换/删除：这一份已经不属于当前代，必须丢弃。
                    throw IllegalStateException("ORIGINAL_EPOCH_CHANGED")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!mediaTaskCurrent(key, epoch)) return@launch
                mediaPresentation[key] = (mediaPresentation[key] ?: MediaPresentation()).copy(
                    originalState = OriginalImageState.FAILED,
                    originalError = errorCodeOf(failure),
                )
                repaintMedia(threadId)
            }
        }
        originalJobs[key] = job
        // 完成后从在途表里移除，避免一张张原图把任务表涨成泄漏；
        // 只移除自己，迟到的回调不能删掉后来者。
        job.invokeOnCompletion { if (originalJobs[key] === job) originalJobs.remove(key) }
    }

    fun dismissNotice() {
        update { it.copy(notice = null) }
    }

    /**
     * Re-synchronizes after the app became visible again.
     *
     * A background gap is invisible to the channel itself: the Gateway keeps
     * heartbeating, so the stream stays "live" while its bounded
     * per-subscriber queue drops frames, and a drop is only ever compensated
     * by a cursor replay. Nothing on this side can tell a healthy stream from
     * a silently incomplete one, so coming back to the foreground does what a
     * break the phone did notice already does: re-open the subscription from
     * the stored cursor so the Gateway replays the gap, and re-read the
     * authoritative timeline (contract §9).
     *
     * The channel goes first: the snapshot is taken after the replacement has
     * been asked for, so it is the later of the two reads and the one that can
     * also cover a frame the handover itself dropped.
     */
    fun onForegrounded() {
        if (closed) return
        if (!localSendRecovery.isActive) endLocalSendRecovery()
        restartEventStream()
        refreshThreads()
        activeThreadId?.let(::reloadTimeline)
    }

    /**
     * 网关投递状态（平台事件流）：原生会话下工作台只订阅 Agent 会话流，收不到
     * `conversation.message.status`，于是"等待 Agent 接收"必须等到首个 token 才消失。
     *
     * 这里只把非终态的 `delivered` 提前显示；**不写 statusRevision**，终态仍由会话流
     * 负责，避免同一个终态被两路事件处理两次。
     */
    fun onGatewayDeliveryStatus(status: VerifiedConversationEvent.MessageStatus) {
        if (closed || status.status != com.openandroidintelligence.conversation.ports.AgentMessageStatus.DELIVERED) return
        workScope.launch {
            val threadId = status.conversationId.value
            if (threadId != activeThreadId) return@launch
            if (atomsFor(threadId).isEmpty()) return@launch
            var promoted = false
            changeSendAtom(threadId, status.clientMessageId.value) { old ->
                if (old != null &&
                    old.submissionState == LocalSubmissionState.ACCEPTED &&
                    old.status == com.openandroidintelligence.conversation.ports.AgentMessageStatus.QUEUED
                ) {
                    promoted = true
                    old.identified(status.messageId).copy(
                        status = com.openandroidintelligence.conversation.ports.AgentMessageStatus.DELIVERED,
                    )
                } else old
            }
            if (!promoted) return@launch
            update { state ->
                if (state.timeline is Loadable.Ready || state.timeline is Loadable.Empty) {
                    state.copy(timeline = Loadable.Ready(renderTimeline(state.pendingBatch)))
                } else {
                    state
                }
            }
        }
    }

    /**
     * Re-opens the account's subscription from the stored cursor.
     *
     * Unlike a thread switch, this is not a reason to invent a second
     * subscription: the running one is handed over as the one being wound
     * down, so the account still has exactly one.
     */
    private fun restartEventStream() {
        if (closed) return
        val running = eventJob
        if (running == null || !running.isActive) {
            observeThreadEvents()
            return
        }
        observeThreadEvents(windingDown = running)
    }

    /**
     * Subscribes to the account's event stream, once.
     *
     * The stream carries every conversation of the account, so switching
     * threads has no reason to restart it. Cancelling and re-opening the
     * subscription per thread switch left the dying stream and the new one
     * overlapping — the window in which one event could be applied twice.
     *
     * [windingDown] is the subscription this call replaces, and handing one
     * over is itself the reason the guard above must not apply: it is cancelled
     * and waited out before a single event is collected, so the rule holds
     * across a replacement too. The transport closes its socket through the
     * cancelled flow's own completion handler, so the wait ends in milliseconds
     * rather than lasting as long as a stalled read — and it is bounded anyway,
     * because a cancellation the transport failed to honour must not cost the
     * phone its channel. The overlap such a timeout would leave behind is what
     * the delivery dedup already covers.
     */
    private fun observeThreadEvents(windingDown: Job? = null) {
        if (closed) return
        if (windingDown == null && eventJob?.isActive == true) return
        eventJob = workScope.launch {
            windingDown?.let { replaced ->
                withTimeoutOrNull(HANDOVER_TIMEOUT_MILLIS) { replaced.cancelAndJoin() }
            }
            if (!isActive) return@launch
            repository.observeEvents(scopeFactory())
                .retryWhen { cause, _ ->
                    if (cause is CancellationException) {
                        false
                    } else {
                        update { it.copy(notice = "EVENTS_FAILED:${errorCodeOf(cause)}") }
                        if (remoteObservationExpired(cause)) {
                            false
                        } else {
                            delay(1000L)
                            true
                        }
                    }
                }
                .catch { cause ->
                    // The client already attempted authenticated recovery. Keep
                    // the workbench and wait for a new session or explicit wakeup.
                    if (!remoteObservationExpired(cause)) throw cause
                }
                .collect { event ->
                    var retryingCommit = false
                    var storageFailures = 0
                    while (isActive) {
                        try {
                            activeEventApplyCount.update { it + 1 }
                            try {
                                applyConversationEvent(event)
                            } finally {
                                activeEventApplyCount.update { (it - 1).coerceAtLeast(0) }
                            }
                            // 重试时内存修订可能已推进，投影会提前返回；仍须补齐保存和事件标记。
                            if (retryingCommit && event.eventId !in handledEventIds) commitHandledEvent(event.eventId)
                            break
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            storageFailures++
                            val retryable = failure is java.io.IOException && storageFailures < 4
                            if (failure is java.io.IOException) reportOtherPersistenceFailure(PersistenceFailurePhase.EVENT_COMMIT, failure)
                            _state.update { it.copy(
                                notice = if (failure is java.io.IOException) "LOCAL_SAVE_FAILED:${errorCodeOf(failure)}" else "EVENT_APPLY_FAILED:${errorCodeOf(failure)}",
                                streamHealth = if (retryable) com.openandroidintelligence.conversation.model.StreamHealth.RECONNECTING
                                    else com.openandroidintelligence.conversation.model.StreamHealth.FAILED) }
                            // 仅瞬时存储错误保留同一帧；最多四次，退出界面会取消等待。
                            if (!retryable) throw failure
                            retryingCommit = true
                            delay((250L shl (storageFailures - 1)).coerceAtMost(1000L))
                        }
                    }
                }
        }
    }

    private suspend fun commitHandledEvent(eventId: String) {
        if (eventId.isNotBlank()) committingEventIds.add(eventId)
        try {
            flushPendingPersistence()
            markEventHandled(eventId)
        } finally {
            committingEventIds.remove(eventId)
        }
    }

    private suspend fun applyConversationEvent(event: VerifiedConversationEvent) {
        val eventContext = currentCoroutineContext()
        eventContext.ensureActive()
        val eventEpoch = threadEpoch
        if (eventAlreadyHandled(event)) return
        if (event is VerifiedConversationEvent.ConversationsChanged) {
            applyConversationsChanged(event)
            return
        }
        if (!prepareConversationEvent(event, eventEpoch, eventContext)) return
        val turnRevision = generationFactRevision
        // 在持久化发送事实之前校验轮次，不能用本帧写入的关联来确认自己的身份。
        val settlesCurrentTurn = settlesCurrentTurn(event)
        applySendEvent(event)
        eventContext.ensureActive()
        if (!canRouteConversationEvent(eventEpoch)) return
        val currentActiveId = activeThreadId ?: run {
            refreshThreads()
            return
        }
        // 尚未打开会话的事件不能标记为已处理，否则打开后无法重放。
        if (eventAlreadyHandled(event)) return
        val route = ActiveConversationEvent(currentActiveId, eventEpoch, turnRevision, settlesCurrentTurn, eventContext)
        if (!applyActiveConversationEvent(event, route)) return
        GatewayLog.protocolEvidence("T8.event_applied", mapOf("eventId" to event.eventId, "eventType" to event.javaClass.simpleName))
        commitHandledEvent(event.eventId)
    }

    private fun canRouteConversationEvent(epoch: Long): Boolean = threadEpoch == epoch && !closed && !retiring

    private fun eventAlreadyHandled(event: VerifiedConversationEvent): Boolean =
        event.eventId.isNotBlank() && event.eventId in handledEventIds

    private suspend fun applyConversationsChanged(event: VerifiedConversationEvent.ConversationsChanged) {
        if (eventAlreadyHandled(event)) return
        if (event.deleted) event.conversationId?.value?.let(::forgetDeletedConversation)
        refreshThreads()
        commitHandledEvent(event.eventId)
    }

    private fun forgetDeletedConversation(id: String) {
        creationsAwaitingCatalog.remove(scopeFactory() to id)
        deletedThreads.add(id)
        timelineSnapshots.remove(scopeFactory() to id)
        composerDrafts.remove(id)
        recoveredAttachmentSubmissions.remove(id)
        waitingAttachmentSubmissions.entries.removeAll { it.value.submission.conversationId == id }
        sendAtomsByThread.remove(id)
        turnFailureRows.keys.removeAll { it.first == id }
        executionFacts.keys.removeAll { it.first == id }
        turnFileChanges.removeThread(id)
        provisionalGenerationAliases.keys.removeAll { it.first == id }
        executionStepArrivalOrder.keys.removeAll { it.first == id }
        mirroredArrivalOrder.keys.removeAll { it.first == id }
        if (activeThreadId == id) leaveManagedThread(id)
    }

    private suspend fun prepareConversationEvent(
        event: VerifiedConversationEvent,
        epoch: Long,
        context: CoroutineContext,
    ): Boolean {
        val threadId = event.routedThreadId()
        if (threadId in deletedThreads) return false
        if (threadId != null && threadId != activeThreadId) timelineSnapshots.remove(scopeFactory() to threadId)
        return when (event) {
            // 正文或删除事件必须携带会话身份，不能借用当前打开的会话。
            is VerifiedConversationEvent.TimelineUpsert -> threadId != null && !isRemoteBodyDeleted(threadId, event.message)
            is VerifiedConversationEvent.TimelineTombstoned -> threadId != null
            is VerifiedConversationEvent.MessageStatus -> prepareMessageStatus(event, epoch, context)
            else -> true
        }
    }

    private suspend fun prepareMessageStatus(
        event: VerifiedConversationEvent.MessageStatus,
        epoch: Long,
        context: CoroutineContext,
    ): Boolean {
        val target = event.conversationId.value
        hydrateSendAtoms(target)
        context.ensureActive()
        val atom = atomsFor(target)[event.clientMessageId.value]
        if (event.revision < (atom?.statusRevision ?: -1L)) return false
        return target != activeThreadId || (threadEpoch == epoch && event.revision > latestStatusRevision(event))
    }

    private fun latestStatusRevision(event: VerifiedConversationEvent.MessageStatus): Long = maxOf(
        messageStatusRevisions[event.messageId] ?: -1L,
        messageStatusesByClientId[event.clientMessageId.value]?.revision ?: -1L,
    )

    private fun statusGeneration(event: VerifiedConversationEvent.MessageStatus, threadId: String): String? =
        event.generationId ?: messageGenerations[threadId to event.messageId]?.id
            ?: messageGenerations[threadId to event.clientMessageId.value]?.id

    private fun settlesCurrentTurn(event: VerifiedConversationEvent): Boolean = when (event) {
        is VerifiedConversationEvent.MessageStatus -> terminalBelongsToCurrentTurn(
            event.conversationId.value, statusGeneration(event, event.conversationId.value),
            event.clientMessageId.value, event.messageId,
        )
        is VerifiedConversationEvent.GenerationCancelled -> event.conversationId?.value?.let {
            terminalBelongsToCurrentTurn(it, event.generationId)
        } == true
        else -> true
    }

    private suspend fun applyActiveConversationEvent(event: VerifiedConversationEvent, route: ActiveConversationEvent): Boolean =
        when (event) {
            is VerifiedConversationEvent.TimelineUpsert -> applyTimelineUpsert(event, route)
            is VerifiedConversationEvent.MessageStatus -> applyMessageStatusEvent(event, route)
            else -> {
                publishConversationEvent(event, route)
                true
            }
        }

    private fun publishConversationEvent(event: VerifiedConversationEvent, route: ActiveConversationEvent) {
        when (event) {
            is VerifiedConversationEvent.TimelineTombstoned -> applyTimelineTombstone(event, route.threadId)
            is VerifiedConversationEvent.MessageAccepted -> applyMessageAcceptedEvent(event, route.threadId)
            is VerifiedConversationEvent.PendingDeliveryUpdated -> applyPendingDeliveryEvent(event, route.threadId)
            is VerifiedConversationEvent.GenerationCancelled -> applyGenerationCancelledEvent(event, route)
            is VerifiedConversationEvent.ExecutionStepsUpdated, is VerifiedConversationEvent.TurnFileChangesUpdated ->
                applyExecutionProjectionEvent(event, route.threadId)
            is VerifiedConversationEvent.ApprovalRequested, is VerifiedConversationEvent.ApprovalResolved,
            is VerifiedConversationEvent.ApprovalTextFallback -> applyApprovalConversationEvent(event)
            else -> applyConversationCatalogEvent(event, route.threadId)
        }
    }

    private fun applyExecutionProjectionEvent(event: VerifiedConversationEvent, threadId: String) {
        if (openingHistoryEpoch == threadEpoch) return
        when (event) {
            is VerifiedConversationEvent.ExecutionStepsUpdated -> if (event.conversationId.value == threadId) {
                update { it.copy(timeline = Loadable.Ready(renderTimeline(it.pendingBatch))) }
            }
            is VerifiedConversationEvent.TurnFileChangesUpdated -> if (event.conversationId.value == threadId) {
                update { state ->
                    state.copy(
                        timeline = if (state.timeline is Loadable.Ready) {
                            Loadable.Ready(renderTimeline(state.pendingBatch, state.pendingDeliveries))
                        } else state.timeline,
                    )
                }
            }
            else -> Unit
        }
    }

    private fun applyMessageAcceptedEvent(event: VerifiedConversationEvent.MessageAccepted, threadId: String) {
        update { state ->
            state.withAcceptedMessage(event, threadId, { pending, correlation ->
                settledPendingBatch(threadId, pending, correlation)
            }) { pending, deliveries -> renderTimeline(pending, deliveries) }
        }
    }

    private fun applyMessageStatusEvent(event: VerifiedConversationEvent.MessageStatus, route: ActiveConversationEvent): Boolean {
        val threadId = route.threadId
        val steering = atomsFor(event.conversationId.value)[event.clientMessageId.value]?.delivery == MessageDeliveryMode.STEER
        if (event.conversationId.value != threadId) {
            if (!steering && event.status.isTerminalReceipt()) schedulePendingDeliveryDrain(event.conversationId.value)
            refreshThreads()
            return false
        }
        if (event.revision <= latestStatusRevision(event)) return false
        val receipt = rememberMessageStatusReceipt(event)
        val generationId = statusGeneration(event, threadId)
        val terminal = resolveMessageStatusTerminal(event, threadId, generationId, steering)
        val settlesCurrent = route.settlesCurrentTurn && generationFactRevision == route.turnRevision
        if (settlesCurrent) observeGenerationIdentity(generationId)
        val clients = if (terminal == null) emptySet() else {
            settleTerminalReceipt(event, threadId, generationId, receipt, terminal, settlesCurrent)
        }
        update { state ->
            state.withMessageStatus(event, receipt, terminal, settlesCurrent, { pending ->
                settledPendingBatch(threadId, pending, terminalClients = clients)
            }) { pending, deliveries -> renderTimeline(pending, deliveries) }
        }
        return true
    }

    private fun rememberMessageStatusReceipt(event: VerifiedConversationEvent.MessageStatus): MessageStatusReceipt {
        val receipt = event.toReceipt(messageStatusesByClientId[event.clientMessageId.value])
        messageStatusRevisions[event.messageId] = event.revision
        messageStatusesById[event.messageId] = receipt
        messageStatusesByClientId[event.clientMessageId.value] = receipt
        mirrored[event.messageId]?.let { mirrored[event.messageId] = receipt.projectOnto(it, event.generationId) }
        return receipt
    }

    private fun resolveMessageStatusTerminal(
        event: VerifiedConversationEvent.MessageStatus,
        threadId: String,
        generationId: String?,
        steering: Boolean,
    ): GenerationState? {
        val pendingCancel = requestedCancellations[threadId to generationId]
        if (!steering && event.status.isTerminalReceipt()) pendingCancel?.terminalReceipt = event
        val clientId = event.clientMessageId.value
        val cancelling = isCancelledMessage(threadId, event.generationId, event.messageId, clientId)
        val cancelled = isCancelledMessage(threadId, event.generationId, event.messageId, clientId, confirmedOnly = true)
        return event.status.receiptTerminalState(steering, cancelling, cancelled)
    }

    private fun settleTerminalReceipt(
        event: VerifiedConversationEvent.MessageStatus,
        threadId: String,
        generationId: String?,
        receipt: MessageStatusReceipt,
        terminal: GenerationState,
        settlesCurrent: Boolean,
    ): Set<String> {
        val clientId = event.clientMessageId.value
        val clients = terminalClientIds(threadId, generationId, clientId, settlesCurrent)
        if (terminal == GenerationState.FAILED) recordTurnFailure(
            threadId, generationId, clientId, receipt.failure, event.errorCode, event.occurredAt, fromLiveEvent = true,
        )
        finishStreaming(threadId, generationId, terminal, event.occurredAt, clientId, belongsToCurrentTurn = settlesCurrent)
        return clients
    }

    private suspend fun applyTimelineUpsert(event: VerifiedConversationEvent.TimelineUpsert, route: ActiveConversationEvent): Boolean {
        val threadId = route.threadId
        if (ignoreRetiredStream(threadId, event.message)) return false
        val rawMessage = withLatestMessageStatus(event.message)
        if (rawMessage.conversationId?.value?.let { it != threadId } == true) {
            refreshThreads()
            return false
        }
        val message = projectLiveUpsert(event, route, rawMessage) ?: return false
        val reply = LiveTimelineMessage(message, message.isFailureDiagnostic())
        if (!reply.failureDiagnostic) maybeArmCreationGrace(message.conversationId?.value, message)
        if (reply.isUser && startsLegacyTurn(threadId, message)) beginLegacyTurn(threadId)
        val canAdvance = canAdvanceLiveTurn(route, message)
        val match = prepareLiveReply(reply, threadId, canAdvance)
        if (match == LiveReplyMatch.ALREADY_CONFIRMED) return false
        ingestLiveUpsert(event, route, reply)
        val settlement = settleLiveUpsert(event, threadId, reply, canAdvance)
        publishLiveUpsert(route, reply, match, settlement)
        return true
    }

    private fun ignoreRetiredStream(threadId: String, message: TimelineMessage): Boolean {
        if (!message.isAssistantStream()) return false
        val generationId = message.generationId
        val retired = isRetiredProgress(threadId, generationId) ||
            (generationId == null && threadId to message.id in retiredLegacyMessageIds)
        if (retired && generationId == null) retireLegacyMessage(threadId, message.id)
        return retired
    }

    private suspend fun projectLiveUpsert(
        event: VerifiedConversationEvent.TimelineUpsert,
        route: ActiveConversationEvent,
        rawMessage: TimelineMessage,
    ): TimelineMessage? {
        if (rawMessage.isDeleted || snapshotDeletedIdsByThread[route.threadId]?.contains(rawMessage.id) == true) {
            timelineEvents.removeMessage(rawMessage.id)
            update { it.copy(timeline = Loadable.Ready(renderTimeline(it.pendingBatch))) }
            commitHandledEvent(event.eventId)
            return null
        }
        if (timelineEvents.ignoresUpsert(rawMessage, event.revision)) return null
        val message = projectForMirror(rawMessage)
        if (message != null) return message
        if (timelineEvents.removeFilteredMessage(rawMessage.id, event.revision)) republishFilteredTimeline(route)
        commitHandledEvent(event.eventId)
        return null
    }

    private fun republishFilteredTimeline(route: ActiveConversationEvent) {
        update { state ->
            if (!route.context.isActive || !state.timeline.isTimelinePublished()) return@update state
            val rendered = renderTimeline(state.pendingBatch)
            state.copy(timeline = if (rendered.isEmpty()) Loadable.Empty else Loadable.Ready(rendered))
        }
    }

    private fun startsLegacyTurn(threadId: String, message: TimelineMessage): Boolean {
        val terminalAt = legacyTerminalBarriers[threadId] ?: return false
        return message.timestamp > terminalAt && message.id !in mirrored &&
            message.clientMessageId?.value?.let { it in atomsFor(threadId) } != true
    }

    private fun canAdvanceLiveTurn(route: ActiveConversationEvent, message: TimelineMessage): Boolean =
        generationFactRevision == route.turnRevision && message.canAdvanceGeneration(
            (repository as? GenerationTracker)?.generationSnapshot?.value, route.threadId,
        )

    private fun prepareLiveReply(reply: LiveTimelineMessage, threadId: String, canAdvance: Boolean): LiveReplyMatch {
        if (!reply.isAssistant || reply.failureDiagnostic) return LiveReplyMatch.NONE
        val message = reply.message
        return when (message.state) {
            "CONFIRMED" -> {
                val matched = pruneConfirmedAssistantDuplicates(message)
                disarmReplyWatchdogFor(threadId, message.generationId, message.clientMessageId?.value, belongsToCurrentTurn = matched)
                if (matched) LiveReplyMatch.CURRENT_TURN else LiveReplyMatch.NONE
            }
            "STREAMING" -> prepareStreamingReply(message, threadId, canAdvance)
            else -> LiveReplyMatch.NONE
        }
    }

    private fun prepareStreamingReply(message: TimelineMessage, threadId: String, canAdvance: Boolean): LiveReplyMatch {
        disarmReplyWatchdogFor(
            threadId, message.generationId, message.clientMessageId?.value, belongsToCurrentTurn = timelineReplies.isInCurrentTurn(message.timestamp),
        )
        // 已有覆盖这段内容的确认回复时，丢弃迟到的流式分片。
        if (timelineReplies.isCoveredByConfirmedReply(message, messageTextOf(message))) return LiveReplyMatch.ALREADY_CONFIRMED
        if (canAdvance) observeGenerationIdentity(message.generationId)
        timelineEvents.removeSupersededStreams(message, timelineReplies::haveDistinctNativeAssistantIds)
        return LiveReplyMatch.NONE
    }

    private fun ingestLiveUpsert(event: VerifiedConversationEvent.TimelineUpsert, route: ActiveConversationEvent, reply: LiveTimelineMessage) {
        if (!reply.isUser && !reply.isAssistant) return
        val message = reply.message
        if (reply.isUser) timelineEvents.removeLocalEchoes(message, authoritativeMessageIds)
        val ingested = ingestMirroredMessage(route.threadId, message, event.revision, event.presentationOrigin) ?: return
        event.projectionRetractions.forEach { (id, revision) -> retractMirroredProjection(id, revision) }
        // 首屏动画会按快照处理，失败来源仍以原事件为准。
        val openingLive = openingHistoryEpoch == route.epoch && event.presentationOrigin == StreamPresentationOrigin.LIVE
        if (openingLive && ingested.isFailureDiagnostic()) openingLiveFailureMessageIds += ingested.id
    }

    private suspend fun settleLiveUpsert(
        event: VerifiedConversationEvent.TimelineUpsert,
        threadId: String,
        reply: LiveTimelineMessage,
        canAdvance: Boolean,
    ): LiveTimelineSettlement {
        val message = reply.message
        val publicationRevision = generationFactRevision
        if (reply.advancesDelivery()) promotePromptsDelivered(threadId, message)
        val stillCurrent = canAdvance && generationFactRevision == publicationRevision
        val generationId = message.generationId
        if (!reply.failureDiagnostic || generationId == null) return LiveTimelineSettlement(emptySet(), stillCurrent, false)
        val clientId = message.clientMessageId?.value
        val closesCurrent = stillCurrent && terminalBelongsToCurrentTurn(threadId, generationId, clientId, message.id)
        val clients = terminalClientIds(threadId, generationId, clientId, closesCurrent)
        finishStreaming(threadId, generationId, failedOrCancelled(threadId, generationId), event.occurredAt, belongsToCurrentTurn = closesCurrent)
        return LiveTimelineSettlement(clients, stillCurrent, closesCurrent)
    }

    private fun failedOrCancelled(threadId: String, generationId: String?): GenerationState =
        if (threadId to generationId in cancelledGenerations) GenerationState.CANCELLED else GenerationState.FAILED

    private fun publishLiveUpsert(
        route: ActiveConversationEvent,
        reply: LiveTimelineMessage,
        match: LiveReplyMatch,
        settlement: LiveTimelineSettlement,
    ) {
        val threadId = route.threadId
        val generationId = reply.message.generationId
        update { state ->
            if (!route.context.isActive || threadEpoch != route.epoch || state.activeThreadId != threadId) return@update state
            val pending = settledPendingBatch(threadId, state.pendingBatch, terminalClients = settlement.clients)
            state.copy(
                pendingBatch = pending,
                timeline = if (reply.failureDiagnostic || state.timeline.isTimelinePublished()) {
                    Loadable.Ready(renderTimeline(pending))
                } else state.timeline,
                generation = settlement.publishedGeneration(reply, match, state.generation, hasUnconfirmedCancellation(threadId),
                    { failedOrCancelled(threadId, generationId) }, { isRetiredProgress(threadId, generationId) }),
            )
        }
    }

    private fun applyTimelineTombstone(event: VerifiedConversationEvent.TimelineTombstoned, threadId: String) {
        if (event.conversationId?.value != threadId) return
        val changed = timelineEvents.applyTombstone(event, ::retractMirroredProjection) { messageId ->
            messageStatusRevisions.remove(messageId)
            messageStatusesById.remove(messageId)
        }
        if (changed) update { it.copy(timeline = Loadable.Ready(renderTimeline(it.pendingBatch))) }
    }

    private fun applyGenerationCancelledEvent(event: VerifiedConversationEvent.GenerationCancelled, route: ActiveConversationEvent) {
        val eventThreadId = event.conversationId?.value ?: return
        if (eventThreadId != route.threadId) {
            schedulePendingDeliveryDrain(eventThreadId)
            return
        }
        val settlesCurrent = route.settlesCurrentTurn && generationFactRevision == route.turnRevision
        val clients = terminalClientIds(route.threadId, event.generationId, belongsToCurrentTurn = settlesCurrent)
        finishStreaming(route.threadId, event.generationId, GenerationState.CANCELLED, event.occurredAt, belongsToCurrentTurn = settlesCurrent)
        if (settlesCurrent) observeGenerationIdentity(event.generationId)
        update { state ->
            val pending = settledPendingBatch(route.threadId, state.pendingBatch, terminalClients = clients)
            val deliveries = state.pendingDeliveries.withoutClient(event.undispatchedAttachmentClientId)
            state.copy(
                generation = if (settlesCurrent) GenerationState.CANCELLED else state.generation,
                pendingBatch = pending,
                pendingDeliveries = deliveries,
                timeline = Loadable.Ready(renderTimeline(pending, deliveries)),
            )
        }
    }

    private fun applyPendingDeliveryEvent(event: VerifiedConversationEvent.PendingDeliveryUpdated, threadId: String) {
        val delivery = event.delivery
        if (delivery.conversationId.value != threadId) return
        val generationId = delivery.generationId
        val clientId = delivery.clientMessageId.value
        val atom = atomsFor(threadId)[clientId]
        if (delivery.state == PendingDeliveryState.QUEUED && atom != null && !atom.canApplyQueueAdmission()) return
        val terminalFailure = delivery.isTerminalAttachmentDelivery()
        if (terminalFailure && generationId != null) {
            rememberMessageGeneration(threadId, clientId, clientId, generationId)
            recordTurnFailure(threadId, generationId, clientId, delivery.failure, occurredAt = event.occurredAt, fromLiveEvent = true)
        }
        update { state ->
            state.withPendingDelivery(delivery, terminalFailure, { pending ->
                settledPendingBatch(threadId, pending, terminalClients = setOf(clientId))
            }) { pending, deliveries -> renderTimeline(pending, deliveries) }
        }
    }

    private fun applyApprovalConversationEvent(event: VerifiedConversationEvent) {
        when (event) {
            is VerifiedConversationEvent.ApprovalRequested -> rememberApprovalRequest(event)
            is VerifiedConversationEvent.ApprovalResolved -> applyApprovalResolution(event)
            is VerifiedConversationEvent.ApprovalTextFallback -> rememberApprovalFallback(event)
            else -> Unit
        }
    }

    private fun applyConversationCatalogEvent(event: VerifiedConversationEvent, threadId: String) {
        when (event) {
            is VerifiedConversationEvent.TitleUpdated -> applyTitleEvent(event)
            is VerifiedConversationEvent.SnapshotInvalidated -> if (event.conversationId?.value == threadId) reloadTimeline(threadId)
            is VerifiedConversationEvent.CommandResult -> applyCommandResultEvent(event)
            else -> Unit
        }
    }

    private fun applyTitleEvent(event: VerifiedConversationEvent.TitleUpdated) {
        val threadId = event.conversationId.value
        val cleanTitle = ContextInjectionFilter.sanitizeTitleText(event.newTitle)
        if (cleanTitle.isNotEmpty() && threadId !in userRenamedThreads && threadId == activeThreadId) {
            update { it.copy(activeThreadTitle = cleanTitle) }
        }
        refreshThreads()
    }

    private fun applyCommandResultEvent(event: VerifiedConversationEvent.CommandResult) {
        if (!isNewConversationCommand(event.command)) return
        if (pendingCreation != null) {
            applyAgentThreadCreation(event)
            return
        }
        if (event.outcome != com.openandroidintelligence.conversation.ports.CommandOutcome.CREATED_CONVERSATION) return
        val source = event.sourceConversationId?.value
        // 超时后迟到的回执仍记录到来源会话，但不能改变用户当前所在会话。
        val abandoned = settledCreations.firstOrNull { settled ->
            event.matchesCreationSource(settled.sourceThreadId, settled.sourceMessageId)
        }
        if (abandoned != null) settledCreations.remove(abandoned)
        if (abandoned == null && (source == null || source == activeThreadId)) {
            event.conversationId?.let { created ->
                rememberCreationReceipt(source, created.value)
                switchToAgentCreatedThread(created.value)
            }
        } else {
            event.conversationId?.let { rememberCreationReceipt(source, it.value) }
            update { it.copy(notice = newConversationNotice) }
            refreshThreads()
        }
    }

    private fun canReadRemoteHistory(): Boolean = remoteConversationOnline && canReadConversations()

    private fun hasOpenHistoryWindow(): Boolean = openingHistoryEpoch == threadEpoch || historyWindow.initialized

    private fun refreshAfterConnectivityChange(online: Boolean, wasOnline: Boolean = !online, recoverOnConnect: Boolean = false) {
        val disconnected = wasOnline && !online
        if (disconnected && _state.value.generation == GenerationState.CANCEL_REQUESTED)
            unconfirmedCancellationRevision = generationFactRevision
        // 切换到离线历史时重读镜像边界，保留已展示的正文。
        val localThread = activeThreadId?.takeIf { disconnected && hasOpenHistoryWindow() }
        if (localThread != null) historyWindow.invalidateBoundary()
        refreshLocalSendRecovery(online)
        update { it.withStopConnection(online) }
        if (wasOnline == online) return
        onCommandCatalogConnectivityChanged(online)
        localThread?.let(::reloadTimeline)
        if (online && recoverOnConnect) {
            onForegrounded()
            recoverKnownMedia()
        }
    }

    private suspend fun readLoggedRemoteHistory(threadId: String, epoch: Long): Result<TimelinePage> {
        val remoteStarted = System.nanoTime()
        val result = timelineLoadResult {
            repository.readRecentHistory(threadId).also { page ->
                check(page.hasRecentHistory || !canReadRemoteHistory()) { "HISTORY_INCOMPLETE" }
            }
        }
        GatewayLog.protocolEvidence("timeline.remote_synced", mapOf("conversationId" to threadId,
            "epoch" to epoch,"messageCount" to result.getOrNull()?.messages?.size,
            "source" to "remote", "elapsedNs" to System.nanoTime()-remoteStarted, "success" to result.isSuccess))
        return result
    }

    private fun publishHistoryFailure(threadId: String, epoch: Long, cause: Throwable) = update { state ->
        if (state.activeThreadId != threadId || threadEpoch != epoch) return@update state
        state.withHistoryReadFailure(cause) {
            if (openingHistoryEpoch != epoch && !showingIncompleteHistoryFallback) return@withHistoryReadFailure emptyList()
            renderTimeline(state.pendingBatch, state.pendingDeliveries).also { rows ->
                if (rows.isNotEmpty()) {
                    // 结束首屏等待，历史仍不完整，后续切换不能复用为完整内存快照。
                    openingHistoryEpoch = null
                    historyFailureFallbackEpoch = epoch
                }
            }
        }
    }

    private fun reloadTimeline(threadId: String) {
        if (closed || retiring) return
        if (_state.value.historyWindow.loadingOlder) {
            historyWindow.cancelOlder()
            update { it }
        }
        val remoteEpoch = threadEpoch
        timelineJob?.cancel()
        timelineJob = workScope.launch {
            if (!restoreLocalTimeline(threadId) || !canContinueRemoteHistory(remoteEpoch)) return@launch
            syncRecentHistory(threadId, remoteEpoch)
        }
    }

    private suspend fun CoroutineScope.syncRecentHistory(threadId: String, remoteEpoch: Long, firstOpen: Boolean = false) {
        turnFileChanges.withHistoryRead(threadId) { snapshotBaseVersion ->
            val turnRevision = generationFactRevision
            val result = readLoggedRemoteHistory(threadId, remoteEpoch)
            if (!isCurrentTimelineRequest(threadId, remoteEpoch)) return@withHistoryRead
            result.fold(
                onSuccess = { page ->
                    val deletedIds = prepareReloadDeletions(threadId, page)
                    if (!isCurrentTimelineRequest(threadId, remoteEpoch)) return@fold
                    historyWindow.cancelOlder()
                    val window = historyWindow.selectRecent(page, mirrored.keys, snapshotBaseVersion, online = true)
                    val before = RecentHistoryRead(remoteEpoch, snapshotBaseVersion, turnRevision, firstOpen)
                    applyReloadedHistory(threadId, window, deletedIds, before)
                },
                onFailure = { cause -> publishHistoryFailure(threadId, remoteEpoch, cause) },
            )
        }
    }

    private suspend fun CoroutineScope.readOlderHistory(target: OlderHistoryTarget, read: OlderHistoryRead) {
        val thread = target.threadId
        try {
            turnFileChanges.withHistoryRead(thread) { diffVersion ->
                val result = timelineLoadResult {
                    read.slice?.visible ?: HistoryBatch(repository.readOlderHistory(thread, requireNotNull(read.cursor)), diffVersion)
                }
                if (!ownsOlderHistory(target, read)) return@withHistoryRead
                result.fold(
                    onSuccess = { applyOlderHistoryRead(target, read, it) },
                    onFailure = { publishOlderHistoryFailure(read, it) },
                )
            }
        } finally {
            if (historyWindow.abandonOlder(read)) update { it }
        }
    }

    private suspend fun CoroutineScope.applyOlderHistoryRead(target: OlderHistoryTarget, read: OlderHistoryRead, batch: HistoryBatch) {
        val result = timelineLoadResult {
            historyWindow.verifyNext(read, batch.page)
            prepareReloadDeletions(target.threadId, batch.page)
        }
        if (!ownsOlderHistory(target, read)) return
        val deleted = result.getOrElse { return publishOlderHistoryFailure(read, it) }
        applyOlderHistory(target.threadId, batch, deleted)
        historyWindow.finishOlder(read, batch.page)
        update { it.copy(timeline = historyTimelineLoadable(target.threadId, renderTimeline())) }
    }

    private fun CoroutineScope.ownsOlderHistory(target: OlderHistoryTarget, read: OlderHistoryRead): Boolean =
        !closed && !retiring && isCurrentTimelineRequest(target.threadId, target.epoch) &&
            scopeFactory() == target.scope && historyWindow.owns(read)

    private fun publishOlderHistoryFailure(read: OlderHistoryRead, failure: Throwable) {
        GatewayLog.w("OaiWorkbench", "stage=timeline.older_read code=${errorCodeOf(failure)}")
        historyWindow.failOlder(read)
        update { it }
    }

    private fun applyOlderHistory(threadId: String, batch: HistoryBatch, deleted: Set<String>) {
        val knownDiffs = turnFileChanges.project(threadId, emptyList())
        applyLocalHistory(threadId, batch.page.copy(turnFileChanges = batch.page.turnFileChanges - knownDiffs.keys),
            batch.diffVersion, older = true)
        if (deleted.isEmpty()) return
        deleted.forEach(messageStatusesById::remove)
        reconcileDeletedRecoveryUnits(threadId)
        removeDeletedHistoricalAttachments(threadId, deleted)
    }

    private suspend fun prepareReloadDeletions(threadId: String, page: TimelinePage): Set<String> {
        val deletedIds = page.deletedTimelineIds()
        if (deletedIds.isEmpty()) return deletedIds
        deletedIds.forEach { cancelMessageMedia(threadId,it) }
        snapshotDeletedIdsByThread.getOrPut(threadId) { linkedSetOf() }.addAll(deletedIds)
        sendAtomsMutex.withLock {
            val latestAtoms=loadSendAtomsOnIo(threadId)
            val reconciled=reconcileSnapshotDeletions(page.messages,latestAtoms).map { atom ->
                if (atom.messageId in deletedIds) atom.copy(parts=emptyList(),snapshotDeleted=true) else atom
            }
            if (reconciled!=latestAtoms) saveAtoms(threadId,reconciled)
            var epoch=sendAtomsEpoch
            var latest=if (sendAtomPersistence!=null) loadSendAtomsOnIo(threadId) else reconciled
            while (epoch!=sendAtomsEpoch) { epoch=sendAtomsEpoch; latest=loadSendAtomsOnIo(threadId) }
            currentCoroutineContext().ensureActive()
            if (!closed) sendAtomsByThread[threadId]=latest.associateByTo(linkedMapOf()) { it.clientMessageId.value }
            latest.forEach(activeWork::atomChanged)
        }
        return deletedIds
    }

    private fun CoroutineScope.applyReloadedHistory(
        threadId: String, page: TimelinePage, deletedIds: Set<String>, read: RecentHistoryRead,
    ) {
        reconcileDeletedRecoveryUnits(threadId)
        deletedIds.forEach { id -> mirrored.remove(id); mirroredRevisions.remove(id); messageStatusesById.remove(id) }
        val rows = snapshotProjectionRows(threadId,page)
        scheduleHistoricalMedia(threadId,rows)
        removeDeletedHistoricalAttachments(threadId, deletedIds)
        var receivedConfirmedAssistantForCurrentTurn = false
        rows.sortedWith(timelineMessageOrderComparator).forEach { rawMessage ->
            if (applyReloadedHistoryMessage(threadId, rawMessage)) receivedConfirmedAssistantForCurrentTurn = true
        }
        recordTurnFileChangesSnapshot(threadId, page.turnFileChanges, read.diffVersion)
        maybeArmCreationGraceFromTimeline(threadId)
        if (openingHistoryEpoch == read.epoch) openingHistoryEpoch = null
        unverifiedRecentHistoryEpoch = read.epoch.takeUnless { page.hasRecentHistory }
        if (page.hasRecentHistory && generationFactRevision == read.generationRevision) reconcileHistoryTerminal(threadId, rows)
        publishReloadedHistory(threadId, page, read, receivedConfirmedAssistantForCurrentTurn)
    }

    private fun reconcileHistoryTerminal(threadId: String, rows: List<TimelineMessage>) {
        val id = terminalTurnIdentity(threadId) ?: return
        if (isPreviousTurn(threadId, id)) return
        val row = rows.terminalRowFor(threadId, id) ?: return recoverIdleCancellation(threadId)
        val clientId = row.clientMessageId?.value
        if (clientId != null && atomsFor(threadId)[clientId]?.delivery == MessageDeliveryMode.STEER) return
        if (!terminalBelongsToCurrentTurn(threadId, id, clientId, row.id)) return
        val terminal = requireNotNull(row.recoveredGenerationTerminal())
        publishGenerationObservation(threadId, GenerationSnapshot(id, terminal, threadId, row.failure), authoritative = true)
    }

    private fun recoverIdleCancellation(threadId: String) {
        if (!hasUnconfirmedCancellation(threadId) || keepStateOnIdleSnapshot(threadId)) return
        val snapshot = (repository as? GenerationTracker)?.generationSnapshot?.value ?: return
        if (snapshot.isIdleFor(threadId)) publishGenerationObservation(threadId, snapshot, authoritative = true)
    }

    private fun removeDeletedHistoricalAttachments(threadId: String, deletedIds: Set<String>) {
        historicalAttachments.snapshot().forEach { (key,value) ->
            if (key.scope == scopeFactory() && key.threadId == threadId && (value.messageId in deletedIds ||
                value.clientMessageId?.value?.let { atomsFor(threadId)[it]?.isDeleted } == true)) historicalAttachments.remove(key)
        }
    }

    private fun applyReloadedHistoryMessage(threadId: String, rawMessage: TimelineMessage): Boolean {
        val message = projectRemoteHistoryMessage(threadId, rawMessage) ?: return false
        val senderRole = ContextInjectionFilter.classifySender(message.sender)
        val isUserRole = senderRole == ContextInjectionFilter.SenderRole.USER
        val isAssistantRole = senderRole == ContextInjectionFilter.SenderRole.ASSISTANT
        if (isUserRole && message.state.lowercase() in setOf("completed", "failed", "cancelled")) {
            message.clientMessageId?.value?.let { activeWork.settledClient(threadId, it) }
        }
        val shouldIngest = shouldIngestHistoryMessage(message)
        val matched = if (isAssistantRole && message.state == "CONFIRMED") {
            val matchedCurrentTurn = pruneConfirmedAssistantDuplicates(message)
            disarmReplyWatchdogFor(
                threadId, message.generationId,
                clientMessageId = message.clientMessageId?.value,
                belongsToCurrentTurn = matchedCurrentTurn,
            )
            matchedCurrentTurn
        } else false
        if (shouldIngest) {
            ingestMirroredMessage(threadId, message, presentationOrigin = StreamPresentationOrigin.SNAPSHOT)
        } else timelineEvents.mergeSnapshotAttachments(message)
        return matched
    }

    private fun CoroutineScope.publishReloadedHistory(
        threadId: String, page: TimelinePage, read: RecentHistoryRead, receivedConfirmedAssistantForCurrentTurn: Boolean,
    ) {
        update { state ->
            if (!isActive || state.activeThreadId != threadId || threadEpoch != read.epoch) state
            else {
                val hasStreaming = mirrored.values.any {
                    ContextInjectionFilter.classifySender(it.sender) == ContextInjectionFilter.SenderRole.ASSISTANT &&
                        it.state == "STREAMING"
                }
                val reconciledPending = settledPendingBatch(threadId, state.pendingBatch)
                val rendered = renderTimeline(reconciledPending)
                state.copy(
                    pendingBatch = reconciledPending,
                    timelineDataSource = state.timelineDataSource ?: if (page.hasRecentHistory) "remote" else "local",
                    timeline = historyTimelineLoadable(threadId, rendered),
                    generation = if (read.firstOpen && generationFactRevision == read.generationRevision) {
                        generationAfterHistory(threadId, state.generation, hasStreaming)
                    } else reloadHistoryGeneration(threadId, state.generation, hasStreaming,
                        receivedConfirmedAssistantForCurrentTurn && generationFactRevision == read.generationRevision),
                    notice = state.notice.withoutHistoryReadNotice(),
                )
            }
        }
    }

    private fun reloadHistoryGeneration(
        threadId: String, current: GenerationState, hasStreaming: Boolean, receivedConfirmed: Boolean,
    ): GenerationState = if (hasStreaming) {
        generationAfterHistory(threadId, current, hasStreaming = true)
    } else if (trackedGenerationId(threadId) == null && observedTurn(threadId) == null &&
        receivedConfirmed && current.isTurnProgress()) {
        GenerationState.COMPLETED
    } else {
        current
    }

    private fun generationAfterHistory(threadId: String, current: GenerationState, hasStreaming: Boolean): GenerationState {
        val observation = (repository as? GenerationTracker)?.historyObservation(threadId)
        val id = observation?.generationId
        return selectHistoryGeneration(current, observation?.state.takeUnless { isRetiredProgress(threadId, id) },
            id?.let { finishedGenerations[threadId to it] }, hasStreaming && canResumeFromHistory(threadId, observation),
            awaitingSameCancellation = hasUnconfirmedCancellation(threadId) && id == observedTurn(threadId))
    }

    private fun canResumeFromHistory(threadId: String, snapshot: GenerationSnapshot?): Boolean =
        snapshot?.isIdleFor(threadId) != true && !hasUnconfirmedCancellation(threadId) &&
            mirrored.values.any { it.isAssistantStream() && !inactiveGenerations.contains(threadId, it.generationId) }

    /** 已核验的最近窗口可先显示。旧版未核验缓存仍沿用原有回退规则。 */
    private suspend fun restoreLocalTimeline(threadId: String): Boolean =
        turnFileChanges.withHistoryRead(threadId) { snapshotBaseVersion ->
            val expectedEpoch = threadEpoch
            timelineLoadResult {
                val cached = readLocalTimeline(threadId, expectedEpoch)
                currentCoroutineContext().ensureActive()
                if (closed || activeThreadId != threadId || threadEpoch != expectedEpoch) return@withHistoryRead false
                cached?.let { page ->
                    val recent = historyWindow.selectRecent(page, mirrored.keys, snapshotBaseVersion, online = false)
                    applyLocalHistory(threadId, recent, snapshotBaseVersion)
                }
                publishLocalHistory(threadId, expectedEpoch, cached)
                true
            }.getOrElse { failure ->
                reportLocalHistoryFailure(threadId, expectedEpoch, failure)
                false
            }
        }

    private fun reportLocalHistoryFailure(threadId: String, epoch: Long, failure: Throwable) {
        if (closed || activeThreadId != threadId || threadEpoch != epoch) return
        if (failure is LocalTimelineFailure) {
            GatewayLog.w("OaiWorkbench", "stage=timeline.local_read code=${failure.code}")
        }
        update { it.withLocalHistoryRestoreFailure(failure) }
    }

    private suspend fun readLocalTimeline(threadId: String, expectedEpoch: Long): TimelinePage? {
        val localStarted = System.nanoTime()
        hydrateSendAtoms(threadId,refresh=true)
        val cached = (persistence as? AwaitableWorkbenchPersistence)?.let { store ->
            store.loadHistoryTimeline(threadId, persistenceDispatcher) { canContinueRemoteHistory(expectedEpoch) }
        }
        GatewayLog.protocolEvidence("timeline.local_read", mapOf("conversationId" to threadId, "epoch" to expectedEpoch,
            "source" to "local", "elapsedNs" to System.nanoTime() - localStarted, "found" to (cached != null)))
        return cached
    }

    private fun applyLocalHistory(threadId: String, page: TimelinePage, snapshotBaseVersion: Long, older: Boolean = false) {
        val deleted = page.deletedTimelineIds()
        snapshotDeletedIdsByThread.getOrPut(threadId) { linkedSetOf() }.addAll(deleted)
        deleted.forEach { mirrored.remove(it); mirroredRevisions.remove(it) }
        val rows = snapshotProjectionRows(threadId, page, older)
        rows.filterNot { it.isDeleted || snapshotDeletedIdsByThread[threadId]?.contains(it.id) == true }.forEach { rawMessage ->
            val message = projectForMirror(rawMessage) ?: return@forEach
            val revision = message.contentRevision ?: 0L
            val existingLive = older && streamPresentations[message.id]?.receivedLiveUpdate == true
            if (!existingLive && canIngestLocalHistory(message, revision)) {
                ingestMirroredMessage(threadId, message, revisionOverride = revision, presentationOrigin = StreamPresentationOrigin.SNAPSHOT)
            } else if (older) timelineEvents.mergeSnapshotAttachments(message)
        }
        recordTurnFileChangesSnapshot(threadId, page.turnFileChanges, snapshotBaseVersion)
        scheduleHistoricalMedia(threadId,rows)
    }

    private fun canIngestLocalHistory(message: TimelineMessage, revision: Long): Boolean =
        message.id !in mirrored || replacesUnverifiedProjection(message) || revision > (mirroredRevisions[message.id] ?: 0L)

    private fun publishLocalHistory(threadId: String, expectedEpoch: Long, cached: TimelinePage?) {
        val rows = renderTimeline()
        val cacheIsReady = cached?.hasRecentHistory == true
        val offline = !canReadRemoteHistory()
        val canShowCache = canShowLocalHistory(cacheIsReady, offline, rows)
        if (canShowCache && openingHistoryEpoch == expectedEpoch) openingHistoryEpoch = null
        if (cacheIsReady && unverifiedRecentHistoryEpoch == expectedEpoch) unverifiedRecentHistoryEpoch = null
        val publishHistory = canShowCache || (rows.isNotEmpty() && openingHistoryEpoch != expectedEpoch)
        val offlineWithoutHistory = offline && openingHistoryEpoch == expectedEpoch
        update { state ->
            if (state.activeThreadId != threadId || threadEpoch != expectedEpoch) return@update state
            state.withRestoredLocalHistory(rows, publishHistory, offlineWithoutHistory, showingIncompleteHistoryFallback) { hasStreaming ->
                generationAfterHistory(threadId, state.generation, hasStreaming)
            }
        }
    }

    private fun pruneConfirmedAssistantDuplicates(message: TimelineMessage): Boolean =
        timelineReplies.pruneConfirmedDuplicates(message)

    private fun withLatestMessageStatus(message: TimelineMessage): TimelineMessage {
        if (message.isDeleted) return message
        val latest = messageStatusesById[message.id]?.let { receipt ->
            message.copy(state = receipt.status.wireValue, errorCode = receipt.errorCode?.wireValue,
                failure = if (receipt.status == AgentMessageStatus.FAILED) receipt.failure ?: message.failure else null)
        } ?: message
        if (latest.state != "STREAMING") return latest
        val threadId = latest.conversationId?.value ?: activeThreadId ?: return latest
        val generationId = latest.generationId
        val terminal = generationId?.let { finishedGenerations[threadId to it] }
        return when {
            isCancelledMessage(threadId, generationId, latest.id, latest.clientMessageId?.value, confirmedOnly = true) ->
                latest.copy(state = "CANCELLED")
            terminal == GenerationState.FAILED || generationId == null &&
                (threadId to latest.id in retiredLegacyMessageIds ||
                    legacyTerminalBarriers[threadId]?.let { latest.timestamp <= it } == true) -> latest.copy(state = "FAILED")
            terminal == GenerationState.COMPLETED -> latest.copy(state = "CONFIRMED")
            else -> latest
        }
    }

    /**
     * 助手已经开始输出，说明这一轮之前提交的 prompt 已被 Agent 接收。
     *
     * 只推进仍为 QUEUED 且已受理的本地原子；**不写 statusRevision**——
     * 服务端随后到达的 COMPLETED/FAILED 仍按 revision 单调规则正常生效。
     */
    private suspend fun promotePromptsDelivered(threadId: String, reply: TimelineMessage) {
        val targets = deliveryEvidenceTargets(atomsFor(threadId).values, reply.generationId) { messageId ->
            messageGenerations[threadId to messageId]?.id
        }
        targets.forEach { atom ->
            changeSendAtom(threadId, atom.clientMessageId.value) { it?.markDeliveredIfQueued() }
        }
    }

    /**
     * 单条消息到展示行的映射。
     *
     * 流式期间只有末尾消息被替换，历史行按消息实例复用即可，不必每帧重建；
     * 带附件的行依赖多张外部展示状态 map，宁可重建也不能读到过期的附件视图。
     */
    private fun renderedTimelineEntry(
        message: com.openandroidintelligence.conversation.ports.TimelineMessage,
    ): TimelineEntry {
        val cancelled = isCancelledMessage(activeThreadId, message.generationId, message.id, message.clientMessageId?.value)
        val cacheable = message.parts.none {
            it is com.openandroidintelligence.conversation.model.MessagePart.Attachment
        }
        if (cacheable) {
            renderedEntryCache[message.id]
                ?.takeIf { it.message === message && it.cancelled == cancelled && it.entry.presentation == presentationOf(message) }
                ?.let { return it.entry }
        }
        val senderRole = ContextInjectionFilter.classifySender(message.sender)
        val isUserRole = senderRole == ContextInjectionFilter.SenderRole.USER
        val messageAttachments = message.parts.filterIsInstance<com.openandroidintelligence.conversation.model.MessagePart.Attachment>()
            .map { att ->
                val id = att.draftId.value
                val visible = activeThreadId?.let { historicalAttachments[historicalAttachmentKey(it, id)]?.attachment }?.let { cached ->
                    cached.copy(filename = att.filename.ifBlank { cached.filename }, mediaType = att.mediaType.ifBlank { cached.mediaType })
                } ?: run {
                    val d = _state.value.attachments.firstOrNull { it.id.value == id }
                    com.openandroidintelligence.conversation.model.TimelineAttachment(
                        draftId = id,
                        filename = d?.filename?.takeUnless { it.isBlank() } ?: att.filename,
                        mediaType = d?.mediaType?.takeUnless { it.isBlank() } ?: att.mediaType,
                        previewBytes = attachmentPreviews[id],
                    )
                }
                val presentation = activeThreadId?.let { mediaPresentation[historicalAttachmentKey(it,id)] }
                // 原图字节只在缓存里存在：缓存淘汰后必须回到 IDLE，
                // 不能让一条 READY 记录指向已经被清零的数组。
                val originalBytes = activeThreadId?.let { originalImages[historicalAttachmentKey(it, id)] }
                val originalState = when {
                    originalBytes != null -> OriginalImageState.READY
                    presentation?.originalState == OriginalImageState.LOADING ||
                        presentation?.originalState == OriginalImageState.FAILED -> presentation.originalState
                    else -> OriginalImageState.IDLE
                }
                val withOriginal = visible.copy(
                    originalBytes = originalBytes,
                    originalState = originalState,
                    originalError = presentation?.originalError,
                )
                if (presentation == null) withOriginal else withOriginal.copy(
                    savedOffline=presentation.localState == com.openandroidintelligence.conversation.model.AttachmentLocalState.SAVED,
                    localState=presentation.localState,localError=presentation.localError,
                    downloadState=presentation.downloadState,downloadError=presentation.downloadError)
            }
        val displayText = message.parts.joinToString("") { part ->
            when (part) {
                is com.openandroidintelligence.conversation.model.MessagePart.Text -> part.value
                is com.openandroidintelligence.conversation.model.MessagePart.Command -> part.rawText
                is com.openandroidintelligence.conversation.model.MessagePart.Attachment -> ""
            }
        }
        val isInternalOrHidden = ContextInjectionFilter.isNonConversationalMessage(
            sender = message.sender,
            isMeta = message.isMeta,
            visibility = message.visibility,
            messageType = message.messageType,
        )
        val entry = TimelineEntry(
            key = message.id,
            sender = ContextInjectionFilter.canonicalSender(message.sender),
            text = displayText,
            isUser = isUserRole,
            timestamp = message.timestamp,
            pendingAcceptance = message.state == "PENDING",
            batchGroupId = message.batchId,
            attachments = messageAttachments,
            isStreaming = message.state == "STREAMING",
            messageStatus = com.openandroidintelligence.conversation.ports.AgentMessageStatus.entries
                .firstOrNull { it.wireValue == message.state }
                ?.takeUnless { cancelled && it == com.openandroidintelligence.conversation.ports.AgentMessageStatus.FAILED },
            messageStatusErrorCode = message.errorCode?.takeUnless { cancelled }?.let { code ->
                com.openandroidintelligence.conversation.ports.AgentMessageErrorCode.entries
                    .firstOrNull { it.wireValue == code }
            },
            submissionFailureCode = message.localSubmissionFailure,
            clientMessageId = message.clientMessageId,
            generationId = message.generationId ?: activeThreadId?.let { tid ->
                messageGenerations[tid to message.id]?.id
                    ?: message.clientMessageId?.value?.let { cid -> messageGenerations[tid to cid]?.id }
            },
            executionSteps = message.executionSteps,
            localPlaceholder = message.localPlaceholder,
            presentation = presentationOf(message),
            reasoning = message.reasoning,
            timelineSteps = message.timelineSteps,
            orderSequence = message.orderSequence,
            isMeta = isInternalOrHidden,
            failure = message.failure.takeUnless { cancelled },
            failureDiagnostic = message.isFailureDiagnostic(),
        )
        if (cacheable) {
            renderedEntryCache[message.id] = RenderedTimelineEntry(message, cancelled, entry)
            while (renderedEntryCache.size > renderedEntryCacheLimit) {
                renderedEntryCache.remove(renderedEntryCache.keys.first())
            }
        }
        return entry
    }

    private fun failureRowIdentity(threadId: String, entry: TimelineEntry): String {
        val clientId = entry.clientMessageId?.value
        if (clientId != null && atomsFor(threadId)[clientId]?.delivery == MessageDeliveryMode.STEER) {
            return "client:$clientId"
        }
        val generationId = entry.generationId?.takeIf(String::isNotBlank)
            ?: clientId?.let { messageGenerations[threadId to it]?.id }
        return when {
            generationId != null -> "turn:$generationId"
            clientId != null -> "client:$clientId"
            else -> "row:${entry.key}"
        }
    }

    /** 在持久化诊断行尚未到达时，用已验证的回执或快照补足第一帧。 */
    private fun recordTurnFailure(
        threadId: String,
        generationId: String?,
        clientId: String?,
        failure: ConversationFailure?,
        errorCode: AgentMessageErrorCode? = null,
        occurredAt: Long = 0L,
        fromLiveEvent: Boolean = false,
    ) {
        val row = TimelineEntry(
            key = "turn-failure:$threadEpoch:$generationFactRevision",
            sender = "assistant",
            text = "",
            isUser = false,
            timestamp = occurredAt.takeIf { it > 0 } ?: mirrored.values.maxOfOrNull { it.timestamp } ?: 0L,
            pendingAcceptance = false,
            batchGroupId = null,
            messageStatusErrorCode = errorCode,
            clientMessageId = clientId?.let(::ClientMessageId),
            generationId = generationId,
            failure = failure,
            failureDiagnostic = true,
        )
        val key = threadId to failureRowIdentity(threadId, row)
        turnFailureRows[key] = turnFailureRows[key]?.let { mergeFailureRows(it, row) } ?: row
        if (fromLiveEvent && threadId == activeThreadId && openingHistoryEpoch == threadEpoch) {
            openingLiveFailureReceiptIds += key.second
        }
    }

    private fun mergeFailureRows(earlier: TimelineEntry, later: TimelineEntry): TimelineEntry {
        val previous = earlier.failure
        val incoming = later.failure
        val failure = when {
            incoming == null || incoming.origin == ConversationFailureOrigin.UNKNOWN -> previous ?: incoming
            previous == null || previous.origin != incoming.origin -> incoming
            else -> incoming.copy(
                code = incoming.code ?: previous.code,
                message = incoming.message ?: previous.message,
                reason = incoming.reason ?: previous.reason,
                details = incoming.details ?: previous.details,
                rawText = incoming.rawText ?: previous.rawText,
            )
        }
        return earlier.copy(
            failure = failure,
            messageStatusErrorCode = later.messageStatusErrorCode ?: earlier.messageStatusErrorCode,
            clientMessageId = earlier.clientMessageId ?: later.clientMessageId,
        )
    }

    private fun isSubmissionFailure(threadId: String, row: TimelineEntry, clients: Set<String>): Boolean {
        if (row.clientMessageId?.value in clients) return true
        val generationId = row.generationId ?: return false
        return clients.any { client ->
            atomsFor(threadId)[client]?.delivery != MessageDeliveryMode.STEER &&
                messageGenerations[threadId to client]?.id == generationId
        }
    }

    private fun withTurnFailures(
        threadId: String,
        entries: List<TimelineEntry>,
        submissionClients: Set<String>?,
    ): List<TimelineEntry> {
        val failures = linkedMapOf<String, TimelineEntry>()
        fun include(row: TimelineEntry) {
            if (row.generationId?.let { threadId to it in cancelledGenerations } == true) return
            val identity = failureRowIdentity(threadId, row)
            failures[identity] = failures[identity]?.let { mergeFailureRows(it, row) } ?: row
        }
        val bodyRows = entries.mapNotNull { row ->
            if (row.failureDiagnostic) {
                include(row)
                return@mapNotNull null
            }
            val failed = row.failure != null ||
                (row.isUser && row.messageStatus == AgentMessageStatus.FAILED && row.submissionFailureCode == null)
            if (!failed) return@mapNotNull row
            include(row)
            // 使用独立行展示，正文及其发送、重试、复制入口保持原身份。
            row.copy(failure = row.failure ?: ConversationFailure(ConversationFailureOrigin.UNKNOWN))
        }
        turnFailureRows.forEach { (key, row) ->
            if (key.first != threadId) return@forEach
            if (submissionClients == null || key.second in openingLiveFailureReceiptIds ||
                isSubmissionFailure(threadId, row, submissionClients)
            ) include(row)
        }
        if (failures.isEmpty()) return bodyRows
        val diagnosticRows = failures.map { (identity, row) ->
            TimelineEntry(
                key = "failure:$identity", sender = "assistant", text = "", isUser = false,
                timestamp = row.timestamp, pendingAcceptance = false, batchGroupId = null,
                messageStatusErrorCode = row.messageStatusErrorCode, failure = row.failure,
                clientMessageId = row.clientMessageId, generationId = row.generationId, failureDiagnostic = true,
                orderSequence = row.orderSequence,
            )
        }
        // 独立行放在同轮最后一条消息之后；没有消息时按回执时间插入。
        val insertAfter = diagnosticRows.groupBy { diagnostic ->
            bodyRows.indexOfLast { row -> "failure:${failureRowIdentity(threadId, row)}" == diagnostic.key }
                .takeIf { it >= 0 } ?: bodyRows.indexOfLast { it.timestamp <= diagnostic.timestamp }
        }
        return buildList {
            addAll(insertAfter[-1].orEmpty())
            bodyRows.forEachIndexed { index, row ->
                add(row)
                addAll(insertAfter[index].orEmpty())
            }
        }
    }

    private fun renderTimeline(
        pendingBatch: List<TimelineEntry> = _state.value.pendingBatch,
        pendingDeliveries: List<com.openandroidintelligence.conversation.ports.PendingDelivery> = _state.value.pendingDeliveries,
        submissionClients: Set<String>? = null,
    ): List<TimelineEntry> {
        val atoms = activeThreadId?.let(::atomsFor).orEmpty()
        val activeAtoms = submissionClients?.mapNotNull(atoms::get) ?: atoms.values.toList()
        val messageFacts = if (submissionClients == null) {
            streamPresentations.keys.retainAll(mirrored.keys)
            mirrored.values.toList()
        } else {
            activeAtoms.mapNotNull { atom -> atom.messageId?.let(mirrored::get) }
                .filter { it.sender == "user" && it.clientMessageId?.value in submissionClients } +
                openingLiveFailureMessageIds.mapNotNull(mirrored::get).filter { it.isFailureDiagnostic() }
        }
        val mergedMessages = ContextInjectionFilter.projectTimeline(mergeLocalSendAtoms(messageFacts, activeAtoms))
            .map { it.withoutReturnedAttachments(atoms[it.clientMessageId?.value]) }
        val queuedClientIds = pendingDeliveries.map { it.clientMessageId.value }.toSet()
        val mirroredEntries = mergedMessages.filterNot {
            it.isDeleted || (it.clientMessageId?.value in queuedClientIds && !it.isFailureDiagnostic())
        }.map(::renderedTimelineEntry).filterNot { entry ->
            if (entry.failureDiagnostic) return@filterNot false
            ContextInjectionFilter.shouldDropMessage(
                text = entry.text,
                hasAttachments = entry.attachments.isNotEmpty(),
                hasSteps = entry.executionSteps.isNotEmpty() ||
                    entry.timelineSteps.any { it is ExecutionTimelineStep.ToolCallStep },
                hasReasoning = entry.reasoning.isNotEmpty() ||
                    entry.timelineSteps.any { it is ExecutionTimelineStep.ThinkingStep },
                isMeta = entry.isMeta,
                sender = entry.sender,
                isLocalSyntheticHint = entry.approval != null || entry.systemThreadId != null || entry.executionFact,
            )
        }

        val mirroredKeys = mergedMessages.map { it.id }.toSet()
        val mirroredClientIds = mergedMessages.mapNotNull { it.clientMessageId?.value }.toSet()
        val settledAndDeletedClientIds = settledClientIds(activeThreadId, messages = messageFacts, atoms = activeAtoms)
        val recoveredRows = recoveredAttachmentSubmissions[activeThreadId]?.takeIf {
            submissionClients == null || it.clientMessageId in submissionClients
        }?.let { submission ->
            if (submission.clientMessageId in mirroredClientIds || submission.clientMessageId in settledAndDeletedClientIds) emptyList()
            else listOf(TimelineEntry("local_${submission.clientMessageId}","user",
                submission.text,
                true,0L,true,null,
                clientMessageId=ClientMessageId(submission.clientMessageId),localPlaceholder=true,
                attachments=submission.attachmentIds.map { id ->
                    val draft=attachmentCoordinator?.restoredDrafts()?.firstOrNull { it.id.value == id }
                    com.openandroidintelligence.conversation.model.TimelineAttachment(id,draft?.filename.orEmpty(),
                        draft?.mediaType.orEmpty(),previewBytes=attachmentPreviews[id])
                }))
        }.orEmpty()
        val pending = submissionClients?.let { clients -> pendingBatch.filter { it.clientMessageId?.value in clients } } ?: pendingBatch
        val unconfirmedPending = (pending + recoveredRows).distinctBy { it.key }.filterNot { entry ->
            val rawClientId = entry.key.removePrefix("local_")
            mirroredKeys.contains(entry.key) ||
                mirroredKeys.contains(rawClientId) ||
                mirroredClientIds.contains(rawClientId) ||
                rawClientId in settledAndDeletedClientIds
        }

        val rawList = stabilizeTurnOrder(
            (mirroredEntries + unconfirmedPending).sortedWith(
                compareBy<TimelineEntry>(
                    { entry -> if (entry.timestamp > 0L) entry.timestamp else Long.MAX_VALUE },
                    { entry -> entry.orderSequence ?: Long.MAX_VALUE },
                ),
            ),
        )
        // 诊断不参加正文去重或助手执行段合并。
        val bodyRows = deduplicateTimelineEntries(rawList.filterNot { it.failureDiagnostic }, authoritativeMessageIds)
        val rendered = activeThreadId?.let { threadId ->
            withTurnFailures(threadId, bodyRows + rawList.filter { it.failureDiagnostic }, submissionClients)
        } ?: bodyRows
        if (submissionClients != null) return ensureUniqueKeys(rendered)
        // Inserted after the message rules: an approval is a request, not
        // content, so the folding and pruning above must never touch it. Each
        // card still takes the place its own timestamp earned, so it reads where
        // it happened rather than trailing the whole conversation.
        val withCards = insertApprovalRows(insertNativeExecutionRows(rendered), approvalRowsForActiveThread())
        // A receipt is navigation, not content, for the same reason.
        val receiptRow = activeThreadId?.let(::creationReceiptRow) ?: return ensureUniqueKeys(withCards)
        return ensureUniqueKeys(withCards + receiptRow)
    }

    private fun insertNativeExecutionRows(entries: List<TimelineEntry>): List<TimelineEntry> {
        val threadId = activeThreadId ?: return entries
        val tracker = repository as? com.openandroidintelligence.conversation.ports.GenerationTracker
        val historicalTerminals = entries.asSequence().filter { entry ->
            entry.isUser && entry.generationId != null &&
                entry.clientMessageId?.value?.let { atomsFor(threadId)[it]?.delivery } !=
                com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER
        }.mapNotNull { entry ->
            val terminal = when (entry.messageStatus) {
                com.openandroidintelligence.conversation.ports.AgentMessageStatus.COMPLETED -> GenerationState.COMPLETED
                com.openandroidintelligence.conversation.ports.AgentMessageStatus.FAILED -> GenerationState.FAILED
                else -> null
            }
            terminal?.let { requireNotNull(entry.generationId) to it }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, states) -> states.distinct().singleOrNull() }
        fun taskState(generationId: String): GenerationState? = when {
            threadId to generationId in cancelledGenerations -> GenerationState.CANCELLED
            threadId to generationId in finishedGenerations -> finishedGenerations[threadId to generationId]
            historicalTerminals[generationId] != null -> historicalTerminals[generationId]
            tracker?.generationId?.value == generationId -> tracker.generationState?.value
            else -> null
        }
        fun isTerminalState(state: GenerationState?): Boolean =
            state == GenerationState.COMPLETED || state == GenerationState.FAILED || state == GenerationState.CANCELLED
        fun visibleSteps(generationId: String, steps: List<NativeExecutionStep>): List<NativeExecutionStep> =
            if (isTerminalState(taskState(generationId))) steps.map { step ->
                if (step.status == NativeExecutionStatus.RUNNING) step.copy(status = NativeExecutionStatus.UNKNOWN) else step
            } else steps
        fun mergeStepUpdate(old: NativeExecutionStep, incoming: NativeExecutionStep?): NativeExecutionStep =
            old.applyNewerSnapshot(incoming)
        fun generationsCompatibleForStep(
            entryGen: String?,
            factGen: String,
            step: NativeExecutionStep,
            entryKey: String,
        ): Boolean {
            if (entryGen == factGen) return true
            if (!step.sourceMessageId.isNullOrBlank() && step.sourceMessageId == entryKey) return true
            if (entryGen == null) return true
            return com.openandroidintelligence.conversation.model.ToolCallPairing.isProvisionalGenerationId(entryGen) ||
                com.openandroidintelligence.conversation.model.ToolCallPairing.isProvisionalGenerationId(factGen)
        }
        val result = entries.map { entry ->
            if (entry.failureDiagnostic) return@map entry
            val generationId = entry.generationId
            val hasEmbeddedTools = entry.hasExecutionSteps
            if (hasEmbeddedTools) {
                val updates = linkedMapOf<String, NativeExecutionStep>()
                executionFacts.forEach { (factIdentity, facts) ->
                    if (factIdentity.first != threadId) return@forEach
                    val factGen = factIdentity.second
                    facts.steps.forEach { step ->
                        if (generationsCompatibleForStep(generationId, factGen, step, entry.key)) {
                            val cleanId = canonicalStepId(step.stepId)
                            val normalizedStep = if (step.stepId == cleanId) step else step.copy(stepId = cleanId)
                            updates[cleanId] = updates[cleanId]?.applyNewerSnapshot(normalizedStep) ?: normalizedStep
                        }
                    }
                }
                val resolvedState = generationId?.let(::taskState)
                val terminal = isTerminalState(resolvedState)
                val mergedExec = if (generationId != null) {
                    visibleSteps(
                        generationId,
                        entry.executionSteps.map { old -> mergeStepUpdate(old, updates[canonicalStepId(old.stepId)]) },
                    )
                } else {
                    entry.executionSteps.map { old -> mergeStepUpdate(old, updates[canonicalStepId(old.stepId)]) }
                }
                val mergedTimeline = entry.timelineSteps.map { step ->
                    when (step) {
                        is ExecutionTimelineStep.ThinkingStep -> step
                        is ExecutionTimelineStep.ToolCallStep -> {
                            val updated = mergeStepUpdate(step.step, updates[canonicalStepId(step.stepId)])
                            val settled = if (terminal && updated.status == NativeExecutionStatus.RUNNING) {
                                updated.copy(status = NativeExecutionStatus.UNKNOWN)
                            } else updated
                            step.copy(step = settled)
                        }
                    }
                }
                entry.copy(
                    executionSteps = mergedExec,
                    timelineSteps = mergedTimeline,
                    executionGenerationState = resolvedState,
                )
            } else if (generationId != null && !entry.isUser) {
                // 普通正文仅补明确终态；稳定投影继续复用同一实例，不能让每帧追加重建历史。
                val terminal = taskState(generationId)?.takeIf(::isTerminalState)
                if (entry.executionGenerationState == terminal) entry else {
                    val projected = entry.copy(executionGenerationState = terminal)
                    renderedEntryCache[entry.key]?.takeIf { it.entry === entry }?.let { cached ->
                        renderedEntryCache[entry.key] = cached.copy(entry = projected)
                    }
                    projected
                }
            } else entry
        }.toMutableList()

        fun buildFactEntry(
            key: String,
            generationId: String,
            steps: List<NativeExecutionStep>,
            facts: NativeExecutionFacts,
            timestamp: Long,
            terminal: Boolean,
            clientId: ClientMessageId? = null,
        ): TimelineEntry {
            val visible = visibleSteps(generationId, steps)
            return TimelineEntry(
                key = key,
                sender = "system",
                text = "",
                isUser = false,
                timestamp = timestamp,
                pendingAcceptance = false,
                batchGroupId = null,
                generationId = generationId,
                clientMessageId = clientId,
                executionSteps = visible,
                executionFact = true,
                presentation = StreamPresentationMetadata(StreamPresentationOrigin.SNAPSHOT, facts.revision,
                    facts.presentationOrigins),
                isStreaming = !terminal && visible.any { it.status == NativeExecutionStatus.RUNNING },
                executionGenerationState = taskState(generationId),
                timelineSteps = visible.mapIndexed { idx, step ->
                    ExecutionTimelineStep.ToolCallStep(step = step, bodyOffset = 0, orderIndex = idx)
                },
                orderSequence = visible.firstOrNull()?.orderSequence,
            )
        }

        fun entryHasThought(entry: TimelineEntry): Boolean =
            entry.hasReasoningSteps || entry.text.contains("<think", ignoreCase = true)

        executionFacts.forEach { (identity, facts) ->
            val (conversationId, generationId) = identity
            if (conversationId != threadId || facts.steps.isEmpty()) return@forEach
            val terminal = isTerminalState(taskState(generationId))
            val missing = facts.steps.filterNot { step ->
                val cleanStepId = canonicalStepId(step.stepId)
                result.any { entry ->
                    generationsCompatibleForStep(entry.generationId, generationId, step, entry.key) &&
                        (entry.executionSteps.any { canonicalStepId(it.stepId) == cleanStepId } ||
                            entry.timelineSteps.any { it is ExecutionTimelineStep.ToolCallStep && canonicalStepId(it.stepId) == cleanStepId })
                }
            }
            // 有宿主来源的步骤按其真实消息位置插入；缺源行时限定在当前回合窗口内，防止跨轮插队。
            val bySource = missing.filter { !it.sourceMessageId.isNullOrBlank() }.groupBy { requireNotNull(it.sourceMessageId) }
            bySource.forEach { (sourceId, steps) ->
                val sourceIndex = result.indexOfFirst { it.key == sourceId && it.generationId == generationId && !it.isUser }
                val occurredAt = steps.mapNotNull { it.occurredAt }.firstOrNull()
                val orderSeq = steps.mapNotNull { it.orderSequence }.minOrNull()
                if (sourceIndex < 0 && occurredAt == null && orderSeq == null) return@forEach
                val sourceAnchors = result.withIndex().filter { (_, entry) ->
                    entry.isUser && (facts.userMessageId != null && entry.key == facts.userMessageId ||
                        facts.clientMessageId != null && entry.clientMessageId?.value == facts.clientMessageId)
                }
                val sourceSingleAnchor = sourceAnchors.singleOrNull()
                val sourceFirstAssistant = result.indexOfFirst { !it.executionFact && !it.isUser && it.generationId == generationId }
                val searchStart = sourceSingleAnchor?.index?.plus(1) ?: sourceFirstAssistant.takeIf { it >= 0 } ?: 0
                val searchEnd = if (sourceSingleAnchor != null || sourceFirstAssistant >= 0) {
                    ((searchStart until result.size).firstOrNull { idx ->
                        result[idx].isUser && result[idx].generationId != generationId
                    }) ?: result.size
                } else {
                    result.size
                }
                val index = when {
                    sourceIndex >= 0 -> sourceIndex
                    orderSeq != null -> {
                        (searchStart until searchEnd).firstOrNull { idx ->
                            val existing = result[idx]
                            existing.orderSequence?.let { it > orderSeq } == true ||
                                (existing.orderSequence == null && occurredAt != null && existing.timestamp > occurredAt)
                        } ?: searchEnd
                    }
                    else -> {
                        val targetTime = requireNotNull(occurredAt)
                        (searchStart until searchEnd).firstOrNull { idx ->
                            result[idx].timestamp > targetTime
                        } ?: searchEnd
                    }
                }
                result.add(
                    index,
                    buildFactEntry(
                        key = "execution-fact:$generationId:$sourceId",
                        facts = facts,
                        generationId = generationId,
                        steps = steps,
                        timestamp = occurredAt ?: result.getOrNull(sourceIndex)?.timestamp ?: facts.occurredAt,
                        terminal = terminal,
                    ),
                )
            }
            // 无 sourceMessageId 的步骤（含 Codex/Harness 实时工具事件）：
            // 按步骤自身的协议 orderSequence、到达序或发生时间精确穿插在同回合思考与正文之间，禁止整包插队到思考上方。
            val legacy = missing.filter { it.sourceMessageId.isNullOrBlank() }
            if (legacy.isEmpty()) return@forEach
            val refreshedAnchors = result.withIndex().filter { (_, entry) ->
                entry.isUser && (facts.userMessageId != null && entry.key == facts.userMessageId ||
                    facts.clientMessageId != null && entry.clientMessageId?.value == facts.clientMessageId)
            }
            if (refreshedAnchors.size > 1) return@forEach
            val anchor = refreshedAnchors.singleOrNull()
            val messageIndex = result.indexOfFirst { !it.executionFact && !it.isUser && it.generationId == generationId }
            val hasExplicitOrdering = legacy.any { it.orderSequence != null || (it.occurredAt ?: 0L) > 0L }
            // 无消息锚点的活动轮也可展示已排序的调用。旧轮必须有自己的消息锚点。
            val activeTail = tracker?.generationId?.value == generationId &&
                taskState(generationId) in setOf(GenerationState.RUNNING, GenerationState.QUEUED, GenerationState.CANCEL_REQUESTED)
            val minIndex = anchor?.index?.plus(1) ?: messageIndex.takeIf { it >= 0 }
                ?: (result.indexOfLast { it.generationId != generationId } + 1).takeIf { activeTail && hasExplicitOrdering }
                ?: return@forEach
            val maxIndex = ((minIndex until result.size).firstOrNull { idx ->
                result[idx].isUser && result[idx].generationId != generationId
            }) ?: result.size
            val hasThoughtsInWindow = (minIndex until maxIndex).any { idx ->
                val e = result[idx]
                !e.isUser && entryHasThought(e)
            }
            val clientId = facts.clientMessageId?.let { runCatching { ClientMessageId(it) }.getOrNull() }

            if (!hasExplicitOrdering && !hasThoughtsInWindow) {
                var index = minIndex
                while (index < maxIndex && result[index].executionFact) index++
                result.add(
                    index,
                    buildFactEntry(
                        key = "execution-fact:$generationId",
                        facts = facts,
                        generationId = generationId,
                        steps = legacy,
                        timestamp = anchor?.value?.timestamp ?: result.getOrNull(messageIndex)?.timestamp ?: facts.occurredAt,
                        terminal = terminal,
                        clientId = clientId,
                    ),
                )
                return@forEach
            }

            val orderedLegacy = legacy.sortedWith(
                compareBy<NativeExecutionStep>(
                    { it.orderSequence ?: Long.MAX_VALUE },
                    { executionStepArrivalOrder[Triple(threadId, generationId, canonicalStepId(it.stepId))] ?: Long.MAX_VALUE },
                    { it.occurredAt ?: Long.MAX_VALUE },
                ),
            )
            // 按步骤精确计算每个步骤落在当前窗口内的槽位，相邻同槽位合并为一个执行事实条目。
            val groupedBySlot = linkedMapOf<Int, MutableList<NativeExecutionStep>>()
            orderedLegacy.forEach { step ->
                val stepSeq = step.orderSequence
                val stepArrival = executionStepArrivalOrder[Triple(threadId, generationId, canonicalStepId(step.stepId))]
                val stepTime = step.occurredAt?.takeIf { it > 0L }
                var slot = maxIndex
                for (idx in minIndex until maxIndex) {
                    val existing = result[idx]
                    val existingSeq = existing.orderSequence
                    val existingArrival = mirroredArrivalOrder[threadId to existing.key]
                    val existingIsAfter = if (existing.isUser) {
                        when {
                            stepSeq != null && existingSeq != null && existingSeq != stepSeq -> existingSeq > stepSeq
                            stepTime != null && existing.timestamp > 0L && existing.timestamp != stepTime -> existing.timestamp > stepTime
                            stepArrival != null && existingArrival != null -> existingArrival > stepArrival
                            else -> false
                        }
                    } else {
                        when {
                            stepSeq != null && existingSeq != null && existingSeq != stepSeq -> existingSeq > stepSeq
                            stepSeq == null && stepArrival != null && existingArrival != null && existingArrival != stepArrival ->
                                existingArrival > stepArrival
                            stepTime != null && existing.timestamp > 0L && existing.timestamp != stepTime -> existing.timestamp > stepTime
                            stepArrival != null && existingArrival != null -> existingArrival > stepArrival
                            else -> false
                        }
                    }
                    if (existingIsAfter) {
                        slot = idx
                        break
                    }
                }
                groupedBySlot.getOrPut(slot) { mutableListOf() }.add(step)
            }
            // 从大槽位往小槽位插入，保证前面计算的下标不受后续插入偏移影响；固定以首步 stepId 作为稳定 factKey。
            groupedBySlot.entries.sortedByDescending { it.key }.forEach { (slot, groupSteps) ->
                val first = groupSteps.first()
                val factKey = "execution-fact:$generationId:${first.stepId}"
                val factTimestamp = first.occurredAt?.takeIf { it > 0L }
                    ?: anchor?.value?.timestamp
                    ?: result.getOrNull(messageIndex)?.timestamp
                    ?: facts.occurredAt
                result.add(
                    slot,
                    buildFactEntry(
                        key = factKey,
                        facts = facts,
                        generationId = generationId,
                        steps = groupSteps,
                        timestamp = factTimestamp,
                        terminal = terminal,
                        clientId = clientId,
                    ),
                )
            }
        }
        return result
    }

    /**
     * 展示列表的 key 必须唯一，否则 LazyColumn 会在测量阶段直接抛
     * `IllegalArgumentException: Key ... was already used` 把进程带走。
     * 这里只做最后一道保险：正常路径上重复行应已在合并/去重阶段消除。
     */
    private fun ensureUniqueKeys(entries: List<TimelineEntry>): List<TimelineEntry> {
        if (entries.size <= 1) return entries
        val seen = HashSet<String>(entries.size)
        val dropped = LinkedHashSet<String>()
        val result = entries.filter { entry ->
            if (seen.add(entry.key)) true else { dropped += entry.key; false }
        }
        if (dropped.isNotEmpty()) {
            GatewayLog.w("OaiWorkbench", "dropped duplicate timeline keys=${dropped.toList()}")
        }
        return result
    }

    /**
     * Places approval rows among the messages without reordering the messages.
     *
     * Sorting the whole list again would let a card change the order the message
     * rules just decided, so cards are dropped into the gap their own timestamp
     * falls in and everything else keeps its place.
     */
    private fun insertApprovalRows(
        rendered: List<TimelineEntry>,
        cards: List<TimelineEntry>,
    ): List<TimelineEntry> {
        if (cards.isEmpty()) return rendered
        val result = rendered.toMutableList()
        for (card in cards) {
            val index = result.indexOfFirst { existing ->
                existing.timestamp > 0L && existing.timestamp > card.timestamp
            }
            if (index < 0) result.add(card) else result.add(index, card)
        }
        return result
    }

    private fun threadTitleOf(threadId: String): String = _state.value.threadTitle(threadId)

    /**
     * True when this event has not been applied yet.
     *
     * A blank id carries no identity to deduplicate on, so it is always
     * applied; dropping it would lose the frame entirely.
     */
    private fun markEventHandled(eventId: String): Boolean {
        if (eventId.isBlank()) return true
        if (!handledEventIds.add(eventId)) return false
        if (handledEventIds.size > MAX_HANDLED_EVENT_IDS) {
            val iterator = handledEventIds.iterator()
            repeat(MAX_HANDLED_EVENT_IDS / 2) {
                if (iterator.hasNext()) {
                    iterator.next()
                    iterator.remove()
                }
            }
        }
        return true
    }

    private fun persistCheckpoint() {
        val store=persistence ?: return
        if (closed) return
        val checkpoint = buildCheckpoint()
        if (checkpointAlreadyRequested(checkpoint)) return
        pendingCheckpoint = checkpoint
        if (checkpointJob?.isActive == true) return
        checkpointJob = workScope.launch(start=kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            var writingCheckpoint: WorkbenchCheckpoint? = null
            var writingAttempt = checkpointAttempt
            try {
                while (true) {
                    val next = pendingCheckpoint ?: break
                    pendingCheckpoint = null
                    writingCheckpoint = next
                    writingAttempt = ++checkpointAttempt
                    writeCheckpoint(store, next)
                    savedCheckpoint = next
                    writingCheckpoint = null
                }
                finishCheckpointWrite(writingAttempt)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                recordCheckpointWriteFailure(failure, writingAttempt, writingCheckpoint)
            }
        }
    }

    private fun checkpointAlreadyRequested(checkpoint: WorkbenchCheckpoint): Boolean =
        if (checkpointJob?.isActive == true) checkpoint == pendingCheckpoint
        else checkpoint == savedCheckpoint && checkpointFailure == null

    private suspend fun writeCheckpoint(store: WorkbenchPersistence, checkpoint: WorkbenchCheckpoint) =
        withContext(persistenceDispatcher) {
            val durable = store as? AwaitableWorkbenchPersistence
            if (durable != null) durable.saveCheckpoint(checkpoint) else store.save(checkpoint)
        }

    private fun recordCheckpointWriteFailure(failure: Exception, attempt: Long, checkpoint: WorkbenchCheckpoint?) {
        checkpointFailure = failure
        recordPersistenceFailure(PersistenceFailurePhase.CHECKPOINT_WRITE, failure)
        val notice = "LOCAL_SAVE_FAILED:${errorCodeOf(failure)}"
        checkpointFailureNotice = CheckpointFailureNotice(notice, attempt, checkpoint?.draftVersion ?: 0L, failure)
        _state.update { it.copy(notice = notice) }
    }

    private fun finishCheckpointWrite(writingAttempt: Long) {
        checkpointFailure = null
        if (persistenceFailureDiagnostics.remove(PersistenceFailurePhase.CHECKPOINT_WRITE) != null) {
            GatewayLog.d("OaiPersistence", "phase=CHECKPOINT_WRITE result=recovered code=LOCAL_PERSISTENCE_RECOVERED")
        }
        checkpointFailureNotice?.let { failedNotice ->
            // checkpoint 包含所有会话草稿；切换后的新快照也能恢复旧会话，不能只比较当前 threadId。
            val recovered = writingAttempt > failedNotice.attempt &&
                savedCheckpoint?.let { it.draftVersion >= failedNotice.draftVersion } == true
            if (recovered) {
                _state.update { current ->
                    if (current.notice == failedNotice.value) current.copy(notice = null) else current
                }
                checkpointFailureNotice = null
            }
        }
    }

    private fun buildCheckpoint(): WorkbenchCheckpoint {
        val ui = _state.value
        rememberComposerDraft()
        val pending = pendingSubmission ?: failedSubmission
        // 只保留尚未被用户替换的单份旧草稿；明确编辑或选择会话后沿用原保存语义。
        val deferred = retainedDeferredDraft(ui)
        return WorkbenchCheckpoint((ui.threads as? Loadable.Ready)?.value.orEmpty(),
            deferred?.threadId ?: activeThreadId, deferred?.title ?: ui.activeThreadTitle,
            deferred?.messages ?: mirrored.values.toList(), deferred?.revisions ?: mirroredRevisions.toMap(),
            deferred?.draft ?: ui.draft, deferred?.draftRevision ?: draftRevision,
            checkpointAttachments(deferred?.attachments ?: ui.attachments, pending),
            pending?.let(DraftSubmission::toSavedSubmission),
            userRenamedThreads.toSet(), handledEventIds + committingEventIds, frozenBatches.values.toList()+collectingUnits.values.groupBy { it.first }.map { (id,units) -> SavedBatch("collecting",id,units.map { it.second },false) },
            organization=ui.organization, threadsHydrated=ui.threads.isTimelinePublished(),
            threadsSnapshotRevision=threadsSnapshotRevision, deletedThreadIds=deletedThreads.toSet(),
            cancellations=cancelledGenerations.map { SavedCancellation(it.first,it.second) },
            messageGenerations=messageGenerations.map { (key,value) -> SavedMessageGeneration(key.first,key.second,value.id,value.revision) },
            pendingFolderAssignments=pendingFolderAssignments.map { SavedFolderAssignment(it.key,it.value) },
            pendingConversationCreation=unconfirmedConversationCreation?.saved(),
            draftExplicit=deferred?.draftExplicit ?: true,draftVersion=ui.draftVersion,
            composerDrafts=composerDrafts.values.toList(),
            pendingSubmissions=savedPendingSubmissions(),
            localRecoveryDrafts = localSendRecovery.savedDrafts(scopeFactory()))
    }

    private fun savedPendingSubmissions(): List<SavedSubmission> =
        (waitingAttachmentSubmissions.values.map { it.submission } + recoveredAttachmentSubmissions.values)
            .distinctBy { it.clientMessageId }.mapNotNull(DraftSubmission::toSavedSubmission)

    private fun retainedDeferredDraft(ui: WorkbenchUiState): WorkbenchCheckpoint? =
        deferredThreadCheckpoint?.takeIf { canKeepDeferredDraft(ui, it) }.also { deferredThreadCheckpoint = it }

    private fun canKeepDeferredDraft(ui: WorkbenchUiState, checkpoint: WorkbenchCheckpoint): Boolean =
        activeThreadId == null && ui.draft.isEmpty() && ui.attachments.isEmpty() && checkpoint.threadId !in deletedThreads

    private fun checkpointAttachments(attachments: List<AttachmentDraft>, pending: DraftSubmission?): List<AttachmentDraft> =
        if (pending?.voiceAttempt == null) attachments else attachments.withoutAttachmentIds(pending.attachmentIds)

    /** 发送、事件确认和结束账号前必须等待真实提交，错误交给调用方处理。 */
    suspend fun flushPendingPersistence() = persistenceLifecycleMutex.withLock {
        currentCoroutineContext().ensureActive()
        retirementFailure?.let { throw it }
        if (!persistenceRetired) flushOpenPersistence()
    }

    private suspend fun flushOpenPersistence() {
        currentCoroutineContext().ensureActive()
        if (persistence==null) return
        persistCheckpoint()
        val saving = checkpointJob
        saving?.join()
        // join observes completion, not success. A parent-cancelled writer may
        // have exited before the checkpoint reached disk.
        if (saving?.isCancelled == true) throw java.io.IOException("LOCAL_SAVE_INTERRUPTED")
        checkpointFailure?.let { throw it }
        withContext(persistenceDispatcher) { (persistence as? AwaitableWorkbenchPersistence)?.flush() }
    }

    /** Apply a freshly rebuilt baseline while preserving an unsent local draft. */
    fun onMirrorRebuilt() {
        sendAtomsEpoch++
        timelineSnapshots.clear()
        historyWindow.reset()
        openingHistoryEpoch = threadEpoch.takeIf { activeThreadId != null }
        unverifiedRecentHistoryEpoch = openingHistoryEpoch
        openingPresentationIdentities.clear()
        openingSubmissionClients.clear()
        openingLiveFailureMessageIds.clear()
        openingLiveFailureReceiptIds.clear()
        handledEventIds.clear(); mirrored.clear(); mirroredArrivalOrder.clear(); streamPresentations.clear(); executionFacts.clear(); turnFileChanges.clear(); provisionalGenerationAliases.clear(); executionStepArrivalOrder.clear(); renderedEntryCache.clear(); mirroredRevisions.clear(); sendAtomsByThread.clear(); turnFailureRows.clear()
        update { it.copy(historyHydrated=activeThreadId==null,timeline=if(activeThreadId==null) it.timeline else Loadable.Loading) }
        refreshThreads(); activeThreadId?.let(::reloadTimeline)
    }

    private fun update(transform: (WorkbenchUiState) -> WorkbenchUiState) {
        if (closed) return
        _state.update { current -> stateForPublication(current, transform(current)) }
        persistCheckpoint()
    }

    private fun stateForPublication(current: WorkbenchUiState, candidate: WorkbenchUiState): WorkbenchUiState {
        val opening = openingHistoryEpoch == threadEpoch && candidate.activeThreadId == activeThreadId
        val openingRows = openingRowsFor(candidate, opening)
        val transformed = candidate.retainingOpeningTimeline(current, opening)
            .withStaticIncompleteHistory(showingIncompleteHistoryFallback) { messageId ->
                streamPresentations[messageId]?.receivedLiveUpdate == true
            }.withHistoryWindowPublication()
        if (transformed.startsPublishingTimeline(current)) rememberOpeningPresentation(transformed)
        val nextDraftEpoch = transformed.nextDraftEpoch(current, userDraftUpdate)
        val recoverable = hasRecoverableSubmissions(transformed.activeThreadId)
        val unknownOutcome = hasUnknownSubmissionOutcome(transformed.activeThreadId)
        val nextDraftVersion = transformed.nextDraftVersion(current, nextDraftEpoch, draftRevision)
        val catalog = if (transformed.activeThreadId != current.activeThreadId) Loadable.Idle else transformed.catalog
        val nextPendingFolders = reuseIfEqual(current.pendingFolderAssignments, pendingFolderAssignments) { it.toMap() }
        val stableBusyThreadIds = reuseIfEqual(
            current.busyThreadIds,
            managementBusyThreadIds(transformed) + externalBusyThreadIds(),
        )
        val recentLiveDiffs = turnFileChanges.recentLiveGenerationIds(transformed.activeThreadId)
        val next = transformed.copy(
            agentQuestions = questionCardsForPublication(current, transformed),
            draftEpoch = nextDraftEpoch,
            draftVersion = nextDraftVersion,
            submittedAttachmentIds = reuseIfEqual(current.submittedAttachmentIds, submittedAttachmentIds()),
            waitingAttachmentErrorIds = waitingAttachmentErrorIds(transformed.activeThreadId),
            catalog = catalog,
            openingSubmissionRows = reuseIfEqual(current.openingSubmissionRows, openingRows),
            turnFileChangesByGeneration = reuseIfEqual(
                current.turnFileChangesByGeneration,
                turnFileChanges.project(transformed.activeThreadId, recentLiveDiffs),
            ),
            recentLiveTurnFileChangeGenerationIds = recentLiveDiffs,
            isOnline = allowSending && remoteConversationOnline,
            sendSupported = remoteSendSupported,
            localSendRecoveryActive = !remoteConversationOnline && localSendRecovery.isActive,
            recoveryFailures = localSendRecovery.failures(scopeFactory(), transformed.activeThreadId),
            pendingFolderAssignments = nextPendingFolders,
            hasRecoverableSubmissions = recoverable,
            hasUnknownSubmissionOutcome = unknownOutcome,
            conversationManagementSupported = supportsConversationManagement,
            conversationDeleteSupported = supportsConversationDelete && remoteConversationOnline,
            conversationArchiveSupported = supportsConversationArchive && remoteConversationOnline,
            conversationUnarchiveSupported = supportsConversationUnarchive && remoteConversationOnline,
            conversationRenameSupported = supportsConversationRename && remoteConversationOnline,
            organizationStoredLocally = organizationStoredLocally,
            generationSnapshot = transformed.generationSnapshot?.takeIf { it.conversationId == transformed.activeThreadId },
            busyThreadIds = stableBusyThreadIds,
        )
        return next.withApprovalSupport(supportsApprovalCards)
    }

    private fun WorkbenchUiState.withHistoryWindowPublication(): WorkbenchUiState = copy(
        timelineDataSource = publishedTimelineSource(),
        historyWindow = this@WorkbenchController.historyWindow.uiState(!retiring && activeThreadId != null && timeline.isTimelinePublished()),
    )

    private fun waitingAttachmentErrorIds(threadId: String?): Set<String> = waitingUploadErrors(
        threadId, waitingAttachmentSubmissions.values.map { it.submission.conversationId to it.attachments.values },
    )

    private fun questionCardsForPublication(current: WorkbenchUiState, next: WorkbenchUiState): List<AgentQuestionCard> {
        val sameTarget = next.activeThreadId == current.activeThreadId && next.timelineRequestEpoch == current.timelineRequestEpoch
        return if (sameTarget && !retiring) next.agentQuestions else emptyList()
    }

    private fun openingRowsFor(candidate: WorkbenchUiState, opening: Boolean): List<TimelineEntry> {
        // 首屏只提前发布本次发送和已校验的实时诊断，完整历史继续等待补齐。
        val hasOpeningRows = openingSubmissionClients.isNotEmpty() ||
            openingLiveFailureMessageIds.isNotEmpty() || openingLiveFailureReceiptIds.isNotEmpty()
        if (!opening || !hasOpeningRows) return emptyList()
        return renderTimeline(candidate.pendingBatch, candidate.pendingDeliveries, openingSubmissionClients)
            .filter { it.isUser || it.failureDiagnostic }
    }

    private fun rememberOpeningPresentation(state: WorkbenchUiState) {
        val tracked = (repository as? GenerationTracker)?.generationSnapshot?.value
        tracked?.takeIf { it.conversationId != null && it.conversationId == state.activeThreadId }
            ?.generationId?.let { openingPresentationIdentities += "generation:$it" }
        rememberOpeningPresentationRows((state.timeline as? Loadable.Ready)?.value.orEmpty())
    }

    private fun hasRecoverableSubmissions(threadId: String?): Boolean =
        recoveredAttachmentSubmissions.containsKey(threadId) ||
            waitingAttachmentSubmissions.values.any { it.submission.conversationId == threadId } ||
            frozenBatches.values.any { it.conversationId == threadId } ||
            collectingUnits.values.any { it.first == threadId } ||
            threadId?.let { recoverableOrdinaryAtoms(it).isNotEmpty() } == true

    private fun hasUnknownSubmissionOutcome(threadId: String?): Boolean {
        if (threadId == null) return false
        return hasUnknownFrozenSubmission(threadId) || hasUnknownCollectingSubmission(threadId) ||
            recoverableOrdinaryAtoms(threadId).any { it.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN }
    }

    private fun hasUnknownFrozenSubmission(threadId: String): Boolean = frozenBatches.values.any { batch ->
        batch.conversationId == threadId && batch.messages.any { hasUnknownSendAtom(threadId, it.clientMessageId.value) }
    }

    private fun hasUnknownCollectingSubmission(threadId: String): Boolean =
        collectingUnits.filterValues { it.first == threadId }.keys.any { hasUnknownSendAtom(threadId, it) }

    private fun hasUnknownSendAtom(threadId: String, clientId: String): Boolean =
        atomsFor(threadId)[clientId]?.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN

    private inline fun <T> reuseIfEqual(current: T, candidate: T, copy: (T) -> T = { it }): T =
        if (candidate == current) current else copy(candidate)

    private fun isNewConversationCommand(command: String): Boolean =
        command.trim().trimStart('/').equals(NEW_CONVERSATION_COMMAND.trimStart('/'), ignoreCase = true)

}

/** 账号拒绝与设备连接撤销都停止当前订阅；不会在界面层清空账号或凭据。 */
private fun remoteObservationExpired(failure: Throwable): Boolean = failure is RemoteRpcException &&
    failure.code in setOf("ACCOUNT_AUTH_REQUIRED", "TOKEN_EXPIRED", "AUTH_INVALID", "DEVICE_REVOKED", "CONNECTION_REPLACED")

private fun AgentMessageStatus.terminalGenerationState(): GenerationState? = when (this) {
    AgentMessageStatus.COMPLETED -> GenerationState.COMPLETED
    AgentMessageStatus.FAILED -> GenerationState.FAILED
    else -> null
}
