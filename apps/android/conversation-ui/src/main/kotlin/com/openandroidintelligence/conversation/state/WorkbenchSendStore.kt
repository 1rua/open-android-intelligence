package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 同步界面路径只读投影；未装载状态由 historyHydrated 明确表示。 */
internal fun WorkbenchSession.atomsFor(threadId: String): Map<String,LocalSendAtom> = sendAtomsByThread[threadId].orEmpty()

private fun WorkbenchSession.recoveredAtoms(atoms: List<LocalSendAtom>, localDraftIds: Set<String> = emptySet()) =
    atoms.map { it.afterRestart(localDraftIds) }

/** 构造器由宿主在 IO 调用；仅装载选中线程和明确保留的待恢复批次。 */
internal fun WorkbenchSession.hydrateInitialSendAtoms(threadIds: Set<String>, localDraftIds: Set<String>) {
    threadIds.forEach { threadId ->
        val saved=sendAtomPersistence?.loadSendAtoms(threadId).orEmpty()
        val recovered=recoveredAtoms(saved, localDraftIds)
        if (recovered!=saved) sendAtomPersistence?.saveSendAtoms(threadId,recovered)
        val latest=if (recovered!=saved && sendAtomPersistence!=null) sendAtomPersistence.loadSendAtoms(threadId) else recovered
        sendAtomsByThread[threadId]=latest.associateByTo(linkedMapOf()) { it.clientMessageId.value }
    }
}

internal suspend fun WorkbenchSession.hydrateSendAtoms(threadId: String,refresh: Boolean=false) = sendAtomsMutex.withLock {
    if (!refresh && threadId in sendAtomsByThread) return@withLock
    while (true) {
        val epoch=sendAtomsEpoch
        val saved=loadSendAtomsOnIo(threadId)
        if (epoch!=sendAtomsEpoch) continue
        val latest = recoverInitialAtoms(threadId, saved)
        if (epoch!=sendAtomsEpoch) continue
        currentCoroutineContext().ensureActive()
        check(!closed) { "WORKBENCH_CLOSED" }
        sendAtomsByThread[threadId]=latest.associateByTo(linkedMapOf()) { it.clientMessageId.value }
        latest.forEach(activeWork::atomChanged)
        break
    }
}

// 宿主镜像可能读到另一个工作台正在提交的发送，只恢复自己首次加载的记录。
private suspend fun WorkbenchSession.recoverInitialAtoms(threadId: String, saved: List<LocalSendAtom>): List<LocalSendAtom> {
    if (persistence == null || threadId in sendAtomsByThread) return saved
    val recovered = recoveredAtoms(saved)
    if (recovered == saved) return recovered
    saveAtoms(threadId, recovered)
    return loadSendAtomsOnIo(threadId)
}

internal suspend fun WorkbenchSession.saveAtoms(threadId: String, atoms: List<LocalSendAtom>) {
    val store=sendAtomPersistence ?: return
    withContext(persistenceDispatcher) {
        val durable=store as? AwaitableWorkbenchPersistence
        if (durable!=null) durable.saveSendAtomsDurably(threadId,atoms) else store.saveSendAtoms(threadId,atoms)
    }
}

/** 媒体与发送恢复统一等待磁盘读取，不能依赖 SQLite 明文缓存永远命中。 */
internal suspend fun WorkbenchSession.loadSendAtomsOnIo(threadId: String): List<LocalSendAtom> {
    val store=sendAtomPersistence ?: return atomsFor(threadId).values.toList()
    return withContext(persistenceDispatcher) { store.loadSendAtoms(threadId) }
}

internal suspend fun WorkbenchSession.changeSendAtom(threadId: String, clientId: String, change: (LocalSendAtom?) -> LocalSendAtom?) = sendAtomsMutex.withLock {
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
internal suspend fun WorkbenchSession.persistDispatchBoundary(threadId: String, clients: List<ClientMessageId>) {
    sendAtomsMutex.withLock {
        val existing = loadSendAtomsOnIo(threadId).associateByTo(linkedMapOf()) { it.clientMessageId.value }
        clients.forEach { client ->
            val atom = existing[client.value] ?: error("LOCAL_SEND_ATOM_MISSING")
            check(!atom.isDeleted && atom.submissionState != LocalSubmissionState.ACCEPTED) { "SEND_ATOM_ALREADY_SETTLED" }
            existing[client.value] = atom.copy(
                submissionState = LocalSubmissionState.OUTCOME_UNKNOWN,
                submissionErrorCode = null,
                confirmedNotDelivered = false,
            )
        }
        saveAtoms(threadId, existing.values.toList())
        sendAtomsByThread[threadId] = existing
        existing.values.forEach(activeWork::atomChanged)
    }
    flushPendingPersistence()
}

/** 界面关闭后仍需持久化取消结果，退出账号时统一等待。 */
internal suspend fun WorkbenchSession.persistCancelledSendOutcomes(threadId: String, clientIds: Collection<String>) = withContext(NonCancellable) {
    runCatching {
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
    }.onFailure { failure ->
        if (!closed || failure !is Exception) throw failure
        val priorFailure = cancelledSendPersistenceFailure
        if (priorFailure == null) cancelledSendPersistenceFailure=failure
        else if (priorFailure !== failure) priorFailure.addSuppressed(failure)
    }
}

/** 原批次成员身份不变；已删除成员清空正文，整个原批次只能查询，不能重发。 */
internal fun WorkbenchSession.reconcileDeletedRecoveryUnits(threadId: String) {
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
    if (deletedSubmission(threadId, failedSubmission)) failedSubmission = null
    if (deletedSubmission(threadId, pendingSubmission)) pendingSubmission = null
}

private fun WorkbenchSession.deletedSubmission(threadId: String, submission: DraftSubmission?): Boolean =
    submission != null && submission.conversationId == threadId &&
        atomsFor(threadId)[submission.clientMessageId]?.isDeleted == true

internal suspend fun WorkbenchSession.acceptSendAtom(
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
