package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 按会话记录已经开始的首屏读取。后来的刷新和别的会话都不能占用当前发送。 */
internal class AcpHistoryReads {
    private val active = mutableSetOf<CompletableDeferred<Unit>>()

    suspend fun <T> read(block: suspend () -> T): T {
        val done = CompletableDeferred<Unit>()
        synchronized(active) { active.add(done) }
        return try {
            block()
        } finally {
            // 历史失败不代表无法发送。取消或超时也要把派发交回原任务。
            synchronized(active) { active.remove(done) }
            done.complete(Unit)
        }
    }

    suspend fun awaitStartedReads() {
        val previous = synchronized(active) { active.toList() }
        previous.forEach { it.await() }
    }
}

private suspend fun RemoteConversationRepository.fetchHistory(
    target: RemoteTimelineProjection,
    page: PageRequest,
    notifySnapshot: Boolean,
    read: (suspend (String) -> RemoteHistoryPage)?,
): RemoteHistoryPage {
    // 只有工作台的最近窗口会把未完成的一轮带入可见列表。普通查档要允许并发受理，以便拒绝迟到的空包。
    if (read == null) return carrier.readTimelineHistory(target.nativeSessionId, page)
    if (carrier is AcpSessionCarrier && notifySnapshot && page.cursor == null) {
        return target.acpHistoryReads.read { read(target.nativeSessionId) }
    }
    return read(target.nativeSessionId)
}

internal suspend fun RemoteConversationRepository.loadTimeline(
    conversationId: String,
    page: PageRequest,
    notifySnapshot: Boolean,
    read: (suspend (String) -> RemoteHistoryPage)? = null,
): Pair<TimelinePage, RemoteReconciliationSnapshot> {
    current()
    if (notifySnapshot && page.cursor == null && freshlyCreatedSessions.remove(conversationId)) {
        followFreshSession(conversationId)
        return TimelinePage(emptyList(), null) to RemoteReconciliationSnapshot(null, false, emptyList())
    }
    val finishRetry = sessionNoticeRetry(conversationId, notifySnapshot, page)
    ensureHistoryFollow(conversationId, page.cursor, notifySnapshot)
    val shouldNotify = historyNotifiesSnapshot(notifySnapshot, page, carrier.backend)
    // 身份围栏必须在远端历史读取前捕获，防止在途的旧快照覆盖更新的状态。
    val prepared = if (shouldNotify) prepareTimelineSnapshot?.invoke(workspace.endpoint.key, conversationId) else null
    val mediaRead = mediaSource?.beginHistoryRead()
    val target = projection(conversationId)
    val idleRead = synchronized(target) { target.idleHistory.begin(page.cursor, target.generationId, target.generationState) }
    val history = fetchHistory(target, page, notifySnapshot, read)
    current()
    freshlyCreatedSessions.remove(conversationId)
    commands.rememberAcpCommands(conversationId)
    requireHistory(conversationId, page, history)
    val candidates = history.codexArchiveFallbackRecords.keys.mapNotNull(history::codexArchiveFallbackMessageId).toSet()
    val replay = withSessionLock(conversationId) {
        val evidence = codexArchiveEvidence?.takeIf { candidates.isNotEmpty() }?.invoke(conversationId, candidates)?.also { current() }
        val result = synchronized(target) {
            target.replayTimelinePage(history, mediaRead, page.cursor, carrier.backend != "codex", evidence, idleRead)
                .also { it.bindHarnessQuestions(conversationId, target, questions) }
        }
        reconcileHistoryTurn(conversationId, target, result)
        activeConversationChanged()
        result
    }
    if (replay.recovered != null) scheduleDeliveryRetry(conversationId)
    val snapshot = RemoteReconciliationSnapshot(history.activeGenerationId, history.activityKnown, replay.messages)
    history.publishReconciledSnapshot(shouldNotify, { hasPendingTurns(conversationId) }, target) {
        if (prepareTimelineSnapshot != null) prepared?.invoke(snapshot)
        else onTimelineSnapshot(workspace.endpoint.key, conversationId, snapshot)
    }
    finishRetry?.invoke()
    return replay.page to snapshot
}

/** 成功重读只确认开始时看到的那一条。并发到达的同码提示也有独立身份。 */
private fun RemoteConversationRepository.sessionNoticeRetry(id: String, notify: Boolean, page: PageRequest): (() -> Unit)? {
    if (!notify || page.cursor != null) return null
    val notice = sessionNotices[id] ?: return null
    return {
        sessionNotices.computeIfPresent(id) { _, current -> current.takeUnless { it === notice } }
        activeConversationChanged()
    }
}

private suspend fun RemoteConversationRepository.requireHistory(id: String, page: PageRequest, history: RemoteHistoryPage) {
    if (!history.historyAvailable) throw RemoteSessionException("REMOTE_HISTORY_NOT_RETURNED")
    if (carrier.backend != "antigravity" || page.cursor != null || history.records.isNotEmpty()) return
    if (hasMirroredHistory(id)) throw RemoteSessionException("REMOTE_HISTORY_NOT_RETURNED")
    current()
}

private suspend fun RemoteConversationRepository.reconcileHistoryTurn(id: String, target: RemoteTimelineProjection, replay: ReplayedRemoteTimeline) {
    replay.eventsForPublication().forEach { publish(id, it) }
    val recovered = replay.recovered ?: return
    val ended = recovered.ended
    if (ended != null) {
        recordTurnEnd(id, target, ended, recovered = true)
        return settleFollowTurnEnd(id, target, ended)
    }
    pending[id]?.awaitHistoryTerminal(target, recovered.generationId)
}
