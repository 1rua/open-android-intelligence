package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MirroredConversationRepository(private val delegate: ConversationRepository, private val mirror: EncryptedConversationMirror,private val media:HistoricalMediaPort?=null,
    /** 委托方的共享操作存储已在锁内提交回执。 */
    private val managementCommittedByDelegate: Boolean = false,
    /** 中间流式快照的落盘合并间隔；终态与非流式事件不受影响。 */
    private val streamingPersistIntervalMillis: Long = 500L,
    /** 可注入时钟：测试用假时钟验证合并不必真的等待。 */
    private val clock: () -> Long = { System.nanoTime() },
    /** 远程工作区在共享订阅入口统一保存，所有界面沿用同一份写入。 */
    private val eventCommitsByDelegate: Boolean = false,
) : ConversationRepository by delegate, GenerationTracker, EventCommitBarrier, com.openandroidintelligence.conversation.model.StreamHealthSource, MessageOutcomeQuery {
    private var lastStreamingPersistAtNanos: Long? = null
    private val inFlightEventCommits = MutableStateFlow(0)
    override val generationId get()=(delegate as GenerationTracker).generationId
    override val generationState get()=(delegate as GenerationTracker).generationState
    override val generationSnapshot get()=(delegate as GenerationTracker).generationSnapshot
    override val streamHealth get()=(delegate as com.openandroidintelligence.conversation.model.StreamHealthSource).streamHealth
    override val streamFailureDetail get()=(delegate as? StreamHealthSource)?.streamFailureDetail ?: emptyFlow()
    override suspend fun awaitPendingEventCommits() {
        val delegateBarrier = delegate as? EventCommitBarrier
        do {
            delegateBarrier?.awaitPendingEventCommits()
            inFlightEventCommits.first { it == 0 }
        } while (inFlightEventCommits.value > 0)
    }
    override suspend fun queryMessage(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? =
        readReceipt(conversationId, clientMessageId, retry = false)

    override suspend fun queryForRetry(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? =
        readReceipt(conversationId, clientMessageId, retry = true)

    private suspend fun readReceipt(conversationId: String, clientMessageId: ClientMessageId, retry: Boolean): TimelineMessage? {
        val query = delegate as? MessageOutcomeQuery ?: throw java.io.IOException("MESSAGE_QUERY_UNAVAILABLE")
        val row = if (retry) query.queryForRetry(conversationId, clientMessageId) else query.queryMessage(conversationId, clientMessageId)
        if (row == null) return null
        val reconciled = withContext(mirror.ioDispatcher) { mirror.reconcileQuery(conversationId, clientMessageId, row) }
        if (media != null) mirror.applyPendingMediaTransitions(media)
        // 界面隐藏了内容也不能把已查到的回执当作消息不存在。
        if (reconciled.isDeleted) return reconciled
        val visible = ContextInjectionFilter.projectMessage(reconciled)
        if (retry && visible == null) throw java.io.IOException("MESSAGE_QUERY_UNAVAILABLE")
        return visible
    }
    override suspend fun listConversations(scope: ConversationScope, page: PageRequest): ConversationPage = try {
        if (page.cursor == null) refreshCompleteHistory(scope)
        else delegate.listConversations(scope,page).let { paged ->
            paged.copy(conversations = paged.conversations.map {
                it.copy(title = ContextInjectionFilter.sanitizeTitleText(it.title))
            })
        }
    } catch (c: CancellationException) { throw c } catch (e: java.io.IOException) {
        if (page.cursor == null) withContext(Dispatchers.IO) { mirror.threads()?.let { ConversationPage(it,null,mirror.threadsSnapshotRevision(),authoritative=false) } } ?: throw e else throw e
    }
    private suspend fun refreshCompleteHistory(scope: ConversationScope): ConversationPage {
        repeat(2) { attempt ->
            currentCoroutineContext().ensureActive()
            val epoch=withContext(Dispatchers.IO) { mirror.beginHistoryRead() }
            val page=delegate.completeConversations(scope)
            val sanitizedPage = page.copy(conversations = page.conversations.map {
                it.copy(title = ContextInjectionFilter.sanitizeTitleText(it.title))
            })
            if (!page.authoritative || page.nextCursor != null) return sanitizedPage
            if (mirror.saveThreadsDurably(sanitizedPage.conversations,page.snapshotRevision,epoch) || attempt == 1) return sanitizedPage
            // 操作恢复可能推进镜像，基于新状态重新读取一次。
        }
        error("CONVERSATIONS_RESYNC_FAILED")
    }
    override suspend fun readOrganization(): ConversationOrganization = try {
        delegate.readOrganization().also { mirror.saveOrganizationDurably(it) }
    } catch (c: CancellationException) { throw c } catch (e: java.io.IOException) {
        android.util.Log.w(javaClass.simpleName, e.javaClass.simpleName, e)
        withContext(Dispatchers.IO) { mirror.organization() }
    }
    override suspend fun updateOrganization(expectedRevision: Long,organization: ConversationOrganization): ConversationOrganization =
        delegate.updateOrganization(expectedRevision,organization).also { mirror.saveOrganizationDurably(it) }
    override suspend fun setArchived(conversationId: String,archived: Boolean) {
        delegate.setArchived(conversationId,archived)
        if (!managementCommittedByDelegate) mirror.archiveConversationDurably(conversationId,archived)
    }
    override suspend fun deleteConversation(conversationId: String) {
        delegate.deleteConversation(conversationId)
        if (!managementCommittedByDelegate) mirror.deleteConversationDurably(conversationId)
        if (media != null) mirror.applyPendingMediaTransitions(media)
    }
    override suspend fun timeline(
        conversationId: String,
        page: PageRequest,
    ): TimelinePage = try {
        if (page.cursor == null) {
            val turnFileChangeReadVersion = withContext(Dispatchers.IO) { mirror.beginTurnFileChangeRead() }
            val remote = delegate.completeTimeline(conversationId)
            val codex = (delegate as? RemoteConversationRepository)?.carrier?.backend == "codex"
            mirror.commitTimeline(conversationId, remote, media, turnFileChangeReadVersion, allowCodexMirrorRecovery = codex)
        } else {
            mirror.projectHistoricalPage(conversationId, delegate.timeline(conversationId, page))
        }
    } catch (e: java.io.IOException) {
        if (page.cursor != null) throw e
        mirror.loadTimeline(conversationId) ?: throw e
    }

    override suspend fun readRecentHistory(conversationId: String): TimelinePage = readRecentWhile(conversationId) { true }

    override suspend fun readOlderHistory(conversationId: String, cursor: String): TimelinePage =
        readOlderWhile(conversationId, cursor) { true }

    internal suspend fun readRecentWhile(id: String, stillCurrent: () -> Boolean): TimelinePage {
        val read = mirror.progressiveHistory.beginRecentWindow(id, stillCurrent)
        val remote = try {
            delegate.readRecentHistory(id)
        } catch (failure: java.io.IOException) {
            if (!stillCurrent()) throw MirrorHistoryWriteAborted()
            return mirror.progressiveHistory.loadRecentWindow(id, online = true) ?: throw failure
        }
        val codex = (delegate as? RemoteConversationRepository)?.carrier?.backend == "codex"
        val (page, written) = mirror.progressiveHistory.commitRecentWindow(id, read, remote, codex, stillCurrent)
        if (written && media != null) mirror.applyPendingMediaTransitions(media)
        return page
    }

    internal suspend fun readOlderWhile(id: String, cursor: String, stillCurrent: () -> Boolean): TimelinePage {
        val remoteCursor = if (cursor.startsWith(MIRROR_HISTORY_CURSOR_PREFIX)) {
            when (val boundary = mirror.progressiveHistory.resolveOnlineOlderWindow(id, cursor)) {
                is MirrorOlderRead.Cached -> return boundary.page
                is MirrorOlderRead.Remote -> boundary.cursor
                null -> throw java.io.IOException("LOCAL_HISTORY_UNAVAILABLE")
            }
        } else cursor
        val read = mirror.progressiveHistory.beginRecentWindow(id, stillCurrent)
        val remote = delegate.readOlderHistory(id, remoteCursor)
        val page = mirror.progressiveHistory.commitOlderWindow(id, remoteCursor, remote, read.version, stillCurrent)
        if (media != null) mirror.applyPendingMediaTransitions(media)
        return page
    }
    override fun observeEvents(scope: ConversationScope) = flow {
        if (media != null) {
            if (eventCommitsByDelegate) mirror.applyPendingStreamMedia(media) else mirror.applyPendingMediaTransitions(media)
        }
        delegate.observeEvents(scope).collect { event ->
            inFlightEventCommits.update { it + 1 }
            try {
                if (eventCommitsByDelegate) {
                    withContext(mirror.ioDispatcher) { mirror.projectQueuedEvent(event) }.forEach { emit(it) }
                } else {
                    prepareEventForProjection(event)
                    withContext(mirror.ioDispatcher) { mirror.projectEvent(event) }?.let { emit(it) }
                }
            } finally {
                inFlightEventCommits.update { (it - 1).coerceAtLeast(0) }
            }
        }
    }

    private suspend fun prepareEventForProjection(event: VerifiedConversationEvent) {
        val streaming = isStreamingAssistantEvent(event)
        val now = clock()
        val intervalNanos = streamingPersistIntervalMillis * 1_000_000L
        // 中间流式快照按间隔保存，终态和非流式事件始终立即保存。
        if (streaming && lastStreamingPersistAtNanos?.let { now - it < intervalNanos } == true) return
        if (streaming) lastStreamingPersistAtNanos = now
        mirror.applyAndCommit(event)
        if (media != null) mirror.applyPendingMediaTransitions(media)
    }
}

private fun isStreamingAssistantEvent(event: VerifiedConversationEvent): Boolean =
    event is VerifiedConversationEvent.TimelineUpsert &&
        ContextInjectionFilter.classifySender(event.message.sender) == ContextInjectionFilter.SenderRole.ASSISTANT &&
        event.message.state == "STREAMING"
