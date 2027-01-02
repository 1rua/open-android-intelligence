package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.batch.DebouncePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun WorkbenchSession.close() {
    if (closed) return
    if (!retiring) readingProgress.requestFlush()
    endLocalSendRecovery()
    cancelLocalRecoveryDraft(restoreComposer = false)
    closingJobs=controllerJob.children.toList()
    closed = true
    commandFeedback.value = null
    pendingCommands.clear()
    activeWork.clear()
    historyWindow.reset()
    mutableState.update { it.copy(isOnline=false, localSendRecoveryActive=false, agentQuestions=emptyList(),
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

internal suspend fun WorkbenchSession.closeAndAwait() {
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

private suspend fun WorkbenchSession.retireAndAwait() = persistenceLifecycleMutex.withLock {
    currentCoroutineContext().ensureActive()
    if (persistenceRetired) {
        retirementFailure?.let { throw it }
        return@withLock
    }
    val caller=currentCoroutineContext()[Job]
    // 锁内提交不受调用方取消影响，保存结果后再向调用者传递取消。
    withContext(NonCancellable) {
        var failure = if (closed) checkpointFailure else runCatching { flushOpenPersistence() }
            .exceptionOrNull()?.let(::retirementStorageFailure)
        // 阅读位置独立保存，失败提示不改变发送和事件持久化的收尾结果。
        timelineLoadResult { readingProgress.flush() }.onFailure {
            reportReadingProgressFailure(READING_PROGRESS_WRITE_FAILED, it)
        }
        close()
        closingJobs.distinct().filter { it !== caller }.forEach { it.join() }
        failure = appendRetirementFailure(failure, cancelledSendPersistenceFailure)
        val closeError = runCatching {
            (persistence as? AwaitableWorkbenchPersistence)?.let { store ->
                withContext(persistenceDispatcher) { store.closeStore() }
            }
        }.exceptionOrNull()
        retirementFailure = appendRetirementFailure(failure, closeError)
        persistenceRetired = true
    }
    caller?.ensureActive()
    retirementFailure?.let { throw it }
}

private fun WorkbenchSession.appendRetirementFailure(failure: Throwable?, cause: Throwable?): Throwable? {
    if (cause == null) return failure
    if (failure == null) return retirementStorageFailure(cause)
    if (failure !== cause) failure.addSuppressed(cause)
    return failure
}

private fun WorkbenchSession.retirementStorageFailure(cause: Throwable): Throwable =
    if (cause is CancellationException) java.io.IOException("LOCAL_SAVE_INTERRUPTED", cause) else cause

internal fun WorkbenchSession.updateDebouncePolicy(policy:DebouncePolicy) { batcher.updatePolicy(policy) }
