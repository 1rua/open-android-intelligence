package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionResult
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 同一端点内各界面共用待答状态，只有当前有效邀请可发起一次写入。 */
internal class RemoteQuestionInbox(private val clock: () -> Long) {
    private class Entry(
        var card: AgentQuestionCard,
        var offer: RemoteQuestionUpdate.Present?,
        var turnId: String?,
        var attempt: Attempt? = null,
        var streamClosed: Boolean = false,
        var turnQuestionAtDisconnect: Boolean = false,
        var withdrawn: Boolean = false,
        var turnCancelled: Boolean = false,
    )

    private class Attempt(
        val answers: List<AgentQuestionAnswer>,
        val nextTurn: Boolean,
        val respond: suspend (AgentQuestionAction) -> RemoteQuestionResult,
    )

    private class Session {
        val entries = linkedMapOf<String, Entry>()
        val cards = MutableStateFlow<List<AgentQuestionCard>>(emptyList())

        fun publish() {
            cards.value = entries.values.map { it.card }
        }
    }

    private val sessions = mutableMapOf<String, Session>()
    private val removedKeys = mutableSetOf<String>()
    private var closed = false

    @Synchronized
    fun observe(conversationId: String): StateFlow<List<AgentQuestionCard>> =
        (if (closed) Session() else sessions.getOrPut(conversationId, ::Session)).cards.asStateFlow()

    /** 返回值表示是否采纳了 Host 发来的待答邀请。 */
    @Synchronized
    fun accept(
        conversationId: String, update: RemoteQuestionUpdate, turnId: String?, newCardAnchor: () -> String? = { null },
    ): Boolean {
        if (closed) return false
        val session = sessions.getOrPut(conversationId, ::Session)
        val previous = session.entries[update.key]
        val accepted = when (update) {
            is RemoteQuestionUpdate.Present -> session.acceptOffer(conversationId, update, previous, turnId, newCardAnchor)
            is RemoteQuestionUpdate.Ended -> previous?.acceptEnd(update) == true
        }
        if (accepted) session.publish()
        return accepted && update is RemoteQuestionUpdate.Present
    }

    private fun Session.acceptOffer(
        conversationId: String, update: RemoteQuestionUpdate.Present, previous: Entry?, turnId: String?,
        newCardAnchor: () -> String?,
    ): Boolean {
        if (update.key in removedKeys) return false
        if (previous != null && !previous.streamClosed) return previous.refreshOffer(update, turnId)
        val anchor = if (previous == null) newCardAnchor() else previous.card.anchorMessageId
        val card = AgentQuestionCard(AgentQuestionId(UUID.randomUUID().toString()), conversationId, update.form, clock(),
            anchorMessageId = anchor).withOffer(update)
        entries[update.key] = Entry(
            card,
            update,
            previous?.turnId ?: turnId,
        )
        return true
    }

    private fun Entry.refreshOffer(update: RemoteQuestionUpdate.Present, turnId: String?): Boolean {
        val continued = update.nextTurn && !card.nextTurn
        val reoffered = withdrawn || (card.state == AgentQuestionState.CLOSED && continued)
        if (card.state in terminalStates && !reoffered) return false
        withdrawn = false
        offer = update
        if (this.turnId == null) this.turnId = turnId
        card = card.withOffer(update).applyOfferState(reoffered, continued, attempt != null)
        return true
    }

    // 重发或迟答沿用原卡片，已有提交仍等待同一次回执。
    private fun AgentQuestionCard.applyOfferState(reoffered: Boolean, continued: Boolean, submitting: Boolean): AgentQuestionCard = when {
        reoffered && submitting -> copy(state = AgentQuestionState.SUBMITTING, canSubmit = false, canCancel = false)
        reoffered || continued && state != AgentQuestionState.SUBMITTING -> copy(state = AgentQuestionState.PENDING)
        state == AgentQuestionState.PENDING || state == AgentQuestionState.QUEUED -> this
        else -> copy(canSubmit = false, canCancel = false)
    }

    private fun Entry.acceptEnd(update: RemoteQuestionUpdate.Ended): Boolean {
        if (card.state in terminalStates && card.state != AgentQuestionState.CLOSED) return false
        if (update.recoverable) {
            if (card.state == AgentQuestionState.CLOSED && !withdrawn) return false
            attempt = null
        }
        streamClosed = false
        turnQuestionAtDisconnect = false
        finish(update.state, update.answers, withdrawn = update.recoverable)
        return true
    }

    @Synchronized
    fun remove(update: RemoteQuestionUpdate.Ended) {
        if (closed) return
        if (!update.recoverable) removedKeys += update.key
        sessions.values.forEach { session ->
            val entry = session.entries[update.key] ?: return@forEach
            if (entry.card.state in terminalStates && !entry.withdrawn) return@forEach
            entry.finish(update.state, update.answers, withdrawn = update.recoverable)
            session.publish()
        }
    }

