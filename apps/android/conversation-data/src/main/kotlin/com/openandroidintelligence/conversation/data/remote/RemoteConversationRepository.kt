package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val HOST_DELIVERY_UNKNOWN = setOf("CODEX_REQUEST_TIMEOUT", "RPC_TIMEOUT", "OUTCOME_UNKNOWN", "TRANSPORT_CLOSED")

/** 仓储拥有一个固定端点和连接代次；切换只能创建新实例，旧结果无法改写新分区。 */
class RemoteConversationRepository(
    val carrier: RemoteSessionCarrier,
    val workspace: RemoteWorkspace,
    private val parentScope: CoroutineScope,
    private val activeConversationId: () -> String?,
    private val attachmentContent: suspend (String, String) -> List<JsonValue> = { _, _ -> throw RemoteSessionException("REMOTE_ATTACHMENT_UNAVAILABLE") },
    private val clock: () -> Long = System::currentTimeMillis,
    private val mediaSource: RemoteAuthenticatedMediaSource? = null,
    private val onEvent: suspend (EndpointKey, VerifiedConversationEvent) -> Unit = { _, _ -> },
    private val onTimelineSnapshot: (EndpointKey, String, RemoteReconciliationSnapshot) -> Unit = { _, _, _ -> },
    private val prepareTimelineSnapshot: ((EndpointKey, String) -> ((RemoteReconciliationSnapshot) -> Unit)?)? = null,
    private val allocateProjectionRevision: (() -> Long)? = null,
) : ConversationRepository, GenerationTracker, EventCommitBarrier, StreamHealthSource, MessageOutcomeQuery {
    private val connectionScope = carrier.channel.scope
    private val lifetime = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + lifetime)
    private val projections = ConcurrentHashMap<String, RemoteTimelineProjection>()
    private var codexArchiveEvidence: (suspend (String, Set<String>) -> CodexArchiveEvidence)? = null
    private val follows = RemoteFollowBindings(scope)
    private enum class IdentityResolution { PROMPT_FINISHED, TURN_ENDED }
    private data class PendingTurn(
        val message: OutgoingMessage,
        val members: List<ClientMessageId>,
        val requestGeneration: String,
        val identityReady: CompletableDeferred<IdentityResolution>,
        var awaitingDispatch: Boolean,
        val attemptId: String,
    ) {
        var generation = requestGeneration
        fun eventId(phase: String, client: ClientMessageId = message.clientMessageId) = "$phase:${client.value}:$attemptId"
    }
    private val pending = ConcurrentHashMap<String, LinkedHashMap<String, PendingTurn>>()
    private val fallbackStatusRevision = AtomicLong(2L)

    /** 兼容旧客户端固定的 1、2，沿用加密镜像分配的单调修订。 */
    private fun nextStatusRevision(): Long =
        allocateProjectionRevision?.invoke()?.plus(2L) ?: fallbackStatusRevision.incrementAndGet()
    private val batchMembers = ConcurrentHashMap<String, List<ClientMessageId>>()
    private val models = ConcurrentHashMap<String, RemoteModelSelection>()
    private class CodexCatalogSnapshot(val request: Long, val catalog: RemoteModelCatalog)
    private class CodexModelRequests {
        var sequence = 0L
        var appliedSelection = 0L
        var latestCatalogRequest = 0L
        var latestCompletedCatalog: CodexCatalogSnapshot? = null
    }
    private val codexModelRequests = ConcurrentHashMap<String, CodexModelRequests>()
    private val rows = ConcurrentHashMap<String, RemoteSessionRow>()
    private val announcedCommands = MutableStateFlow<Map<String, AgentCommandCatalog>>(emptyMap())
    private val commandLock = Any()
    private class CommandCreation {
        val candidates = mutableMapOf<String, AgentCommandCatalog>()
    }
    private val commandCreations = mutableSetOf<CommandCreation>()
    private val commandAnnouncements: Flow<RemoteCommandAnnouncement>?

    val commandCatalog: AgentCommandCatalogRepository = object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String): AgentCommandCatalog =
            get(gatewayId, languageCode, activeConversationId())

        override suspend fun get(gatewayId: String, languageCode: String, conversationId: String?): AgentCommandCatalog {
            current()
            val nativeId = conversationId?.let(RemoteLocalIds::decode)
            val fetched = carrier.commands(nativeId)
            current()
            return conversationId?.let { announcedCommands.value[it] } ?: fetched ?: RemoteCommandCatalog.empty
        }

        override fun observe(gatewayId: String, conversationId: String?): Flow<AgentCommandCatalog> =
            if (conversationId == null) emptyFlow()
            else announcedCommands.mapNotNull { it[conversationId] }.distinctUntilChanged()
    }

    private fun acceptCommandAnnouncement(announcement: RemoteCommandAnnouncement) = synchronized(commandLock) {
        if (!isCurrent()) return@synchronized
        val id = try {
            RemoteLocalIds.encode(announcement.sessionId)
        } catch (_: IllegalArgumentException) {
            return@synchronized
        }
        if (rows.containsKey(id)) {
            announcedCommands.value += id to announcement.catalog
        } else {
            // 尚未确认的会话只能进入正在创建的请求，不能被目录读取或观察到。
            commandCreations.forEach { it.candidates[id] = announcement.catalog }
        }
    }

    private data class DispatchedEvent(val event: VerifiedConversationEvent, val ack: CompletableDeferred<Unit>)
    private val eventSubscribers = CopyOnWriteArrayList<Channel<DispatchedEvent>>()
    // 统一计数：包含会话发布临界区及已派发待订阅方处理完毕的在途事件，避免跨调度器短暂全零穿透。
    private val inFlightEventBarriers = MutableStateFlow(0)
    private val sharedStreamHealth = MutableStateFlow(StreamHealth.IDLE)
    private val streamFailures = ConcurrentHashMap<String, ConversationStreamFailure>()
    private val sharedEventFailures = ConcurrentHashMap<String, ConversationStreamFailure>()
    private val questionControlFailures = ConcurrentHashMap<String, ConversationStreamFailure>()
    private val activeStreamFailure = MutableStateFlow<ConversationStreamFailure?>(null)
    override val streamFailureDetail: Flow<ConversationStreamFailure?> = activeStreamFailure
    override val streamHealth: Flow<StreamHealth> = streamHealthFor(activeStreamFailure)
    private val generation = RemoteGenerationState()
    private val surfaces = CopyOnWriteArrayList<Surface>()
    override val generationSnapshot: StateFlow<GenerationSnapshot> = generation.snapshot
    override val generationId: StateFlow<String?> = generation.generationId
    override val generationState: StateFlow<GenerationState> = generation.generationState
    private val approvals = RemoteApprovalInbox(clock)
    private val questions = RemoteQuestionInbox(clock)
    private val questionRemovalsReady = CompletableDeferred<Unit>(lifetime)
    private val sessionFollows = carrier.sessionFollows(scope)
    private val held = ConcurrentHashMap<String, LinkedHashMap<String, OutgoingMessage>>()
    private val deliveryLocks = ConcurrentHashMap<String, Mutex>()
    // 串行化同一会话内的投影推进、事件发布与状态快照更新，防止回执与终态在不同协程间错位。
    private val sessionLocks = ConcurrentHashMap<String, Mutex>()
    private val acceptedUserMessages = ConcurrentHashMap<Pair<String, String>, String>()
    private val publishedTurnTerminals = ConcurrentHashMap.newKeySet<Pair<String, String>>()

    override suspend fun awaitPendingEventCommits() {
        inFlightEventBarriers.first { it == 0 }
    }

    private suspend inline fun <T> withSessionLock(id: String, crossinline block: suspend () -> T): T =
        sessionLocks.computeIfAbsent(id) { Mutex() }.withLock {
            inFlightEventBarriers.update { it + 1 }
            try {
                block()
            } finally {
                inFlightEventBarriers.update { (it - 1).coerceAtLeast(0) }
            }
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
    private fun isCurrent() = lifetime.isActive && carrier.channel.scope == connectionScope
    private fun current() {
        check(isCurrent()) { "REMOTE_CONNECTION_REPLACED" }
    }
    private fun projection(id: String) = projections.computeIfAbsent(id) {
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

    /** 断流失败按当前会话发布，业务提示走原有诊断流。 */
    private fun streamHealthFor(failure: Flow<ConversationStreamFailure?>): Flow<StreamHealth> =
        combine(sharedStreamHealth, failure) { shared, detail ->
            if (detail != null && !detail.sessionNotice) StreamHealth.FAILED else shared
        }.distinctUntilChanged()

    private fun snapshotFor(id: String?): GenerationSnapshot {
        val projection = id?.let(projections::get) ?: return GenerationSnapshot(null, GenerationState.IDLE, id)
        return synchronized(projection) {
            val turnId = projection.generationId
            GenerationSnapshot(turnId, projection.generationState, id, turnId?.let(projection::terminal)?.failure)
        }
    }

    private fun streamFailureFor(id: String): ConversationStreamFailure? {
        val failure = streamFailures[id]
        return failure?.takeUnless { it.sessionNotice } ?: sharedEventFailures[id] ?: questionControlFailures[id] ?: failure
    }

    private fun updateSharedFailure(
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
        generation.publish {
            val id = activeConversationId()
            activeStreamFailure.value = id?.let(::streamFailureFor)
            snapshotFor(id)
        }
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
        override val streamFailureDetail: Flow<ConversationStreamFailure?> = activeStreamFailure.asStateFlow()
        override val streamHealth: Flow<StreamHealth> = repository.streamHealthFor(activeStreamFailure)
        override val generationSnapshot = generation.snapshot
        override val generationId = generation.generationId
        override val generationState = generation.generationState
        val capabilities get() = repository.carrier.capabilities

        val commandCatalog: AgentCommandCatalogRepository = object : AgentCommandCatalogRepository by repository.commandCatalog {
            override suspend fun get(gatewayId: String, languageCode: String): AgentCommandCatalog =
                repository.commandCatalog.get(gatewayId, languageCode, activeThread())
        }

        fun activeConversationChanged() = generation.publish {
            val id = activeThread()
            activeStreamFailure.value = id?.let(repository::streamFailureFor)
            repository.snapshotFor(id)
        }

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
        }
        result.items.forEach { mediaSource?.confirmSession(it.id) }
        return ConversationPage(
            result.items.map {
                ConversationSummary(
                    ConversationId(RemoteLocalIds.encode(it.id)),
                    ContextInjectionFilter.sanitizeTitleText(it.title),
                    it.updatedAt,
                    it.archived,
                )
            },
            result.nextCursor,
        )
    }
    override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation {
        current()
        val creation = commandAnnouncements?.let {
            synchronized(commandLock) {
                current()
                CommandCreation().also { commandCreations.add(it) }
            }
        }
        try {
            val created = carrier.create(workspace)
            val localId = RemoteLocalIds.encode(created.id)
            synchronized(commandLock) {
                current()
                // 把会话确证和候选提升放在同一处，后到的已确证公告可直接覆盖。
                rows[localId] = created
                if (localId !in announcedCommands.value) creation?.candidates?.get(localId)?.let { catalog ->
                    announcedCommands.value += localId to catalog
                }
            }
            mediaSource?.confirmSession(created.id)
            return Conversation(ConversationId(localId), ContextInjectionFilter.sanitizeTitleText(created.title), created.createdAt)
        } finally {
            if (creation != null) synchronized(commandLock) { commandCreations.remove(creation) }
        }
    }
    override suspend fun readConversation(conversationId: String): Conversation? =
        rows[conversationId]?.let { Conversation(ConversationId(conversationId), ContextInjectionFilter.sanitizeTitleText(it.title), it.createdAt) }
    override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage =
        loadTimeline(conversationId, page, notifySnapshot = true).first

    /** 仅拉取并合并第 1 页权威快照，供通知对账器读取远端活跃轮次、元数据确定性与最新消息。 */
    suspend fun fetchReconciliationSnapshot(conversationId: String): RemoteReconciliationSnapshot =
        loadTimeline(conversationId, PageRequest(), notifySnapshot = false).second

    private suspend fun loadTimeline(
        conversationId: String,
        page: PageRequest,
        notifySnapshot: Boolean,
    ): Pair<TimelinePage, RemoteReconciliationSnapshot> {
        current()
        ensureFollow(conversationId, allowHistoryWithoutFollow = carrier.canReadHistoryAfterOwnershipDenied)
        val firstPage = page.cursor == null
        val shouldNotify = notifySnapshot && firstPage && carrier.backend in setOf("harness", "codex")
        // 身份围栏必须在远端历史读取前捕获，防止在途的旧快照覆盖更新的状态。
        val prepared = if (shouldNotify) prepareTimelineSnapshot?.invoke(workspace.endpoint.key, conversationId) else null
        val mediaRead = mediaSource?.beginHistoryRead()
        val history = carrier.readTimelineHistory(RemoteLocalIds.decode(conversationId), page)
        current()
        if (!history.historyAvailable) throw RemoteSessionException("REMOTE_HISTORY_NOT_RETURNED")
        val candidates = history.codexArchiveFallbackRecords.keys.mapNotNull(history::codexArchiveFallbackMessageId).toSet()
        val target = projection(conversationId)
        val replay = withSessionLock(conversationId) {
            val evidence = codexArchiveEvidence?.takeIf { candidates.isNotEmpty() }?.invoke(conversationId, candidates)?.also { current() }
            synchronized(target) {
                target.replayTimelinePage(history, mediaRead, page.cursor, carrier.backend != "codex", evidence)
            }.also { activeConversationChanged() }
        }
        val snapshot = RemoteReconciliationSnapshot(history.activeGenerationId, history.activityKnown, replay.messages)
        if (shouldNotify) notifyTimelineSnapshot(conversationId, target, history, snapshot, prepared)
        return replay.page to snapshot
    }

    /** 装配同一工作区的镜像后，再通过此仓储读取远端历史。 */
    fun bindCodexArchiveEvidence(reader: suspend (String, Set<String>) -> CodexArchiveEvidence) {
        check(codexArchiveEvidence == null) { "REMOTE_CODEX_ARCHIVE_EVIDENCE_ALREADY_BOUND" }
        codexArchiveEvidence = reader
    }

    private fun notifyTimelineSnapshot(
        id: String,
        target: RemoteTimelineProjection,
        history: RemoteHistoryPage,
        snapshot: RemoteReconciliationSnapshot,
        prepared: ((RemoteReconciliationSnapshot) -> Unit)?,
    ) {
        val hasPending = hasPendingTurns(id)
        val state = synchronized(target) { target.generationState }
        val authoritative = (history.revision != null && history.activityKnown) || history.activeGenerationId != null
        if (hasPending || (!authoritative && state in setOf(GenerationState.QUEUED, GenerationState.RUNNING))) return
        if (prepareTimelineSnapshot != null) prepared?.invoke(snapshot) else onTimelineSnapshot(workspace.endpoint.key, id, snapshot)
    }

    private suspend fun ensureFollow(id: String, allowHistoryWithoutFollow: Boolean = false) {
        sessionFollows.restoreSharedSubscriptions?.invoke()
        follows.awaitOpen(id, allowHistoryWithoutFollow) { followConversation(id, it) }
    }

    private suspend fun followConversation(id: String, follow: RemoteFollowBindings.Binding) {
        sharedStreamHealth.value = StreamHealth.CONNECTING
        var failure: Exception? = null
        try {
            // 先接上连接的移除通知，再让 Host 重发待答请求。
            questionRemovalsReady.await()
            val sessionId = RemoteLocalIds.decode(id)
            val frames = sessionFollows.open(sessionId)
            val source = if (carrier.canReadHistoryAfterOwnershipDenied) frames.withOpeningOwnershipFailure(follow.ready) else frames
            source.collect { acceptFollowFrame(id, sessionId, follow.ready, it) }
            if (carrier.supportsAgentQuestions) throw RemoteSessionException("REMOTE_STREAM_CLOSED")
        } catch (cancelled: CancellationException) {
            failure = cancelled
            throw cancelled
        } catch (cause: IllegalStateException) {
            failure = cause
        } catch (cause: IllegalArgumentException) {
            failure = cause
        } catch (cause: IOException) {
            failure = cause
        } catch (cause: ArithmeticException) {
            failure = cause
        } finally {
            finishFollow(id, follow, failure)
        }
    }

    private fun finishFollow(id: String, follow: RemoteFollowBindings.Binding, failure: Exception?) {
        questions.disconnect(id)
        // 先释放旧绑定，再唤醒等待开流的调用方；重试可接收 Host 重发的待答请求。
        if (carrier.supportsAgentQuestions) follows.release(id, follow)
        val ownershipDenied = failure is FollowOwnershipDenied
        val outcome = when (failure) {
            null -> RemoteSessionException("REMOTE_STREAM_CLOSED")
            is CancellationException -> failure
            else -> {
                val detail = failure.followFailure()
                streamFailures[id] = ConversationStreamFailure(id, detail, canRetry = carrier.supportsAgentQuestions || ownershipDenied)
                activeConversationChanged()
                ConversationFailureException(detail).apply { initCause(failure) }
            }
        }
        // 先发布真实断流状态，再让后续历史请求竞争新的订阅。
        if (ownershipDenied) follows.release(id, follow)
        follow.ready.completeExceptionally(outcome)
    }

    private suspend fun acceptFollowFrame(id: String, sessionId: String, opened: CompletableDeferred<Unit>, frame: RemoteFollowFrame) {
        current()
        if (acceptFollowControl(id, frame)) return
        if (frame.value.text("type") == "remote-stream-ready") {
            streamFailures.remove(id)
            activeConversationChanged()
            sharedStreamHealth.value = StreamHealth.LIVE
            opened.complete(Unit)
            return
        }
        val notice = frame.value.sessionErrorArgs(sessionId)
        if (notice != null) {
            acceptSessionNotice(id, notice)
            return
        }
        withSessionLock(id) { acceptTurnFrame(id, sessionId, frame) }
        // 队列跟随原生任务状态，不依赖该轮是否由本机提交。
        retryPendingDeliveries(id)
    }

    private suspend fun acceptFollowControl(id: String, frame: RemoteFollowFrame): Boolean {
        val eventsStatus = frame.sharedEventsStatus
        val controlStatus = frame.questionControlStatus
        val question = frame.questionUpdate
        when {
            eventsStatus != null -> updateSharedFailure(id, eventsStatus, sharedEventFailures)
            controlStatus != null -> updateSharedFailure(id, controlStatus, questionControlFailures)
            question != null -> {
                val started = withSessionLock(id) { acceptFollowQuestion(id, question) }
                if (started) activeConversationChanged()
            }
            else -> {
                if (frame.value.text("type") == "remote-stream-closed") questions.disconnect(id)
                return false
            }
        }
        return true
    }

    private fun acceptFollowQuestion(id: String, update: RemoteQuestionUpdate): Boolean {
        val target = projection(id)
        return synchronized(target) {
            val turn = target.generationId?.takeIf {
                target.generationState in setOf(GenerationState.RUNNING, GenerationState.QUEUED)
            }
            val offered = questions.accept(id, update, turn)
            // 接管时问卷可能是当前轮次的第一帧，后续终态再确认轮次身份。
            if (!offered || turn != null || carrier.backend != "cursor") return@synchronized false
            questions.bindTurn(id, target.markAcpQuestionRequested())
            true
        }
    }

    private fun acceptSessionNotice(id: String, args: List<JsonValue>) {
        val detail = args.getOrNull(1)?.let { remoteConversationFailure(it) } ?: return
        val target = projection(id)
        val terminal = synchronized(target) { target.generationId?.let(target::terminal) }
        if (terminal?.failure?.containsNotice(detail) == true) return
        streamFailures[id] = ConversationStreamFailure(id, detail, sessionNotice = true)
        activeConversationChanged()
    }

    private suspend fun acceptTurnFrame(id: String, sessionId: String, frame: RemoteFollowFrame) {
        val target = projection(id)
        if (isStalePreloadFrame(id, target, frame.value)) return
        val approvalEvents = if (SessionCapability.APPROVAL in carrier.capabilities) {
            approvals.accept(id, sessionId, frame)
        } else emptyList()
        val (decoded, ended) = projectFollowFrame(id, target, frame.value, approvalEvents)
        if (ended != null) recordTurnEnd(id, target, ended)
        updatePendingGeneration(id, target)
        decoded.forEach { publish(id, it) }
        approvalEvents.forEach { publish(id, it) }
        val settled = settlePending(id, target)
        if (ended != null && settled == 0 && !hasPendingTurns(id)) {
            synchronized(target) { target.terminal(ended.generationId) }?.let { publishRemoteTurnTerminal(id, it) }
        }
        activeConversationChanged()
    }

    private fun projectFollowFrame(
        id: String, target: RemoteTimelineProjection, frame: JsonValue, approvals: List<VerifiedConversationEvent>,
    ): Pair<List<VerifiedConversationEvent>, RemoteFollowTurnEnd?> = synchronized(target) {
        val result = target.applyFollowFrame(frame, approvals)
        if (carrier.supportsAgentQuestions) syncFollowQuestions(id, target, result.second)
        result
    }

    private fun syncFollowQuestions(id: String, target: RemoteTimelineProjection, ended: RemoteFollowTurnEnd?) {
        if (ended == null) {
            if (target.generationState == GenerationState.RUNNING) target.generationId?.let { questions.bindTurn(id, it) }
            return
        }
        // 终态重放不能认领后来到达、尚未绑定轮次的新题。
        if (ended.newTerminal) {
            questions.endTurn(id, ended.generationId, target.generationState == GenerationState.CANCELLED, ended.submittedGenerationId)
        }
    }

    // 预加载只接收会话级待办，旧轮的正文和工具仍由历史读取处理。
    private fun isStalePreloadFrame(id: String, target: RemoteTimelineProjection, frame: JsonValue): Boolean {
        if (frame.isAcpTaskUpdate() || !frame.isAcpTurnUpdate()) return false
        val active = synchronized(target) { target.generationId }
        val turns = pending[id] ?: return false
        return synchronized(turns) { turns.values.any { it.awaitingDispatch && it.requestGeneration == active } }
    }

    private fun recordTurnEnd(id: String, target: RemoteTimelineProjection, ended: RemoteFollowTurnEnd) {
        val notice = streamFailures[id]
        val terminal = synchronized(target) { target.terminal(ended.generationId) }
        if (notice?.sessionNotice == true && terminal?.failure?.containsNotice(notice.failure) == true) {
            streamFailures.remove(id, notice)
        }
        val turns = pending[id] ?: return
        synchronized(turns) {
            turns.values.filter { it.generation == ended.generationId || it.requestGeneration == ended.submittedGenerationId }
                .forEach { it.identityReady.complete(IdentityResolution.TURN_ENDED) }
        }
    }

    private fun updatePendingGeneration(id: String, target: RemoteTimelineProjection) {
        val request = target.clientRequestId ?: return
        val turns = pending[id] ?: return
        synchronized(turns) {
            val turn = turns[request] ?: return
            target.generationId?.let { turn.generation = it }
        }
    }

    private fun hasPendingTurns(id: String): Boolean {
        val turns = pending[id] ?: return false
        return synchronized(turns) { turns.isNotEmpty() }
    }

    private suspend fun publish(id: String, event: VerifiedConversationEvent) {
        current()
        if (event is VerifiedConversationEvent.MessageAccepted) {
            if (acceptedUserMessages.putIfAbsent(id to event.correlationId, event.messageId) != null) return
        }
        if (event is VerifiedConversationEvent.TimelineUpsert &&
            ContextInjectionFilter.classifySender(event.message.sender) == ContextInjectionFilter.SenderRole.USER
        ) {
            event.message.clientMessageId?.let { clientId ->
                publish(id, VerifiedConversationEvent.MessageAccepted("user-accepted:${clientId.value}", event.occurredAt,
                    event.message.id, clientId.value, ConversationId(id)))
            }
        }
        onEvent(workspace.endpoint.key, event)
        current()
        for (channel in eventSubscribers.toList()) {
            val ack = CompletableDeferred<Unit>()
            inFlightEventBarriers.update { it + 1 }
            ack.invokeOnCompletion { inFlightEventBarriers.update { count -> (count - 1).coerceAtLeast(0) } }
            try {
                channel.send(DispatchedEvent(event, ack))
            } catch (_: ClosedSendChannelException) {
                ack.complete(Unit)
            } catch (cancelled: CancellationException) {
                ack.complete(Unit)
                currentCoroutineContext().ensureActive()
            }
        }
    }
    override fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent> = flow {
        val channel = Channel<DispatchedEvent>(
            capacity = Channel.RENDEZVOUS,
            onUndeliveredElement = { it.ack.complete(Unit) },
        )
        eventSubscribers.add(channel)
        try {
            for (item in channel) {
                try {
                    emit(item.event)
                } finally {
                    item.ack.complete(Unit)
                }
            }
        } finally {
            eventSubscribers.remove(channel)
            channel.cancel()
        }
    }
    override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance =
        submitMessage(activeConversationId() ?: throw RemoteSessionException("CONVERSATION_REQUIRED"), message)
    override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
        current()
        ensureFollow(conversationId)
        if (message.delivery == MessageDeliveryMode.STEER) return steerMessage(conversationId, message)
        if (message.delivery == MessageDeliveryMode.QUEUE) {
            val queuedResult = withSessionLock(conversationId) {
                val target = projection(conversationId)
                val busy = synchronized(target) { target.generationState in setOf(GenerationState.RUNNING, GenerationState.QUEUED) }
                if (!busy) return@withSessionLock null
                val queue = held.computeIfAbsent(conversationId) { linkedMapOf() }
                synchronized(queue) { queue[message.clientMessageId.value] = message.copy(delivery = MessageDeliveryMode.NORMAL) }
                publish(conversationId, VerifiedConversationEvent.PendingDeliveryUpdated("queue:${message.clientMessageId.value}", clock(),
                    PendingDelivery(message.clientMessageId, ConversationId(conversationId), message.text, message.attachmentIds.size, PendingDeliveryState.QUEUED)))
                MessageAcceptance(message.clientMessageId.value, message.clientMessageId.value, delivery = MessageDeliveryMode.QUEUE, authoritative = false)
            }
            if (queuedResult != null) return queuedResult
        }
        val content = buildList {
            if (message.text.isNotEmpty()) add(obj("type" to "text", "text" to message.text))
            message.attachmentIds.forEach { draftId ->
                try { addAll(attachmentContent(conversationId, draftId)) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: RemoteRpcException) {
                    throw java.io.IOException("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:${failure.code}", failure)
                }
                catch (failure: java.io.IOException) {
                    // 尚未调用 prompt；附件未知不能伪装成消息已发，也不能使下一次创建新附件。
                    throw java.io.IOException("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:${failure.message}", failure)
                }
            }
        }
        if (content.isEmpty()) throw RemoteSessionException("INVALID_MESSAGE")
        val nativeSessionId = RemoteLocalIds.decode(conversationId)
        val prepare = carrier.promptPreparation
        val target = projection(conversationId)
        val requestGeneration = "request:${message.clientMessageId.value}"
        val attemptId = UUID.randomUUID().toString()
        // 明确未送达的提交可沿用原消息身份，重新尝试时需要独立轮次。
        val localGeneration = if (synchronized(target) { target.terminal(requestGeneration) != null }) {
            "$requestGeneration:$attemptId"
        } else requestGeneration
        val turn = PendingTurn(message, batchMembers.remove(message.clientMessageId.value) ?: listOf(message.clientMessageId),
            localGeneration, CompletableDeferred(lifetime), awaitingDispatch = prepare != null,
            attemptId = attemptId)
        val turns = pending.computeIfAbsent(conversationId) { linkedMapOf() }
        synchronized(turns) { check(turns.putIfAbsent(message.clientMessageId.value, turn) == null) { "REMOTE_SUBMISSION_ALREADY_PENDING" } }
        withSessionLock(conversationId) {
            synchronized(target) {
                if (target.generationState !in setOf(GenerationState.RUNNING, GenerationState.QUEUED, GenerationState.OUTCOME_UNKNOWN))
                    target.beginTurn(localGeneration)
            }
            activeConversationChanged()
        }
        scope.launch {
            try {
                if (prepare != null) {
                    if (synchronized(turns) { turns[message.clientMessageId.value] !== turn }) return@launch
                    try {
                        prepare(nativeSessionId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        throw RemoteSessionException("REMOTE_SUBMISSION_NOT_SENT", failure.conversationFailure(), RemoteDeliveryOutcome.NOT_SENT)
                    }
                }
                val model = models[conversationId]
                val result = if (prepare == null) {
                    carrier.prompt(nativeSessionId, message.clientMessageId.value, content, model)
                } else {
                    carrier.dispatchPrompt(nativeSessionId, message.clientMessageId.value, content, model) {
                        withSessionLock(conversationId) {
                            current()
                            if (synchronized(turns) { turns[message.clientMessageId.value] !== turn }) {
                                throw CancellationException("REMOTE_SUBMISSION_CANCELLED")
                            }
                            turn.awaitingDispatch = false
                        }
                    }
                }
                current()
                val nativeTurn = result.at("turn")
                val explicitGeneration = nativeTurn?.nonBlankText("id") ?: result.nonBlankText("generationId") ?: result.nonBlankText("turnId")
                val stopReason = result.text("stopReason")
                if (result.flag("accepted") == false && stopReason != "cancelled") {
                    throw RemoteSessionException("REMOTE_PROMPT_NOT_ACCEPTED", remoteConversationFailure(result), RemoteDeliveryOutcome.REJECTED)
                }
                val settledInLock = withSessionLock(conversationId) {
                    val nativeGeneration = synchronized(target) {
                        explicitGeneration ?: target.resolveGeneration(turn.generation)
                    }
                    turn.generation = nativeGeneration
                    val identified = synchronized(target) {
                        val (earlyEvents, earlyTerminal) = target.acceptPromptGeneration(localGeneration, nativeGeneration)
                        if (carrier.supportsAgentQuestions && earlyTerminal != null) {
                            questions.endTurn(conversationId, nativeGeneration, earlyTerminal.state == GenerationState.CANCELLED, localGeneration)
                        }
                        val userItem = if (carrier.backend == "codex" && result.at("turn")?.text("id") != null) {
                            result.at("turn")?.array("items").orEmpty().filter {
                                it.text("type") == "userMessage" && !RemoteBodyVisibility.isHidden(it)
                            }.singleOrNull()?.nonBlankText("id")
                        } else null
                        earlyEvents + (userItem?.let { target.bindUserRequest(it, message.clientMessageId) } ?: emptyList())
                    }
                    identified.forEach { publish(conversationId, it) }
                    turn.identityReady.complete(IdentityResolution.PROMPT_FINISHED)
                    val stillCurrent = synchronized(turns) { turns[message.clientMessageId.value] === turn }
                    if (stillCurrent) {
                        val terminal = when {
                            result.flag("accepted") == false && stopReason == "cancelled" -> GenerationState.CANCELLED
                            stopReason == "error" || nativeTurn?.text("status") == "failed" -> GenerationState.FAILED
                            else -> null
                        }
                        if (terminal != null) {
                            val detail = if (terminal == GenerationState.FAILED) remoteConversationFailure(nativeTurn ?: result) else null
                            synchronized(target) { target.finishSubmission(nativeGeneration, terminal, detail, clock()) }
                                .forEach { publish(conversationId, it) }
                        } else {
                            val revision = nextStatusRevision()
                            turn.members.forEach { member -> publish(conversationId, VerifiedConversationEvent.MessageStatus(turn.eventId("accepted", member), clock(),
                                ConversationId(conversationId), acceptedUserMessages[conversationId to member.value] ?: member.value,
                                member, AgentMessageStatus.DELIVERED, revision, null, nativeGeneration)) }
                        }
                        // 流可先于 RPC 回执完成；用持久到本连接结束的终态事实再次核对，而不是重启该轮。
                        settlePending(conversationId, target)
                    }
                    activeConversationChanged()
                    stillCurrent
                }
                if (settledInLock) retryPendingDeliveries(conversationId)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (cause: Exception) {
                // 已发出的 mutation 没有回执时保持原提交身份，不能画成可盲目重发的确定失败。
                val detail = cause.conversationFailure() ?: ConversationFailure(ConversationFailureOrigin.UNKNOWN)
                val delivery = when (cause) {
                    is RemoteRpcException -> cause.deliveryOutcome.takeIf {
                        cause.origin == RemoteRpcFailureOrigin.REMOTE ||
                            it != RemoteDeliveryOutcome.REJECTED
                    }
                    is RemoteSessionException -> cause.deliveryOutcome
                    else -> null
                }
                val rpcCode = (cause as? RemoteRpcException)?.code
                val rejected = delivery == RemoteDeliveryOutcome.NOT_SENT ||
                    delivery == RemoteDeliveryOutcome.REJECTED && rpcCode !in HOST_DELIVERY_UNKNOWN && detail.code !in HOST_DELIVERY_UNKNOWN
                val settled = withSessionLock(conversationId) {
                    if (synchronized(turns) { turns[message.clientMessageId.value] !== turn }) return@withSessionLock false
                    if (rejected) {
                        val generationId = synchronized(target) { target.resolveGeneration(turn.generation) }
                        val events = synchronized(target) { target.finishSubmission(generationId, GenerationState.FAILED, detail, clock()) }
                        // 未受理的消息只写入投递失败，消息状态事件会被镜像当作受理凭据。
                        settlePending(conversationId, target, unacceptedTurn = turn)
                        val code = if (delivery == RemoteDeliveryOutcome.NOT_SENT) "REMOTE_SUBMISSION_NOT_SENT" else "REMOTE_SUBMISSION_REJECTED"
                        turn.members.forEach { member -> publish(conversationId, VerifiedConversationEvent.PendingDeliveryUpdated(turn.eventId("rejected", member), clock(),
                            PendingDelivery(member, ConversationId(conversationId), message.text, message.attachmentIds.size,
                                PendingDeliveryState.FAILED, code, generationId, detail))) }
                        // 先落盘本次未送达的事实，再让失败卡和跟踪器允许工作台重试。
                        events.forEach { publish(conversationId, it) }
                    } else {
                        synchronized(target) {
                            if (target.generationId == localGeneration) target.markUnknown()
                        }
                        turn.members.forEach { member -> publish(conversationId, VerifiedConversationEvent.PendingDeliveryUpdated(turn.eventId("unknown", member), clock(),
                            PendingDelivery(member, ConversationId(conversationId), message.text, message.attachmentIds.size,
                                PendingDeliveryState.OUTCOME_UNKNOWN, "REMOTE_SUBMISSION_OUTCOME_UNKNOWN", localGeneration, detail))) }
                    }
                    turn.identityReady.complete(IdentityResolution.PROMPT_FINISHED)
                    activeConversationChanged()
                    rejected
                }
                if (settled) retryPendingDeliveries(conversationId)
            } finally {
                // 身份等待依赖原 prompt 的成功、失败和超时；连接关闭由父任务直接取消。
                if (!turn.identityReady.isCompleted) turn.identityReady.complete(IdentityResolution.PROMPT_FINISHED)
            }
        }
        return MessageAcceptance(message.clientMessageId.value, message.clientMessageId.value, localGeneration,
            message.delivery, authoritative = false)
    }
    private suspend fun settlePending(id: String, target: RemoteTimelineProjection, unacceptedTurn: PendingTurn? = null): Int {
        val turns = pending[id] ?: return 0
        val entries = synchronized(turns) { turns.values.mapNotNull { turn ->
            synchronized(target) { target.terminal(turn.generation) }?.let { turn to it }
        } }
        if (entries.isEmpty()) return 0
        var settled = 0
        entries.forEach { (entry, terminal) ->
            if (synchronized(turns) { turns.remove(entry.message.clientMessageId.value) } !== entry) return@forEach
            settled++
            if (terminal.state in setOf(GenerationState.CANCELLED, GenerationState.FAILED, GenerationState.COMPLETED)) {
                publishedTurnTerminals += id to terminal.generationId
            }
            if (entry === unacceptedTurn) return@forEach
            if (terminal.state == GenerationState.CANCELLED) {
                publish(id, VerifiedConversationEvent.GenerationCancelled(entry.eventId("cancelled"), terminal.occurredAt,
                    terminal.generationId, ConversationId(id)))
                return@forEach
            }
            val status = when (terminal.state) {
                GenerationState.COMPLETED -> AgentMessageStatus.COMPLETED
                GenerationState.FAILED -> AgentMessageStatus.FAILED
                else -> return@forEach
            }
            val revision = nextStatusRevision()
            entry.members.forEach { member -> publish(id, VerifiedConversationEvent.MessageStatus(entry.eventId("terminal", member), terminal.occurredAt, ConversationId(id),
                acceptedUserMessages[id to member.value] ?: member.value, member, status, revision,
                if (status == AgentMessageStatus.FAILED) AgentMessageErrorCode.AGENT_REQUEST_FAILED else null, terminal.generationId, terminal.failure)) }
        }
        return settled
    }
    /** 远端或恢复流中观测到的非本机发起轮次结束时，向持久化/通知宿补发同轮次终态事件。 */
    private suspend fun publishRemoteTurnTerminal(id: String, terminal: RemoteTimelineProjection.TerminalReceipt) {
        current()
        val event = when (terminal.state) {
            GenerationState.CANCELLED -> VerifiedConversationEvent.GenerationCancelled(
                "remote-cancelled:${terminal.generationId}", terminal.occurredAt, terminal.generationId, ConversationId(id),
            )
            GenerationState.COMPLETED, GenerationState.FAILED -> {
                val status = if (terminal.state == GenerationState.FAILED) AgentMessageStatus.FAILED else AgentMessageStatus.COMPLETED
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(terminal.generationId.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
                val syntheticUser = "remote-turn-$digest"
                VerifiedConversationEvent.MessageStatus(
                    "remote-terminal:${terminal.generationId}", terminal.occurredAt, ConversationId(id),
                    syntheticUser, ClientMessageId(syntheticUser), status, 2,
                    if (status == AgentMessageStatus.FAILED) AgentMessageErrorCode.AGENT_REQUEST_FAILED else null,
                    terminal.generationId,
                    terminal.failure,
                )
            }
            else -> return
        }
        if (publishedTurnTerminals.add(id to terminal.generationId)) onEvent(workspace.endpoint.key, event)
    }
    override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance =
        submitBatch(batch.clientConversationId ?: activeConversationId() ?: throw RemoteSessionException("CONVERSATION_REQUIRED"), batch)
    override suspend fun submitBatch(conversationId: String, batch: MessageBatch): BatchAcceptance {
        if (batch.messages.isEmpty()) throw RemoteSessionException("INVALID_MESSAGE")
        val first = batch.messages.first()
        val combined = first.copy(text = batch.messages.joinToString("\n") { it.text },
            attachmentIds = batch.messages.flatMap { it.attachmentIds })
        batchMembers[first.clientMessageId.value] = batch.messages.map { it.clientMessageId }
        val result = submitMessage(conversationId, combined)
        return BatchAcceptance(batch.batchId, batch.messages.associate { it.clientMessageId.value to result.messageId }, result.generationId, result.authoritative)
    }
    override suspend fun pendingDeliveries(conversationId: String): List<PendingDelivery> = held[conversationId]?.let { queue ->
        synchronized(queue) { queue.values.map { PendingDelivery(it.clientMessageId, ConversationId(conversationId), it.text, it.attachmentIds.size, PendingDeliveryState.QUEUED) } }
    }.orEmpty()
    override suspend fun retryPendingDeliveries(conversationId: String) {
        // 附件准备会挂起；同会话的其他触发者必须等队首建立任务后再判断是否继续。
        deliveryLocks.computeIfAbsent(conversationId) { Mutex() }.withLock {
            if (projection(conversationId).generationState in setOf(GenerationState.RUNNING, GenerationState.QUEUED, GenerationState.OUTCOME_UNKNOWN)) return@withLock
            val queue = held[conversationId] ?: return@withLock
            val next = synchronized(queue) { queue.entries.firstOrNull()?.also { queue.remove(it.key) }?.value } ?: return@withLock
            submitMessage(conversationId, next)
        }
    }
    override suspend fun retryAllPendingDeliveries() { held.keys.toList().forEach { retryPendingDeliveries(it) } }
    override suspend fun steerMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
        current()
        if (SessionCapability.STEER !in carrier.capabilities || message.attachmentIds.isNotEmpty()) throw RemoteSessionException("STEERING_UNSUPPORTED")
        val generation = projection(conversationId).generationId ?: throw RemoteSessionException("NO_RUNNING_GENERATION")
        carrier.steer(RemoteLocalIds.decode(conversationId), generation, message.clientMessageId.value, message.text)
        current()
        return MessageAcceptance(message.clientMessageId.value, message.clientMessageId.value, generation, MessageDeliveryMode.STEER, false)
    }
    override suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult {
        val id = activeConversationId() ?: return CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        return cancelGeneration(id, generationId, requestId)
    }
    override suspend fun cancelGeneration(conversationId: String, generationId: String, requestId: String): CancelGenerationResult {
        current()
        if (SessionCapability.CANCEL !in carrier.capabilities) return CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        val target = projection(conversationId)
        if (carrier.promptPreparation != null && cancelUndispatchedTurn(conversationId, generationId, target)) {
            scope.launch { retryPendingDeliveries(conversationId) }
            return CancelGenerationResult(CancelGenerationOutcome.CANCELLED)
        }
        val identity = synchronized(target) {
            // Codex 的 start 通知不含 clientRequestId，只有本次 prompt 回执可以绑定临时身份。
            // 允许已显示真实 turn 的同轮临时请求继续等待，但绝不借用该 turn 发中断。
            val unresolved = target.isUnconfirmedGeneration(generationId)
            if (!unresolved || carrier.backend != "codex") {
                target.cancellationGeneration(generationId) ?: throw RemoteSessionException("STALE_GENERATION")
            } else if (target.generationState !in setOf(GenerationState.QUEUED, GenerationState.RUNNING, GenerationState.OUTCOME_UNKNOWN)) {
                throw RemoteSessionException("STALE_GENERATION")
            }
            unresolved
        }
        if (carrier.backend == "codex" && identity) {
            val turns = pending[conversationId] ?: throw RemoteSessionException("STALE_GENERATION")
            val request = synchronized(turns) { turns.values.firstOrNull { it.requestGeneration == generationId } }
                ?: throw RemoteSessionException("STALE_GENERATION")
            if (request.identityReady.await() == IdentityResolution.TURN_ENDED) throw RemoteSessionException("STALE_GENERATION")
            current()
        }
        val nativeGeneration = synchronized(target) {
            if (carrier.backend == "codex" && target.isUnconfirmedGeneration(generationId)) {
                if (target.generationState !in setOf(GenerationState.QUEUED, GenerationState.RUNNING, GenerationState.OUTCOME_UNKNOWN))
                    throw RemoteSessionException("STALE_GENERATION")
                return CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN, "REMOTE_GENERATION_UNCONFIRMED")
            }
            target.cancellationGeneration(generationId) ?: throw RemoteSessionException("STALE_GENERATION")
        }
        // 此处到载体调用之间没有挂起；仅 session/cancel 的后端不提供服务端原子轮次比较。
        carrier.interrupt(RemoteLocalIds.decode(conversationId), nativeGeneration)
        current()
        return CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN)
    }
    private suspend fun cancelUndispatchedTurn(id: String, generationId: String, target: RemoteTimelineProjection): Boolean =
        withSessionLock(id) {
            current()
            val active = synchronized(target) { target.cancellationGeneration(generationId) } ?: return@withSessionLock false
            val turns = pending[id] ?: return@withSessionLock false
            val preparing = synchronized(turns) {
                turns.values.firstOrNull { it.awaitingDispatch && it.generation == active }
            } ?: return@withSessionLock false
            preparing.identityReady.complete(IdentityResolution.TURN_ENDED)
            synchronized(target) { target.finishSubmission(active, GenerationState.CANCELLED, null, clock()) }
                .forEach { publish(id, it) }
            settlePending(id, target)
            activeConversationChanged()
            true
        }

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

    private suspend fun submitQuestionAction(
        conversationId: String, questionId: AgentQuestionId, action: AgentQuestionAction, activeThread: () -> String?,
    ): Boolean = questions.submit(conversationId, questionId, action) {
        isCurrent() && activeThread() == conversationId
    }

    override suspend fun submitApprovalDecision(approvalId: ApprovalId, choice: ApprovalChoice): ApprovalSubmissionResult =
        submitApprovalDecision(approvalId, choice, activeConversationId)

    private suspend fun submitApprovalDecision(
        approvalId: ApprovalId,
        choice: ApprovalChoice,
        activeThread: () -> String?,
    ): ApprovalSubmissionResult {
        if (SessionCapability.APPROVAL !in carrier.capabilities || choice !in setOf(ApprovalChoice.ONCE, ApprovalChoice.DENY)) {
            return ApprovalSubmissionResult(ApprovalSubmissionOutcome.UNSUPPORTED)
        }
        return approvals.submit(approvalId, choice) { id ->
            lifetime.isActive && carrier.channel.scope == connectionScope && activeThread() == id
        }
    }
    override suspend fun updateTitle(conversationId: String, title: String): Boolean { current(); carrier.rename(RemoteLocalIds.decode(conversationId), title); current(); return true }
    override suspend fun setArchived(conversationId: String, archived: Boolean) { current(); carrier.archive(RemoteLocalIds.decode(conversationId), archived); current() }
    suspend fun modelCatalog(sessionId: String): RemoteModelCatalog {
        current()
        val nativeId = RemoteLocalIds.decode(sessionId)
        if (carrier.backend != "codex") return carrier.models(nativeId).also { current() }
        val requests = codexModelRequests.computeIfAbsent(sessionId) { CodexModelRequests() }
        val request = synchronized(requests) { (++requests.sequence).also { requests.latestCatalogRequest = it } }
        val catalog = carrier.models(nativeId)
        return synchronized(requests) {
            current()
            if (request > (requests.latestCompletedCatalog?.request ?: 0L)) {
                requests.latestCompletedCatalog = CodexCatalogSnapshot(request, catalog)
            }
            val selected = models[sessionId] ?: return@synchronized catalog
            // 最新刷新可调整比它更早发起的点选，回执顺序不能改变该优先级。
            val canUpdateSelection = request == requests.latestCatalogRequest && requests.appliedSelection < request
            val available = catalog.availableCodexSelection(selected)
            if (canUpdateSelection) {
                if (available == null) models.remove(sessionId) else models[sessionId] = available
            }
            if (available == null) catalog else catalog.copy(selected = if (canUpdateSelection) available else selected)
        }
    }

    suspend fun selectModel(sessionId: String, selection: RemoteModelSelection): RemoteModelSelection {
        current()
        val nativeId = RemoteLocalIds.decode(sessionId)
        if (carrier.backend != "codex") {
            val confirmed = carrier.selectModel(nativeId, selection)
            current()
            // 原生 DSH 由 Host 保存会话模型，其他后端继续使用各自的发送参数。
            if (carrier.backend != "harness") models[sessionId] = confirmed
            return confirmed
        }
        val requests = codexModelRequests.computeIfAbsent(sessionId) { CodexModelRequests() }
        val request = synchronized(requests) { ++requests.sequence }
        val validated = carrier.selectModel(nativeId, selection)
        return synchronized(requests) {
            current()
            if (request > requests.appliedSelection) {
                // 点选的线程校验可能比更新的目录回执更晚返回。
                val completed = requests.latestCompletedCatalog
                val available = if (completed != null && completed.request > request) {
                    completed.catalog.availableCodexSelection(validated) ?: throw RemoteSessionException("REMOTE_MODEL_UNAVAILABLE")
                } else validated
                models[sessionId] = available
                requests.appliedSelection = request
            }
            models[sessionId] ?: validated
        }
    }
    suspend fun close() {
        generation.close()
        activeStreamFailure.value = null
        surfaces.forEach(Surface::close)
        eventSubscribers.toList().forEach { it.cancel() }
        eventSubscribers.clear()
        lifetime.cancelAndJoin()
        streamFailures.clear()
        sharedEventFailures.clear()
        questionControlFailures.clear()
        synchronized(commandLock) {
            commandCreations.clear()
            announcedCommands.value = emptyMap()
        }
        sharedStreamHealth.value = StreamHealth.IDLE
        approvals.clear()
        questions.close()
        pending.clear()
        acceptedUserMessages.clear()
        sessionLocks.clear()
        deliveryLocks.clear()
    }
}
