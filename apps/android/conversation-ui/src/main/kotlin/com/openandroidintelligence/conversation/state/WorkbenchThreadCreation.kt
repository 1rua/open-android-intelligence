package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationCreationDispatch
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.sort
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import java.util.UUID
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 在异步写入创建意图前冻结当前草稿的预选。 */
interface DraftCreationSource {
    fun enterDraft(discardPrevious: Boolean)
    fun reserveDraftCreation(stillOwnsDraft: () -> Boolean): ConversationCreationDispatch?
}

internal suspend fun WorkbenchSession.createGatewayConversation(
    folderId: String? = mutableState.value.selectedFolderId,
    reserved: ConversationCreationDispatch? = null,
    isolated: Boolean = false,
    creationClientId: String? = null,
    attemptRef: CreationAttemptRef? = null,
): Conversation {
    val requestedScope = scopeFactory()
    val attempt = resolveCreationAttempt(requestedScope, folderId, isolated, creationClientId)
    attemptRef?.attempt = attempt
    val recoveringCreation = attempt.mayHaveBeenSent
    // 远端懒创建走普通仓储入口，下面的派发标记会把创建身份与已派发事实合并保存。
    val lazyRemote = lazyDraftCreation && reserved != null
    if (!lazyRemote) {
        GatewayLog.protocolEvidence("create.persistence_started", mapOf("requestId" to attempt.clientId,
            "recoveryOnly" to recoveringCreation))
        flushPendingPersistence()
        GatewayLog.protocolEvidence("create.persistence_completed", mapOf("requestId" to attempt.clientId))
    }
    val conversation = dispatchCreation(attempt, recoveringCreation, reserved, isolated)
    if (!isolated && unconfirmedConversationCreation === attempt) unconfirmedConversationCreation = null
    recordCreatedConversation(attempt, conversation)
    // 懒创建的回执由紧随其后的首次发送检查点一起保存，不重复阻塞发送。
    if (!lazyRemote) timelineLoadResult { flushPendingPersistence() }.onFailure { failure ->
        reportOtherPersistenceFailure(PersistenceFailurePhase.CREATION_FLUSH, failure)
        update { it.copy(notice="LOCAL_SAVE_FAILED:${errorCodeOf(failure)}") }
    }
    retryFolderAssignments()
    return conversation
}

internal fun newCreationClientId(): String = "cconv_" + UUID.randomUUID().toString().replace("-", "")

// 独立创建（晚到附件或离页失败原稿重试）持有专属创建意图，绝不与当前草稿共享锁或预选。
private fun WorkbenchSession.resolveCreationAttempt(
    requestedScope: ConversationScope,
    folderId: String?,
    isolated: Boolean,
    creationClientId: String?,
): ConversationCreationAttempt {
    val scopedFolder = folderId.takeIf { supportsConversationManagement }
    if (isolated) {
        val id = creationClientId ?: newCreationClientId()
        return ConversationCreationAttempt(requestedScope, id, scopedFolder)
    }
    return unconfirmedConversationCreation?.takeIf {
        it.scope == requestedScope && (creationClientId == null || it.clientId == creationClientId)
    } ?: ConversationCreationAttempt(requestedScope, creationClientId ?: newCreationClientId(), scopedFolder)
        .also { unconfirmedConversationCreation = it }
}

private fun WorkbenchSession.recordCreatedConversation(attempt: ConversationCreationAttempt, conversation: Conversation) {
    // 第一次保存会话目录时就让离页原稿指向已确认的会话，避免恢复后再建一次。
    failedDraftCreations.replaceAll { _, failed ->
        if (failed.creationClientId == attempt.clientId && failed.submission.conversationId == null) {
            failed.copy(submission = failed.submission.copy(conversationId = conversation.id.value))
        } else failed
    }
    creationsAwaitingCatalog[attempt.scope to conversation.id.value] =
        ConversationSummary(conversation.id, conversation.title, conversation.createdAt)
    if (attempt.folderId != null) {
        pendingFolderAssignments[conversation.id.value] = attempt.folderId
        folderAssignmentScope = attempt.scope
    }
    // 创建回执和文件夹归类分别提交，后者失败不会撤销创建。
    update { state ->
        state.copy(threads = Loadable.Ready(state.organization.sort(
            (state.threads as? Loadable.Ready)?.value.orEmpty().filterNot { it.id == conversation.id } +
                ConversationSummary(conversation.id, conversation.title, conversation.createdAt))))
    }
}