    @Synchronized
    fun bindTurn(conversationId: String, turnId: String) {
        sessions[conversationId]?.entries?.values?.forEach { entry ->
            if (entry.turnId == null && (entry.followsTurn() || entry.withdrawn)) entry.turnId = turnId
        }
    }

    @Synchronized
    fun endTurn(
        conversationId: String, turnId: String, cancelled: Boolean, submittedAlias: String? = null, includeUnbound: Boolean = true,
    ) {
        val session = sessions[conversationId] ?: return
        session.entries.values.filter { it.belongsToTurn(turnId, submittedAlias, includeUnbound) }.forEach { entry ->
            entry.endTurn(turnId, cancelled, recovered = !includeUnbound)
        }
        session.publish()
    }

    private fun Entry.belongsToTurn(turnId: String, submittedAlias: String?, includeUnbound: Boolean): Boolean =
        this.turnId?.let { it == turnId || it == submittedAlias } ?: includeUnbound

    private fun Entry.endTurn(turnId: String, cancelled: Boolean, recovered: Boolean) {
        val closesOnCompletion = followsTurn() || recovered && (turnQuestionAtDisconnect || withdrawn)
        if (!closesOnCompletion && !withdrawn) return
        // 只有连接上已确认归属的实时轮次才可认领未绑定问卷。
        if (this.turnId == null) this.turnId = turnId
        if (!cancelled && !closesOnCompletion) return
        // 同一次在途提交仍可用已确认答案补全。
        turnCancelled = cancelled
        streamClosed = false
        turnQuestionAtDisconnect = false
        finish(if (cancelled) AgentQuestionState.CANCELLED else AgentQuestionState.CLOSED)
    }

    /** 撤下本次连接的答复权限前记录活跃状态，避免把已关闭的旧卡误当作新断流。 */
    @Synchronized
    fun disconnect(conversationId: String): Boolean {
        val session = sessions[conversationId] ?: return false
        var interrupted = false
        session.entries.values.forEach { entry ->
            entry.attempt = null
            if (entry.card.state !in terminalStates) {
                interrupted = true
                entry.turnQuestionAtDisconnect = entry.followsTurn()
                entry.finish(AgentQuestionState.CLOSED)
                entry.streamClosed = true
            }
        }
        session.publish()
        return interrupted
    }

    suspend fun submit(
        conversationId: String,
        id: AgentQuestionId,
        action: AgentQuestionAction,
        isCurrent: () -> Boolean,
    ): Boolean {
        val (session, entry, attempt) = synchronized(this) {
            if (closed || !isCurrent()) return false
            val session = sessions[conversationId] ?: return false
            val entry = session.entries.values.firstOrNull { it.card.id == id } ?: return false
            val card = entry.card
            if (!allowedAction(card, action)) return false
            val offer = entry.offer?.respond ?: return false
            // 原始回答仅交给请求，等待回执时也不把敏感内容保留在卡片或尝试记录中。
            val answers = (action as? AgentQuestionAction.Answer)?.answers.orEmpty()
            val attempt = Attempt(card.form.displayAnswers(answers), card.nextTurn, offer)
            entry.attempt = attempt
            entry.card = card.copy(state = AgentQuestionState.SUBMITTING, canSubmit = false, canCancel = false, retryableError = false)
            session.publish()
            Triple(session, entry, attempt)
        }
        val result = runCatching {
            // 发起 RPC 前再次核对选中会话和连接身份。
            if (isCurrent()) attempt.respond(action) else RemoteQuestionResult.RETRY
        }.getOrElse { failure ->
            if (failure is CancellationException) {
                complete(session, entry, attempt, RemoteQuestionResult.UNKNOWN)
                throw failure
            }
            if (failure !is Exception) throw failure
            RemoteQuestionResult.UNKNOWN
        }
        complete(session, entry, attempt, result)
        return true
    }

    private fun allowedAction(card: AgentQuestionCard, action: AgentQuestionAction): Boolean {
        if (card.deadlineAtMillis?.let { clock() >= it } == true) return false
        if (action is AgentQuestionAction.Answer && (!card.canEditAnswers || !card.form.accepts(action.answers))) return false
        if (action == AgentQuestionAction.Cancel && (card.state != AgentQuestionState.PENDING || !card.canCancel)) return false
        return true
    }

    @Synchronized
    private fun complete(session: Session, entry: Entry, attempt: Attempt, result: RemoteQuestionResult) {
        if (closed || entry.attempt !== attempt) return
        entry.attempt = null
        if (entry.card.state in terminalStates) {
            completeClosed(entry, attempt, result)
        } else if (!attempt.nextTurn && entry.card.nextTurn && result !in definitiveSuccess) {
            // 高优先级投影已把同一问卷切到迟答入口。旧等待通道的回执不能挡住用户再次确认。
            entry.restorePending(RemoteQuestionResult.RETRY)
        } else {
            applyAnswer(entry, attempt, result)
        }
        session.publish()
    }

