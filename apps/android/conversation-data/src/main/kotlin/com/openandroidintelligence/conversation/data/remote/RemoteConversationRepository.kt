package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 仓储拥有一个固定端点和连接代次；切换只能创建新实例，旧结果无法改写新分区。 */
class RemoteConversationRepository(
    val carrier: RemoteSessionCarrier,
    val workspace: RemoteWorkspace,
    private val parentScope: CoroutineScope,
    private val activeConversationId: () -> String?,
    internal val attachmentContent: suspend (String, String) -> List<JsonValue> = { _, _ -> throw RemoteSessionException("REMOTE_ATTACHMENT_UNAVAILABLE") },
    internal val clock: () -> Long = System::currentTimeMillis,
    internal val mediaSource: RemoteAuthenticatedMediaSource? = null,
    internal val onEvent: suspend (EndpointKey, VerifiedConversationEvent) -> Unit = { _, _ -> },
    internal val onTimelineSnapshot: (EndpointKey, String, RemoteReconciliationSnapshot) -> Unit = { _, _, _ -> },
    internal val prepareTimelineSnapshot: ((EndpointKey, String) -> ((RemoteReconciliationSnapshot) -> Unit)?)? = null,
    private val allocateProjectionRevision: (() -> Long)? = null,
    internal val deviceNameProvider: (suspend () -> String)? = null,
    internal val commitEvent: (suspend (VerifiedConversationEvent, Boolean) -> Unit)? = null,
    internal val readPriorStreams: (suspend (String) -> List<TimelineMessage>)? = null,
    internal val hasMirroredHistory: suspend (String) -> Boolean = { false },
    internal val isImageAttachment: (String) -> Boolean = { false },
    metadataCache: WorkspaceMetadataCache = WorkspaceMetadataCache(),
    internal val canPrewarmDraft: () -> Boolean = { true },
    internal val draftSettings: RemoteDraftSettings = RemoteDraftSettings(),
    internal val onDraftApplied: (String, RemoteModelSelection?, SessionPermissionState?) -> Unit = { _, _, _ -> },
) : ConversationRepository, GenerationTracker, EventCommitBarrier, StreamHealthSource, MessageOutcomeQuery {
    internal val connectionScope = carrier.channel.scope
    internal val lifetime = SupervisorJob(parentScope.coroutineContext[Job])
    internal val scope = CoroutineScope(parentScope.coroutineContext + lifetime)
    val metadata = metadataCache.bind(workspace.endpoint.key, connectionScope)
    internal val firstSessionPage = MutableStateFlow<RemoteSessionPage?>(null)
    internal val freshlyCreatedSessions = ConcurrentHashMap.newKeySet<String>()
    internal val projections = ConcurrentHashMap<String, RemoteTimelineProjection>()
    private val stopRequests = RemoteStopRequests(carrier, scope, ::isCurrent, ::activeConversationChanged) { fetchReconciliationSnapshot(it) }
    internal var codexArchiveEvidence: (suspend (String, Set<String>) -> CodexArchiveEvidence)? = null
    internal val follows = RemoteFollowBindings(scope)
    internal val pending = ConcurrentHashMap<String, LinkedHashMap<String, PendingTurn>>()
    private val fallbackStatusRevision = AtomicLong(2L)

    /** 兼容旧客户端固定的 1、2，沿用加密镜像分配的单调修订。 */
    internal fun nextStatusRevision(): Long =
        allocateProjectionRevision?.invoke()?.plus(2L) ?: fallbackStatusRevision.incrementAndGet()

    internal val models = ConcurrentHashMap<String, RemoteModelSelection>()

    internal class CodexCatalogSnapshot(val request: Long, val catalog: RemoteModelCatalog)

    internal class CodexModelRequests {
        var sequence = 0L
        var appliedSelection = 0L
        var latestCatalogRequest = 0L
        var latestCompletedCatalog: CodexCatalogSnapshot? = null
    }

    internal val codexModelRequests = ConcurrentHashMap<String, CodexModelRequests>()
    private val rows = ConcurrentHashMap<String, RemoteSessionRow>()
    private val announcedCommands = MutableStateFlow<Map<String, AgentCommandCatalog>>(emptyMap())
    private val commandLock = Any()

    private class CommandCreation {
        val candidates = mutableMapOf<String, AgentCommandCatalog>()
    }

    private val commandCreations = mutableSetOf<CommandCreation>()
    private val commandAnnouncements: Flow<RemoteCommandAnnouncement>?
    internal val commands = RemoteRepositoryCommands(this, activeConversationId, announcedCommands, ::ownsCommandSession)
    val commandCatalog: AgentCommandCatalogRepository get() = commands

    /** 镜像恢复可能早于列表返回。查询、观察和实时公告均接受当前工作台或助理已选中的会话。 */
    internal fun selectedForCommands(id: String) = id == activeConversationId() || surfaces.any { it.isSelected(id) }
    private fun ownsCommandSession(id: String) = rows.containsKey(id) || selectedForCommands(id)
    private fun acceptCommandAnnouncement(announcement: RemoteCommandAnnouncement) = synchronized(commandLock) {
        if (!isCurrent() || announcement.catalog.commands.isEmpty()) return@synchronized
        val id = runCatching { RemoteLocalIds.encode(announcement.sessionId) }.getOrElse { failure ->
            if (failure !is IllegalArgumentException) throw failure
            return@synchronized
        }
        if (ownsCommandSession(id)) {
            announcedCommands.value += id to announcement.catalog
            commands.rememberAcpCommands(id)
        } else {
            // 尚未确认的会话只能进入正在创建的请求，不能被目录读取或观察到。
            commandCreations.forEach { it.candidates[id] = announcement.catalog }
        }
    }

    // 统一计数：包含会话发布临界区及已派发待订阅方处理完毕的在途事件，避免跨调度器短暂全零穿透。
    internal val inFlightEventBarriers = MutableStateFlow(0)
    internal val eventSubscribers = RemoteConversationEventSubscribers(scope, connectionScope.generation, inFlightEventBarriers)
    internal val sharedStreamHealth = MutableStateFlow(StreamHealth.IDLE)
    internal val sessionFollowHealth = MutableStateFlow<Map<String, StreamHealth>>(emptyMap())
    internal val streamFailures = ConcurrentHashMap<String, ConversationStreamFailure>()
    internal val sessionNotices = ConcurrentHashMap<String, ConversationStreamFailure>()
    internal val sharedEventFailures = ConcurrentHashMap<String, ConversationStreamFailure>()
    internal val questionControlFailures = ConcurrentHashMap<String, ConversationStreamFailure>()
    private val activeStreamFailure = MutableStateFlow<ConversationStreamFailure?>(null)
    private val activeHealthSession = MutableStateFlow<String?>(null)

    override val streamFailureDetail: Flow<ConversationStreamFailure?> = activeStreamFailure

    override val streamHealth: Flow<StreamHealth> = streamHealthFor(activeHealthSession)

    internal val generation = RemoteGenerationState()
    private val surfaces = CopyOnWriteArrayList<Surface>()

    override val generationSnapshot: StateFlow<GenerationSnapshot> = generation.snapshot
    override val generationId: StateFlow<String?> = generation.generationId
    override val generationState: StateFlow<GenerationState> = generation.generationState

    internal val approvals = RemoteApprovalInbox(clock)
    internal val questions = RemoteQuestionInbox(clock)
    internal val questionRemovalsReady = CompletableDeferred<Unit>(lifetime)
    internal val sessionFollows = carrier.sessionFollows(scope)
    internal val held = ConcurrentHashMap<String, RemoteDeliveryQueue>()
    private val deliveryLocks = ConcurrentHashMap<String, Mutex>()

    // 串行化同一会话内的投影推进、事件发布与状态快照更新，防止回执与终态在不同协程间错位。
    internal val sessionLocks = ConcurrentHashMap<String, Mutex>()
    internal val acceptedUserMessages = ConcurrentHashMap<Pair<String, String>, String>()
    internal val publishedTurnTerminals = ConcurrentHashMap.newKeySet<Pair<String, String>>()

    override suspend fun awaitPendingEventCommits() {
        inFlightEventBarriers.first { it == 0 }
    }

    init {
        require(workspace.endpoint.key.backendId.value == carrier.backend) { "REMOTE_BACKEND_MISMATCH" }
        val questionRemovals = carrier.questionRemovals { questionRemovalsReady.complete(Unit) }
        if (questionRemovals == null) questionRemovalsReady.complete(Unit)
        else scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                questionRemovals.collect { update -> if (isCurrent()) questions.remove(update) }
            } finally {
                questionRemovalsReady.complete(Unit)
            }
        }
        commandAnnouncements = carrier.commandAnnouncements(workspace)
        commandAnnouncements?.let { announcements ->
            // 同一订阅贯穿创建和实时阶段，避免等待开流时漏收或让旧帧覆盖新值。
            scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                announcements.collect(::acceptCommandAnnouncement)
            }
        }
    }
    internal fun isCurrent() = lifetime.isActive && carrier.channel.scope == connectionScope
    internal fun current() {
        check(isCurrent()) { "REMOTE_CONNECTION_REPLACED" }
    }

    internal fun projection(id: String) = projections.computeIfAbsent(id) {
        RemoteTimelineProjection(
            it,
            clock = clock,
            mediaReference = mediaSource?.let { source -> source::accept },
            persistentMessageSequence = carrier.backend == "harness",
            matchStartedGenerationToSubmission = carrier.backend != "codex",
            backend = carrier.backend,
            allocateRevision = allocateProjectionRevision,
        )
    }

    /** 从当前连接的会话投影读取最近一次快捷控制快照。 */
    fun projectedQuickControl(conversationId: String): StateFlow<SessionQuickControlSnapshot> =
        projection(conversationId).projectedQuickControl

    fun observeProjectedQuickControl(conversationId: String): Flow<RemoteQuickControlUpdate> =
        projectedQuickControl(conversationId).map { RemoteQuickControlUpdate.SnapshotUpdated(it) }

    /** 返回已捕获的轮次原生 Diff 快照，键为原生轮次标识。 */
    fun authoritativeTurnFileChanges(conversationId: String): Map<String, TurnFileChangeSummary> =
        projections[conversationId]?.let { target -> synchronized(target) { target.authoritativeTurnFileChanges() } }.orEmpty()

    /** 当前界面只合并所选会话的订阅状态。 */
    private fun streamHealthFor(selected: Flow<String?>): Flow<StreamHealth> =
        combine(sharedStreamHealth, sessionFollowHealth, selected) { shared, sessions, id ->
            val session = id?.let(sessions::get)
            when {
                shared == StreamHealth.FAILED || shared == StreamHealth.RECONNECTING -> shared
                session != null -> session
                id != null && streamFailures[id]?.sessionNotice == false -> StreamHealth.FAILED
                else -> shared
            }
        }.distinctUntilChanged()

    private fun snapshotFor(id: String?): GenerationSnapshot {
        val projection = projections[id ?: return GenerationSnapshot(null, GenerationState.IDLE)]
        return projection?.let { synchronized(it) { stopRequests.snapshot(id, it) } } ?: GenerationSnapshot(null, GenerationState.IDLE, id)
    }

    private fun streamFailureFor(id: String): ConversationStreamFailure? {
        return streamFailures[id] ?: sharedEventFailures[id] ?: questionControlFailures[id] ?: sessionNotices[id]
    }

    internal fun updateSharedFailure(
        id: String,
        status: RemoteSharedEventsStatus,
        failures: MutableMap<String, ConversationStreamFailure>,
    ) {
        when (status) {
            RemoteSharedEventsStatus.Ready -> failures.remove(id)
            is RemoteSharedEventsStatus.Failed -> failures[id] =
                ConversationStreamFailure(id, status.failure, sessionNotice = true, canRetry = true)
        }
        activeConversationChanged()
    }

    fun activeConversationChanged() {
        var selected: String? = null
        generation.publish {
            val id = activeConversationId()
            if (activeHealthSession.value != id) {
                activeHealthSession.value = id
                selected = id
            }
            activeStreamFailure.value = id?.let(::streamFailureFor)
            snapshotFor(id)
        }
        selected?.let(follows::selected)
        surfaces.forEach(Surface::activeConversationChanged)
    }

    /** 每个界面保留自己的选中会话。同一会话的远端订阅、消息修订和待提交身份由仓储维护一次。 */
    fun openSurface(activeThread: () -> String?): Surface {
        current()
        return Surface(this, activeThread).also { surface ->
            surfaces += surface
            if (!isCurrent()) {
                surface.close()
                current()
            }
            surface.activeConversationChanged()
        }
    }

    class Surface internal constructor(
        private val repository: RemoteConversationRepository,
        private val activeThread: () -> String?,
    ) : ConversationRepository by repository, StreamHealthSource by repository,
        EventCommitBarrier by repository, MessageOutcomeQuery by repository, GenerationTracker, AutoCloseable {
        @Volatile private var closed = false
        private val generation = RemoteGenerationState()
        private val activeStreamFailure = MutableStateFlow<ConversationStreamFailure?>(null)
        private val activeHealthSession = MutableStateFlow<String?>(null)
        override val streamFailureDetail: Flow<ConversationStreamFailure?> = activeStreamFailure.asStateFlow()
        override val streamHealth: Flow<StreamHealth> = repository.streamHealthFor(activeHealthSession)
        override val generationSnapshot = generation.snapshot
        override val generationId = generation.generationId
        override val generationState = generation.generationState
        val capabilities get() = repository.carrier.capabilities
        internal fun isSelected(id: String) = !closed && activeThread() == id

        val commandCatalog: AgentCommandCatalogRepository = object : AgentCommandCatalogRepository by repository.commandCatalog {
            override suspend fun get(gatewayId: String, languageCode: String): AgentCommandCatalog =
                repository.commandCatalog.get(gatewayId, languageCode, activeThread())
        }

        fun activeConversationChanged() {
            var selected: String? = null
            generation.publish {
                val id = activeThread()
                if (activeHealthSession.value != id) {
                    activeHealthSession.value = id
                    selected = id
                }
                activeStreamFailure.value = id?.let(repository::streamFailureFor)
                repository.snapshotFor(id)
            }
            selected?.let(repository.follows::selected)
        }

        // 助理与主工作台共享存储，但不能消费主工作台的草稿预选。
        override fun captureDraftCreationSettings(clientConversationId: String) = null

        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            repository.createNativeConversation()

        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance =
            repository.submitMessage(activeThread() ?: throw RemoteSessionException("CONVERSATION_REQUIRED"), message)

        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance =
            repository.submitBatch(batch.clientConversationId ?: activeThread() ?: throw RemoteSessionException("CONVERSATION_REQUIRED"), batch)

        override suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult {
            val id = activeThread() ?: return CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
            return repository.cancelGeneration(id, generationId, requestId)
        }

        override suspend fun submitQuestionAction(
            conversationId: String, questionId: AgentQuestionId, action: AgentQuestionAction,
        ): Boolean = repository.submitQuestionAction(conversationId, questionId, action) {
            if (closed) null else activeThread()
        }

        override suspend fun submitApprovalDecision(approvalId: ApprovalId, choice: ApprovalChoice): ApprovalSubmissionResult =
            repository.submitApprovalDecision(approvalId, choice, activeThread)

        override fun close() {
            closed = true
            repository.surfaces.remove(this)
            generation.close()
            activeStreamFailure.value = null
        }
    }

    override suspend fun listConversations(scope: ConversationScope, page: PageRequest): ConversationPage {
        current()
        val result = carrier.sessions(workspace, page)
        synchronized(commandLock) {
            current()
            result.items.forEach { rows[RemoteLocalIds.encode(it.id)] = it }
            if (page.cursor == null) firstSessionPage.value = result
        }
        result.items.forEach { mediaSource?.confirmSession(it.id) }
        return result.toConversationPage()
    }

    override fun captureDraftCreationSettings(clientConversationId: String) =
        if (isCurrent()) draftSettings.capture(metadata, clientConversationId) else null

    override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation =
        reserveDraftCreation().createConversation(scope, clientConversationId) {}

    override suspend fun createIsolatedConversation(scope: ConversationScope, clientConversationId: String): Conversation =
        createFromSavedSelection(clientConversationId)

    internal suspend fun createNativeConversation(
        recovered: RemoteSessionRow? = null, fresh: Boolean = recovered == null,
        onCreated: (RemoteSessionRow) -> Unit = {},
    ): Conversation {
        val created = recovered?.also(onCreated) ?: createNativeDraft(onCreated)
        val localId = RemoteLocalIds.encode(created.id)
        synchronized(commandLock) {
            current()
            rows.putIfAbsent(localId, created)
            if (fresh) freshlyCreatedSessions.add(localId) else freshlyCreatedSessions.remove(localId)
        }
        mediaSource?.confirmSession(created.id)
        return checkNotNull(readConversation(localId))
    }
    /** 创建页和直接首发共用仓储的公告捕获，只有回执确认的会话才能取得本次公告。 */
    internal suspend fun createNativeDraft(onCreated: (RemoteSessionRow) -> Unit = {}): RemoteSessionRow {
        val capture = synchronized(commandLock) {
            current()
            commandAnnouncements?.let { CommandCreation().also(commandCreations::add) }
        }
        try {
            return carrier.create(workspace).also { row ->
                onCreated(row)
                val id = RemoteLocalIds.encode(row.id)
                synchronized(commandLock) {
                    if (!isCurrent()) return@synchronized
                    rows.putIfAbsent(id, row)
                    if (id !in announcedCommands.value) capture?.candidates?.get(id)?.let { catalog ->
                        announcedCommands.value += id to catalog
                        commands.rememberAcpCommands(id)
                    }
                }
            }
        } finally {
            if (capture != null) synchronized(commandLock) { commandCreations.remove(capture) }
        }
    }

    override suspend fun readConversation(conversationId: String): Conversation? =
        rows[conversationId]?.let { Conversation(ConversationId(conversationId), ContextInjectionFilter.sanitizeTitleText(it.title), it.createdAt) }

    private val historyWindows by lazy { RemoteHistoryWindows(carrier, workspace.endpoint.key.workspaceId) }

    override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage =
        loadTimeline(conversationId, page, notifySnapshot = true).first

    override suspend fun readRecentHistory(conversationId: String): TimelinePage =
        loadTimeline(conversationId, PageRequest(), notifySnapshot = true) { historyWindows.recent(it, retainHarnessEvidence = true) }.first

    override suspend fun readOlderHistory(conversationId: String, cursor: String): TimelinePage =
        loadTimeline(conversationId, PageRequest(cursor), notifySnapshot = false) { historyWindows.older(it, cursor) }.first

    /** 仅拉取并合并第 1 页权威快照，供通知对账器读取远端活跃轮次、元数据确定性与最新消息。 */
    suspend fun fetchReconciliationSnapshot(conversationId: String): RemoteReconciliationSnapshot =
        loadTimeline(conversationId, PageRequest(), notifySnapshot = false).second

    /** 装配同一工作区的镜像后，再通过此仓储读取远端历史。 */
    fun bindCodexArchiveEvidence(reader: suspend (String, Set<String>) -> CodexArchiveEvidence) {
        check(codexArchiveEvidence == null) { "REMOTE_CODEX_ARCHIVE_EVIDENCE_ALREADY_BOUND" }
        codexArchiveEvidence = reader
    }

    override fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent> = eventSubscribers.observe()

    override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance =
        submitMessage(activeConversationId() ?: throw RemoteSessionException("CONVERSATION_REQUIRED"), message)

    override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance =
        submitMessageInternal(conversationId, RemoteSubmission(message))

    override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance =
        submitBatch(batch.clientConversationId ?: activeConversationId() ?: throw RemoteSessionException("CONVERSATION_REQUIRED"), batch)

    override suspend fun submitBatch(conversationId: String, batch: MessageBatch): BatchAcceptance {
        if (batch.messages.isEmpty()) throw RemoteSessionException("INVALID_MESSAGE")
        validateBatch(batch)
        val first = batch.messages.first()
        val combined = first.copy(text = batch.messages.joinToString("\n") { it.text },
            attachmentIds = batch.messages.flatMap { it.attachmentIds })
        val result = submitMessageInternal(conversationId, RemoteSubmission(combined, batch.messages.toList()))
        return BatchAcceptance(batch.batchId, batch.messages.associate { it.clientMessageId.value to result.messageId }, result.generationId, result.authoritative)
    }

    override suspend fun pendingDeliveries(conversationId: String): List<PendingDelivery> = held[conversationId]?.pending(conversationId).orEmpty()

    override suspend fun retryPendingDeliveries(conversationId: String) = deliveryLocks.computeIfAbsent(conversationId) { Mutex() }.withLock {
        val queue = held[conversationId] ?: return@withLock
        drainRemoteDeliveryQueue(conversationId, queue, { queueBlocked(conversationId) }, ::submitMessage) {
            publish(conversationId, it.toEvent(clock()))
        }
    }

    override suspend fun retryAllPendingDeliveries() { held.keys.toList().forEach { retryPendingDeliveries(it) } }

    override suspend fun steerMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance =
        steerMessageInternal(conversationId, RemoteSubmission(message))

    override suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult {
        val id = activeConversationId() ?: return CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        return cancelGeneration(id, generationId, requestId)
    }

    override suspend fun cancelGeneration(conversationId: String, generationId: String, requestId: String): CancelGenerationResult =
        stopGeneration(conversationId, generationId, stopRequests)

    override suspend fun queryMessage(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? {
        current()
        // 原生后端没有按客户端请求身份查询的公开接口；投影缺项不能证明原 prompt 未执行。
        return synchronized(projection(conversationId)) {
            projection(conversationId).rows.values.firstOrNull { it.clientMessageId == clientMessageId }
        } ?: throw java.io.IOException("REMOTE_MESSAGE_QUERY_UNAVAILABLE")
    }

    override fun observeAgentQuestions(conversationId: String): Flow<List<AgentQuestionCard>> =
        if (carrier.supportsAgentQuestions) questions.observe(conversationId) else flowOf(emptyList())

    override suspend fun submitQuestionAction(
        conversationId: String, questionId: AgentQuestionId, action: AgentQuestionAction,
    ): Boolean = submitQuestionAction(conversationId, questionId, action, activeConversationId)

    override suspend fun submitApprovalDecision(approvalId: ApprovalId, choice: ApprovalChoice): ApprovalSubmissionResult =
        submitApprovalDecision(approvalId, choice, activeConversationId)

    override suspend fun updateTitle(conversationId: String, title: String): Boolean { current(); carrier.rename(RemoteLocalIds.decode(conversationId), title); current(); return true }

    override suspend fun setArchived(conversationId: String, archived: Boolean) { current(); carrier.archive(RemoteLocalIds.decode(conversationId), archived); current() }

    suspend fun modelCatalog(sessionId: String): RemoteModelCatalog =
        modelCatalogInternal(sessionId).also(metadata::rememberModels)

    suspend fun selectModel(sessionId: String, selection: RemoteModelSelection): RemoteModelSelection =
        draftSettings.change(sessionId, { choice, confirmed ->
            // Codex 在 turn/start 才写入，手动改选也要保留到该轮受理。
            choice.copy(model = confirmed.takeIf { carrier is CodexSessionCarrier })
        }) { selectModelInternal(sessionId, selection) }

    suspend fun close() {
        generation.close()
        activeStreamFailure.value = null
        surfaces.forEach(Surface::close)
        eventSubscribers.close()
        lifetime.cancelAndJoin()
        streamFailures.clear()
        sessionNotices.clear()
        sessionFollowHealth.value = emptyMap()
        sharedEventFailures.clear()
        questionControlFailures.clear()
        synchronized(commandLock) {
            commandCreations.clear()
            commands.clear()
            announcedCommands.value = emptyMap()
        }
        sharedStreamHealth.value = StreamHealth.IDLE
        approvals.clear()
        questions.close()
        pending.clear()
        freshlyCreatedSessions.clear()
        acceptedUserMessages.clear()
        sessionLocks.clear()
        deliveryLocks.clear()
    }
}