private suspend fun WorkbenchSession.dispatchCreation(
    attempt: ConversationCreationAttempt,
    recoveringCreation: Boolean,
    reserved: ConversationCreationDispatch?,
    isolated: Boolean = false,
): Conversation {
    val creationContext = currentCoroutineContext().minusKey(Job)
    val markDispatched: suspend () -> Unit = {
        // 传输回调来自 IO；回到控制器调度器再读取和保存工作台状态。
        withContext(creationContext) {
            val previouslyDispatched = attempt.mayHaveBeenSent
            attempt.mayHaveBeenSent = true
            runCatching { flushPendingPersistence() }.onFailure {
                attempt.mayHaveBeenSent = previouslyDispatched
            }.getOrThrow()
        }
    }
    return when {
        // 独立建会话直连专属仓储入口，绕过当前草稿锁与预选。
        isolated -> repository.createIsolatedConversation(attempt.scope, attempt.clientId)
        recoveringCreation && repository is com.openandroidintelligence.conversation.ports.ConversationCreationRecovery ->
            repository.recoverConversationCreation(attempt.scope, attempt.clientId)
        reserved != null -> reserved.createConversation(attempt.scope, attempt.clientId, markDispatched)
        repository is ConversationCreationDispatch ->
            repository.createConversation(attempt.scope, attempt.clientId, markDispatched)
        else -> {
            // 旧仓储没有更细发送边界，只能在调用前保守持久化。
            markDispatched()
            repository.createConversation(attempt.scope, attempt.clientId)
        }
    }
}

/** 刷新只重试归类，避免重复创建会话。 */
internal fun WorkbenchSession.retryFolderAssignments() {
    if (closed || !allowSending || !supportsConversationManagement || pendingFolderAssignments.isEmpty() || folderAssignmentJob?.isActive == true) return
    val requestedScope = folderAssignmentScope ?: return
    if (requestedScope != scopeFactory()) return
    folderAssignmentJob = workScope.launch {
        processFolderAssignments(requestedScope)
    }
}

private suspend fun WorkbenchSession.processFolderAssignments(requestedScope: ConversationScope) {
    var changed = false
    val attempted = mutableSetOf<String>()
    while (true) {
        val (threadId, folderId) = pendingFolderAssignments.entries.firstOrNull { it.key !in attempted } ?: break
        attempted.add(threadId)
        timelineLoadResult {
            if (!assignPendingFolder(requestedScope, threadId, folderId)) return
            if (pendingFolderAssignments[threadId] == folderId) pendingFolderAssignments.remove(threadId)
            changed = true
            update { it }
            flushPendingPersistence()
        }.onFailure { failure ->
            update { it.copy(notice = "CONVERSATION_MANAGEMENT_FAILED:${errorCodeOf(failure)}") }
        }
    }
    if (changed) refreshThreads()
}

private suspend fun WorkbenchSession.assignPendingFolder(requestedScope: ConversationScope, threadId: String, folderId: String): Boolean {
    organizationMutationEpoch++
    threadRequestEpoch++
    return commitOrganizationChange(requestedScope) { organization ->
        // 文件夹可能已被手动修改或删除，确认仍归属本次操作后再提交。
        if (pendingFolderAssignments[threadId] != folderId || threadId in deletedThreads ||
            organization.folders.none { it.folderId == folderId } || organization.assignments[threadId] != null) organization
        else organization.copy(assignments = organization.assignments + (threadId to folderId))
    }
}

internal fun WorkbenchSession.creationBlocksActiveThread(): Boolean =
    (mutableState.value.creatingThread && mutableState.value.creationSourceThreadId == activeThreadId) ||
        pendingCreation?.let { it.sourceThreadId == activeThreadId } == true