    private fun completeClosed(entry: Entry, attempt: Attempt, result: RemoteQuestionResult) {
        val neutralClose = entry.card.state == AgentQuestionState.CLOSED
        if (result == RemoteQuestionResult.ANSWERED && (neutralClose || entry.turnCancelled)) {
            entry.finish(AgentQuestionState.ANSWERED, attempt.answers)
        } else if (result == RemoteQuestionResult.CANCELLED && neutralClose) {
            entry.finish(AgentQuestionState.CANCELLED)
        }
    }

    private fun applyAnswer(entry: Entry, attempt: Attempt, result: RemoteQuestionResult) {
        when (result) {
            RemoteQuestionResult.ANSWERED -> entry.finish(AgentQuestionState.ANSWERED, attempt.answers)
            RemoteQuestionResult.CANCELLED -> entry.finish(AgentQuestionState.CANCELLED)
            RemoteQuestionResult.CLOSED -> entry.finish(AgentQuestionState.CLOSED)
            RemoteQuestionResult.RECEIVED -> entry.card = entry.card.copy(state = AgentQuestionState.RECEIVED)
            RemoteQuestionResult.QUEUED -> entry.card = entry.card.copy(
                state = AgentQuestionState.QUEUED, canSubmit = entry.card.nextTurn && entry.offer?.canSubmit == true,
            )
            RemoteQuestionResult.CONFIRMING, RemoteQuestionResult.UNKNOWN ->
                entry.card = entry.card.copy(state = AgentQuestionState.CONFIRMING)
            RemoteQuestionResult.RETRY, RemoteQuestionResult.UNSUPPORTED_ANSWER -> entry.restorePending(result)
        }
    }

    @Synchronized
    fun close() {
        closed = true
        sessions.values.forEach { it.cards.value = emptyList() }
        sessions.clear()
        removedKeys.clear()
    }

    private fun AgentQuestionCard.withOffer(offer: RemoteQuestionUpdate.Present): AgentQuestionCard = copy(
        form = offer.form,
        nativeCallId = offer.nativeCallId,
        canSubmit = offer.canSubmit && !replyUnsupported,
        canCancel = offer.canCancel,
        nextTurn = offer.nextTurn,
        deadlineAtMillis = offer.deadlineAtMillis,
    )

    private fun Entry.followsTurn() = card.state !in terminalStates &&
        !card.nextTurn && offer?.managedByProjection != true

    private fun Entry.restorePending(result: RemoteQuestionResult) {
        val unsupported = result == RemoteQuestionResult.UNSUPPORTED_ANSWER
        card = card.copy(
            state = AgentQuestionState.PENDING,
            canSubmit = offer?.canSubmit == true && !unsupported,
            canCancel = offer?.canCancel == true,
            retryableError = result == RemoteQuestionResult.RETRY,
            replyUnsupported = unsupported,
        )
    }

    private fun Entry.finish(
        state: AgentQuestionState,
        answers: List<AgentQuestionAnswer> = emptyList(),
        withdrawn: Boolean = false,
    ) {
        offer = null
        this.withdrawn = withdrawn
        // 只有后端确认作答才能生成摘要，关闭和取消不保留任何答案。
        val settled = if (state == AgentQuestionState.ANSWERED) card.answered(answers)
            else card.copy(state = state, canSubmit = false, canCancel = false)
        card = settled.copy(retryableError = false, deadlineAtMillis = null, replyUnsupported = false)
    }

    private companion object {
        val definitiveSuccess = setOf(RemoteQuestionResult.ANSWERED, RemoteQuestionResult.CANCELLED)
        val terminalStates = setOf(AgentQuestionState.ANSWERED, AgentQuestionState.CANCELLED, AgentQuestionState.CLOSED)
    }
}

/** 补回的历史与断流前的旧轮终态只影响已绑定的问卷。 */
internal fun RemoteQuestionInbox.settleTurn(
    conversationId: String,
    target: RemoteTimelineProjection,
    terminal: RemoteTimelineProjection.TerminalReceipt?,
    submittedAlias: String?,
    recovered: Boolean = false,
) {
    if (terminal == null) return
    synchronized(target) {
        val currentBinding = target.idleHistory.mayBindQuestionTurn(terminal.generationId) &&
            (submittedAlias == null || target.idleHistory.mayBindQuestionTurn(submittedAlias))
        endTurn(conversationId, terminal.generationId, terminal.state == GenerationState.CANCELLED, submittedAlias,
            includeUnbound = !recovered && currentBinding)
    }
}
