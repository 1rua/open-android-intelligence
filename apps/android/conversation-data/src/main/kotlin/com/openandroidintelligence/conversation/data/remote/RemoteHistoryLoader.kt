package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 按会话记录已经开始的首屏读取。后来的刷新和别的会话都不能占用当前发送。 */
internal class AcpHistoryReads {
    private val active = mutableSetOf<CompletableDeferred<Unit>>()

    suspend fun <T> read(coordinate: Boolean, block: suspend () -> T): T {
        if (!coordinate) return block()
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
    val target = projection(conversationId)
    // 仅工作台首屏需要协调续发，普通查档仍允许并发受理并拒绝迟到的空包。
    val coordinate = carrier is AcpSessionCarrier && read != null && notifySnapshot && page.cursor == null
    val (history, replay) = target.acpHistoryReads.read(coordinate) { readAndReplayHistory(target, page, read) }
    if (replay.recovered != null) scheduleDeliveryRetry(conversationId)
    val snapshot = RemoteReconciliationSnapshot(history.activeGenerationId, history.activityKnown, replay.messages)
    history.publishReconciledSnapshot(shouldNotify, { hasPendingTurns(conversationId) }, target) {
        if (prepareTimelineSnapshot != null) prepared?.invoke(snapshot)
        else onTimelineSnapshot(workspace.endpoint.key, conversationId, snapshot)
    }
    finishRetry?.invoke()
    return replay.page to snapshot
}

/** 首屏真正完成回放后才能让在等的续发读取新归档位置。 */
private suspend fun RemoteConversationRepository.readAndReplayHistory(
    target: RemoteTimelineProjection, page: PageRequest, read: (suspend (String) -> RemoteHistoryPage)?,
): Pair<RemoteHistoryPage, ReplayedRemoteTimeline> {
    val conversationId = target.sessionId
    val mediaRead = mediaSource?.beginHistoryRead()
    val idleRead = synchronized(target) { target.idleHistory.begin(page.cursor, target.generationId, target.generationState) }
    val history = read?.invoke(target.nativeSessionId) ?: carrier.readTimelineHistory(target.nativeSessionId, page)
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
    return history to replay
}

/** 成功重读只确认开始时看到的那一条。并发到达的同码提示也有独立身份。 */
private fun RemoteConversationRepository.sessionNoticeRetry(id: String, notify: Boolean, page: PageRequest): (() -> Unit)? {
    if (!notify || page.cursor != null) return null
    val notice = sessionNotices[id]
    val gap = streamFailures[id]?.takeIf { it.isLocalDeliveryGap() }
    if (notice == null && gap == null) return null
    return {
        sessionNotices.computeIfPresent(id) { _, current -> current.takeUnless { it === notice } }
        if (gap != null) streamFailures.computeIfPresent(id) { _, current -> current.takeUnless { it === gap } }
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