/** 已发送的草稿继续在原会话完成。下一个草稿只等它释放创建检查点，不能复用其会话身份。 */
private fun WorkbenchSession.detachDraftCreation(prepareRemote: Boolean): Boolean {
    val previous = bootstrapJob?.takeIf { it.isActive }
    preserveInFlightDraftCreation(previous)
    if (prepareRemote) (repository as? DraftCreationSource)?.enterDraft(discardPrevious = previous != null)
    if (previous != null) {
        creationSendJob = previous
        bootstrapJob = null
        bootstrapJobEpoch = null
        bootstrapAttemptRef = null
    }
    return previous != null
}

/** 立即切入本地空白草稿页。宿主可异步准备本次首发的会话和选项。 */
internal fun WorkbenchSession.startDraftThread(folderId: String? = null, prepareRemote: Boolean = true) {
    if (closed || retiring || mutableState.value.managingThreads) return
    val targetFolderId = folderId ?: mutableState.value.selectedFolderId
    val detached = detachDraftCreation(prepareRemote)
    rememberActiveTimeline()
    rememberComposerDraft()
    attachmentTargetRevision++
    timelineJob?.cancel()
    disarmReplyWatchdog()
    detachPendingSubmissionForDraft()
    clearOpeningMirror()
    resetOpeningHistoryState()
    threadEpoch++
    activeThreadId = null
    if (detached) {
        composerDrafts.remove(null)
        selectedDraftCommands.remove(null)
    }
    val savedDraft = composerDrafts[null]
    failedSubmission = recoveredComposerSubmission(savedDraft?.attachments.orEmpty())
    draftRevision = savedDraft?.revision ?: 0L
    publishDraftSession(targetFolderId, savedDraft)
    attachmentCoordinator?.let { coordinator ->
        mutableState.value.attachments.forEach { observeAttachment(coordinator, it.id.value) }
    }
    onActiveThreadChanged(null)
    loadCatalog()
}

// 若上一份空白草稿已有冻结待传附件，仅解除当前页引用，防止取消它并把附件泄漏到新草稿页。
private fun WorkbenchSession.detachPendingSubmissionForDraft() {
    if (pendingSubmission?.clientMessageId in waitingAttachmentSubmissions) pendingSubmission = null
    else cancelPendingSubmission()
}

private fun WorkbenchSession.resetOpeningHistoryState() {
    historyWindow.reset()
    openingHistoryEpoch = null
    unverifiedRecentHistoryEpoch = null
    historyFailureFallbackEpoch = null
    openingPresentationIdentities.clear()
    openingSubmissionClients.clear()
    openingLiveFailureMessageIds.clear()
    openingLiveFailureReceiptIds.clear()
}

private fun WorkbenchSession.publishDraftSession(targetFolderId: String?, savedDraft: SavedComposerDraft?) {
    update {
        it.copy(
            activeThreadId = null,
            isDraftSession = true,
            draftTargetFolderId = targetFolderId,
            activeThreadTitle = "",
            draft = savedDraft?.text.orEmpty(),
            attachments = savedDraft?.attachments.orEmpty(),
            draftEpoch = it.draftEpoch + 1,
            timelineRequestEpoch = threadEpoch,
            timelineOpenedAtNs = 0L,
            timelineDataSource = null,
            historyWindow = WorkbenchHistoryWindowState(),
            openingSubmissionRows = emptyList(),
            timeline = Loadable.Empty,
            historyHydrated = true,
            pendingBatch = emptyList(),
            pendingDeliveries = emptyList(),
            generation = GenerationState.IDLE,
            composer = ComposerState.EDITING,
            streamFailureDetail = null,
            notice = null,
        )
    }
}

