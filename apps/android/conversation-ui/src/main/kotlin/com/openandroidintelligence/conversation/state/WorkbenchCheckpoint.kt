package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.ports.DraftCreationCheckpoint
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class CheckpointFailureNotice(
    val value: String,
    val attempt: Long,
    val draftVersion: Long,
    val failure: Throwable,
)

/** 事件重试跨订阅保留。提示由快照或其他写入负责时，事件只恢复健康态。 */
internal class PendingEventCommit(
    @Volatile var notice: String?,
    val event: VerifiedConversationEvent,
    val failures: Int,
    val commitOnly: Boolean,
)

internal enum class PersistenceFailurePhase { CHECKPOINT_WRITE, CREATION_FLUSH, ATTACHMENT_ARCHIVE, EVENT_COMMIT }

/** 只记录白名单阶段和异常类型；异常 message 可能含正文或凭据，不能写进日志。 */
private fun WorkbenchSession.recordPersistenceFailure(phase: PersistenceFailurePhase, failure: Throwable) {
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
private fun WorkbenchSession.originatedFromCheckpoint(failure: Throwable, origin: Throwable): Boolean {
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

/** 同源快照错误保留原提示归属。其他错误接管通知，无需取消正在进行的事件重试。 */
internal fun WorkbenchSession.reportOtherPersistenceFailure(phase: PersistenceFailurePhase, failure: Throwable): Boolean {
    if (checkpointFailureNotice?.let { originatedFromCheckpoint(failure, it.failure) } == true) return false
    checkpointFailureNotice = null
    pendingEventCommit.value?.notice = null
    recordPersistenceFailure(phase, failure)
    return true
}

internal fun WorkbenchSession.persistCheckpoint() {
    val store=persistence ?: return
    if (closed) return
    val checkpoint = buildCheckpoint()
    if (checkpointAlreadyRequested(checkpoint)) return
    pendingCheckpoint = checkpoint
    if (checkpointJob?.isActive == true) return
    checkpointJob = workScope.launch(start=kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
        var writingCheckpoint: WorkbenchCheckpoint? = null
        var writingAttempt = checkpointAttempt
        timelineLoadResult {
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
        }.onFailure { failure ->
            recordCheckpointWriteFailure(failure, writingAttempt, writingCheckpoint)
        }
    }
}

private fun WorkbenchSession.checkpointAlreadyRequested(checkpoint: WorkbenchCheckpoint): Boolean =
    if (pendingDraftWrites.isNotEmpty()) false
    else if (checkpointJob?.isActive == true) checkpoint == pendingCheckpoint
    else checkpoint == savedCheckpoint && checkpointFailure == null

private suspend fun WorkbenchSession.writeCheckpoint(store: WorkbenchPersistence, checkpoint: WorkbenchCheckpoint) {
    // 失败时保留保存操作，不得产生只有创建号、没有原权限的可恢复提交。
    val selections = pendingDraftWrites.entries.map { it.key to it.value }
    withContext(persistenceDispatcher) {
        selections.forEach { (_, save) -> save.persistSelection() }
        val durable = store as? AwaitableWorkbenchPersistence
        if (durable != null) durable.saveCheckpoint(checkpoint) else store.save(checkpoint)
    }
    selections.forEach { (id, save) -> observeDraftReceipt(id, save) }
}

// 独立等待每份草稿的回执，其他草稿照常保存。确认后沿用原写入队列的报错和重试。
private fun WorkbenchSession.observeDraftReceipt(id: String, save: DraftCreationCheckpoint) {
    if (!pendingDraftWrites.remove(id, save)) return
    val wait = save.awaitReceipt ?: return
    workScope.launch {
        wait()
        if (closed || persistenceRetired) return@launch
        val confirmed = DraftCreationCheckpoint(save.persistSelection)
        if (pendingDraftWrites.putIfAbsent(id, confirmed) == null) persistCheckpoint()
    }
}

private fun WorkbenchSession.recordCheckpointWriteFailure(failure: Throwable, attempt: Long, checkpoint: WorkbenchCheckpoint?) {
    checkpointFailure = failure
    pendingEventCommit.value?.notice = null
    recordPersistenceFailure(PersistenceFailurePhase.CHECKPOINT_WRITE, failure)
    val notice = "LOCAL_SAVE_FAILED:${errorCodeOf(failure)}"
    checkpointFailureNotice = CheckpointFailureNotice(notice, attempt, checkpoint?.draftVersion ?: 0L, failure)
    mutableState.update { it.copy(notice = notice) }
}

private fun WorkbenchSession.finishCheckpointWrite(writingAttempt: Long) {
    checkpointFailure = null
    if (persistenceFailureDiagnostics.remove(PersistenceFailurePhase.CHECKPOINT_WRITE) != null) {
        GatewayLog.d("OaiPersistence", "phase=CHECKPOINT_WRITE result=recovered code=LOCAL_PERSISTENCE_RECOVERED")
    }
    checkpointFailureNotice?.let { failedNotice ->
        // checkpoint 包含所有会话草稿；切换后的新快照也能恢复旧会话，不能只比较当前 threadId。
        val recovered = writingAttempt > failedNotice.attempt &&
            savedCheckpoint?.let { it.draftVersion >= failedNotice.draftVersion } == true
        if (recovered) {
            mutableState.update { current ->
                if (current.notice == failedNotice.value) current.copy(notice = null) else current
            }
            checkpointFailureNotice = null
        }
    }
}

private fun WorkbenchSession.buildCheckpoint(): WorkbenchCheckpoint {
    val ui = mutableState.value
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
        draftExplicit=deferred?.draftExplicit ?: !hasFrozenFirstText(ui, pending),draftVersion=ui.draftVersion,
        composerDrafts=composerDrafts.values.toList(),
        pendingSubmissions=savedPendingSubmissions(),
        localRecoveryDrafts = localSendRecovery.savedDrafts(scopeFactory()),
        failedDraftCreations = savedFailedDraftCreations())
}

// 程序冻结首问会清空输入框。用户改写、主动清空或切页后不能再用原提交回填。
private fun WorkbenchSession.hasFrozenFirstText(ui: WorkbenchUiState, submission: DraftSubmission?): Boolean {
    val frozen = submission ?: return false
    val thread = frozen.conversationId
    if (thread != null && frozen.clientMessageId in atomsFor(thread)) return false
    return ui.draft.isEmpty() && frozen.revision == draftRevision &&
        frozen.ownsActiveContext(activeThreadId, threadEpoch) && !frozen.creationClientId.isNullOrBlank() &&
        frozen.attachmentIds.isEmpty() && frozen.voiceAttempt == null && frozen.text.isNotBlank()
}

private fun WorkbenchSession.savedPendingSubmissions(): List<SavedSubmission> =
    (waitingAttachmentSubmissions.values.map { it.submission } + recoveredAttachmentSubmissions.values)
        .distinctBy { it.clientMessageId }.mapNotNull(DraftSubmission::toSavedSubmission)

private fun WorkbenchSession.retainedDeferredDraft(ui: WorkbenchUiState): WorkbenchCheckpoint? =
    deferredThreadCheckpoint?.takeIf { canKeepDeferredDraft(ui, it) }.also { deferredThreadCheckpoint = it }

private fun WorkbenchSession.canKeepDeferredDraft(ui: WorkbenchUiState, checkpoint: WorkbenchCheckpoint): Boolean =
    !ui.isDraftSession && activeThreadId == null && ui.draft.isEmpty() && ui.attachments.isEmpty() &&
        checkpoint.threadId !in deletedThreads

private fun WorkbenchSession.checkpointAttachments(attachments: List<AttachmentDraft>, pending: DraftSubmission?): List<AttachmentDraft> =
    if (pending?.voiceAttempt == null) attachments else attachments.withoutAttachmentIds(pending.attachmentIds)

internal suspend fun WorkbenchSession.flushPendingPersistence() = persistenceLifecycleMutex.withLock {
    currentCoroutineContext().ensureActive()
    retirementFailure?.let { throw it }
    if (!persistenceRetired) flushOpenPersistence()
}

internal suspend fun WorkbenchSession.flushOpenPersistence() {
    currentCoroutineContext().ensureActive()
    if (persistence==null) return
    persistCheckpoint()
    val saving = checkpointJob
    saving?.join()
    // 等待结束后仍须核对任务是否被取消，防止把未落盘的写入当作成功。
    if (saving?.isCancelled == true) throw java.io.IOException("LOCAL_SAVE_INTERRUPTED")
    checkpointFailure?.let { throw it }
    withContext(persistenceDispatcher) { (persistence as? AwaitableWorkbenchPersistence)?.flush() }
}

internal fun WorkbenchSession.onMirrorRebuilt() {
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