internal fun WorkbenchSession.createThread() {
    if (lazyDraftCreation) {
        startDraftThread()
        return
    }
    GatewayLog.protocolEvidence("create.clicked", mapOf("closed" to closed,
        "controllerActive" to controllerJob.isActive, "managingThreads" to mutableState.value.managingThreads,
        "creatingThread" to mutableState.value.creatingThread, "bootstrapping" to (bootstrapJob?.isActive == true)))
    if (closed || retiring || mutableState.value.managingThreads || mutableState.value.creatingThread || bootstrapJob?.isActive == true) return
    attachmentTargetRevision++
    val sourceThreadId = activeThreadId
    val sourceEpoch = threadEpoch
    val targetFolderId = mutableState.value.selectedFolderId
    cancelPendingSubmission()
    update { it.copy(creatingThread=true,creationSourceThreadId=sourceThreadId,notice=null) }
    creationSendJob = workScope.launch {
        timelineLoadResult {
            val conversation = createGatewayConversation(targetFolderId)
            currentCoroutineContext().ensureActive()
            update { it.copy(creatingThread=false,creationSourceThreadId=null) }
            refreshThreads()
            // 创建期间若用户已切换会话，则保留新位置。
            if (threadEpoch == sourceEpoch && activeThreadId == sourceThreadId) {
                val transferredComposer = SavedComposerDraft(conversation.id.value,mutableState.value.draft,draftRevision,mutableState.value.editableAttachments)
                composerDrafts[conversation.id.value] = transferredComposer
                openThread(conversation.id.value)
                update { it.copy(activeThreadTitle=ContextInjectionFilter.sanitizeTitleText(conversation.title)) }
                GatewayLog.protocolEvidence("create.ui_applied", mapOf("conversationId" to conversation.id.value))
            }
        }.onFailure { cause ->
            update { it.copy(creatingThread=false,creationSourceThreadId=null,
                notice="CONVERSATION_CREATE_FAILED:${errorCodeOf(cause)}") }
            refreshThreads()
        }
    }
}

internal fun WorkbenchSession.cancelThreadCreation() {
    if (!mutableState.value.creatingThread) return
    creationSendJob?.cancel()
    if (pendingCreation != null) abandonAgentThreadCreation("CONVERSATION_CREATE_CANCELLED:USER_CANCELLED")
    update { it.copy(creatingThread=false,creationSourceThreadId=null,notice="CONVERSATION_CREATE_CANCELLED:USER_CANCELLED") }
}

/** 首次发送与手动新建均向网关申请权威会话身份；仅同草稿代次共享一次创建。 */
internal fun WorkbenchSession.bootstrapConversationForFirstMessage(
    optimisticEntry: TimelineEntry?,
    sourceEpoch: Long = threadEpoch,
    targetFolderId: String? = mutableState.value.draftTargetFolderId ?: mutableState.value.selectedFolderId,
    creationClientId: String? = null,
    attemptRef: CreationAttemptRef = CreationAttemptRef(),
): Deferred<Result<String>> {
    bootstrapJob?.takeIf { it.isActive && bootstrapJobEpoch == sourceEpoch }?.let {
        attemptRef.attempt = bootstrapAttemptRef?.attempt
        return it
    }
    val predecessor = creationSendJob?.takeIf { lazyDraftCreation }
    val reserved = reserveDraft(sourceEpoch)
    return workScope.async {
        timelineLoadResult {
            if (predecessor != null) awaitPreviousDraft(predecessor)
            val conversation = createGatewayConversation(targetFolderId, reserved, creationClientId = creationClientId, attemptRef = attemptRef)
            if (activeThreadId != null || threadEpoch != sourceEpoch) {
                refreshThreads()
                return@async Result.success(conversation.id.value)
            }
            bindFirstMessage(conversation, optimisticEntry, creationClientId)
            conversation.id.value
        }.onFailure {
            clearFailedBootstrapAttempt(sourceEpoch, attemptRef.attempt)
        }
    }.also {
        bootstrapJob = it
        bootstrapJobEpoch = sourceEpoch
        bootstrapAttemptRef = attemptRef
    }
}

// 切走后的旧失败只释放当前会话持有的同一创建意图；原创建号保留在 attemptRef 供失败原稿重试沿用。
private fun WorkbenchSession.clearFailedBootstrapAttempt(
    sourceEpoch: Long,
    failedAttempt: ConversationCreationAttempt?,
) {
    if (lazyDraftCreation && threadEpoch != sourceEpoch &&
        failedAttempt != null && unconfirmedConversationCreation === failedAttempt
    ) {
        unconfirmedConversationCreation = null
    }
}

/** 切走后晚到附件或非当前草稿重试走专属独立创建，绝不碰当前页面的 bootstrapJob 与预选。 */
internal fun WorkbenchSession.createIsolatedConversationAsync(
    targetFolderId: String?,
    creationClientId: String? = null,
    attemptRef: CreationAttemptRef = CreationAttemptRef(),
): Deferred<Result<String>> = workScope.async {
    timelineLoadResult {
        createGatewayConversation(
            folderId = targetFolderId,
            reserved = null,
            isolated = true,
            creationClientId = creationClientId,
            attemptRef = attemptRef,
        ).id.value.also { refreshThreads() }
    }
}

/** 在派发协程排队前固定本次建会话路径，防止切页或离页重试串用其他草稿的预选与锁。 */
internal fun resolveSubmissionCreation(
    session: WorkbenchSession,
    submission: DraftSubmission,
    attemptRef: CreationAttemptRef,
): Deferred<Result<String>>? = when {
    submission.conversationId != null || submission.isolatedThreadEpoch != null -> null
    submission.usesCurrentDraftCreation(session.activeThreadId, session.threadEpoch) ->
        if (session.lazyDraftCreation) {
            session.bootstrapConversationForFirstMessage(
                optimisticEntry = submission.optimisticEntry,
                sourceEpoch = requireNotNull(submission.draftSourceEpoch),
                targetFolderId = submission.draftTargetFolderId,
                creationClientId = submission.creationClientId,
                attemptRef = attemptRef,
            )
        } else null
    submission.creationClientId != null ||
        (submission.draftSourceEpoch != null && submission.draftSourceEpoch != session.threadEpoch) ->
        session.createIsolatedConversationAsync(submission.draftTargetFolderId, submission.creationClientId, attemptRef)
    else -> null
}

private suspend fun WorkbenchSession.awaitPreviousDraft(previous: Job) {
    previous.join()
    // 即使前一份草稿已提前失败，新草稿也只能使用自己的创建意图。
    if (creationSendJob === previous) creationSendJob = null
    unconfirmedConversationCreation = null
}

private fun WorkbenchSession.reserveDraft(sourceEpoch: Long) =
    (repository as? DraftCreationSource)?.reserveDraftCreation {
        !closed && !retiring && threadEpoch == sourceEpoch && activeThreadId == null
    }

private fun WorkbenchSession.bindFirstMessage(
    conversation: Conversation, optimisticEntry: TimelineEntry?, creationClientId: String?,
) {
    // 发布会话号时同步交接原稿，避免在读取发送记录期间保存出没有归属的首问。
    val first = failedSubmission
    if (creationClientId != null && first?.creationClientId == creationClientId && first.usesCurrentDraftCreation(activeThreadId, threadEpoch)) {
        failedSubmission = first.copy(conversationId = conversation.id.value)
    }
    activeThreadId = conversation.id.value
    mirrored.clear(); streamPresentations.clear()
    renderedEntryCache.clear()
    mirroredRevisions.clear()
    composerDrafts.remove(null)
    timelineJob?.cancel()
    update { state ->
        // 发送记录落盘前保留首次提交的占位行。
        val pending = optimisticEntry?.let(::listOf).orEmpty()
        state.copy(
            activeThreadId = conversation.id.value,
            isDraftSession = false,
            draftTargetFolderId = null,
            activeThreadTitle = ContextInjectionFilter.sanitizeTitleText(conversation.title),
            timelineRequestEpoch = threadEpoch,
            timeline = if (pending.isEmpty()) Loadable.Empty else Loadable.Ready(renderTimeline(pending)),
            pendingBatch = pending,
            notice = null,
        )
    }
    onActiveThreadChanged(conversation.id.value)
    loadCatalog()
    observeThreadEvents()
    refreshThreads()
}
