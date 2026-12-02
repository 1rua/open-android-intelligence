package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionState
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
    )

    private class Attempt(
        val action: AgentQuestionAction,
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

    @Synchronized
    fun accept(conversationId: String, update: RemoteQuestionUpdate, turnId: String?) {
        if (closed) return
        val session = sessions.getOrPut(conversationId, ::Session)
        val previous = session.entries[update.key]
        when (update) {
            is RemoteQuestionUpdate.Present -> {
                if (update.key in removedKeys) return
                if (previous == null || previous.streamClosed) {
                    session.entries[update.key] = Entry(
                        AgentQuestionCard(AgentQuestionId(UUID.randomUUID().toString()), conversationId, update.form, clock())
                            .withOffer(update),
                        update,
                        turnId,
                    )
                } else {
                    val previousState = previous.card.state
                    val continued = update.nextTurn && !previous.card.nextTurn
                    if (previousState in terminalStates && !(previousState == AgentQuestionState.CLOSED && continued)) return
                    previous.offer = update
                    if (previous.turnId == null) previous.turnId = turnId
                    previous.card = previous.card.withOffer(update).let { offered ->
                        when {
                            // 前台工具已放行时，保留同一份问卷，并改用宿主的迟答入口。
                            continued && previousState != AgentQuestionState.SUBMITTING ->
                                offered.copy(state = AgentQuestionState.PENDING)
                            previousState in setOf(AgentQuestionState.PENDING, AgentQuestionState.QUEUED) -> offered
                            else -> offered.copy(canSubmit = false, canCancel = false)
                        }
                    }
                }
            }
            is RemoteQuestionUpdate.Ended -> {
                if (previous == null) return
                previous.streamClosed = false
                if (previous.card.state in terminalStates && previous.card.state != AgentQuestionState.CLOSED) return
                previous.finish(update.state, update.answers)
            }
        }
        session.publish()
    }

    @Synchronized
    fun remove(update: RemoteQuestionUpdate.Ended) {
        if (closed) return
        removedKeys += update.key
        sessions.values.forEach { session ->
            val entry = session.entries[update.key] ?: return@forEach
            if (entry.card.state in terminalStates) return@forEach
            entry.finish(update.state, update.answers)
            session.publish()
        }
    }

    @Synchronized
    fun bindTurn(conversationId: String, turnId: String) {
        sessions[conversationId]?.entries?.values?.forEach { entry ->
            if (entry.turnId == null && entry.followsTurn()) entry.turnId = turnId
        }
    }

    @Synchronized
    fun endTurn(conversationId: String, turnId: String, cancelled: Boolean, submittedAlias: String? = null) {
        val session = sessions[conversationId] ?: return
        session.entries.values.forEach { entry ->
            if ((entry.turnId == turnId || entry.turnId == submittedAlias || entry.turnId == null) && entry.followsTurn()) {
                // 轮次与问答是不同请求。若答案仍在途，可等明确的原请求回执补充结果。
                val state = if (cancelled && entry.attempt == null) AgentQuestionState.CANCELLED else AgentQuestionState.CLOSED
                entry.finish(state)
            }
        }
        session.publish()
    }

    @Synchronized
    fun disconnect(conversationId: String) {
        val session = sessions[conversationId] ?: return
        session.entries.values.forEach { entry ->
            entry.attempt = null
            if (entry.card.state !in terminalStates) {
                entry.finish(AgentQuestionState.CLOSED)
                entry.streamClosed = true
            }
        }
        session.publish()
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
            if (card.deadlineAtMillis?.let { clock() >= it } == true) return false
            if (action is AgentQuestionAction.Answer && (!card.canEditAnswers || !card.form.accepts(action.answers))) return false
            if (action == AgentQuestionAction.Cancel && (card.state != AgentQuestionState.PENDING || !card.canCancel)) return false
            val offer = entry.offer?.respond ?: return false
            val attempt = Attempt(action, card.nextTurn, offer)
            entry.attempt = attempt
            entry.card = card.copy(state = AgentQuestionState.SUBMITTING, canSubmit = false, canCancel = false, retryableError = false)
            session.publish()
            Triple(session, entry, attempt)
        }
        val result = try {
            // 发起 RPC 前再次核对选中会话和连接身份。
            if (isCurrent()) attempt.respond(attempt.action) else RemoteQuestionResult.RETRY
        } catch (cancelled: CancellationException) {
            complete(session, entry, attempt, RemoteQuestionResult.UNKNOWN)
            throw cancelled
        } catch (_: Exception) {
            RemoteQuestionResult.UNKNOWN
        }
        complete(session, entry, attempt, result)
        return true
    }

    @Synchronized
    private fun complete(session: Session, entry: Entry, attempt: Attempt, result: RemoteQuestionResult) {
        if (closed || entry.attempt !== attempt) return
        entry.attempt = null
        if (entry.card.state in terminalStates) {
            // 移除通知可能先于本次回执到达。同一次成功回执只可补充未知的终态。
            if (entry.card.state == AgentQuestionState.CLOSED) {
                when (result) {
                    RemoteQuestionResult.ANSWERED -> entry.finish(AgentQuestionState.ANSWERED, attempt.answers())
                    RemoteQuestionResult.CANCELLED -> entry.finish(AgentQuestionState.CANCELLED)
                    else -> Unit
                }
            }
        } else if (!attempt.nextTurn && entry.card.nextTurn && result !in definitiveSuccess) {
            // 高优先级投影已把同一问卷切到迟答入口。旧等待通道的回执不能挡住用户再次确认。
            entry.restorePending(RemoteQuestionResult.RETRY)
        } else {
            when (result) {
                RemoteQuestionResult.ANSWERED -> entry.finish(AgentQuestionState.ANSWERED, attempt.answers())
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
        session.publish()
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

    private fun Entry.finish(state: AgentQuestionState, answers: List<AgentQuestionAnswer> = emptyList()) {
        offer = null
        card = card.copy(state = state, canSubmit = false, canCancel = false, answers = answers,
            retryableError = false, deadlineAtMillis = null, replyUnsupported = false)
    }

    private fun Attempt.answers() = (action as? AgentQuestionAction.Answer)?.answers.orEmpty()

    private companion object {
        val definitiveSuccess = setOf(RemoteQuestionResult.ANSWERED, RemoteQuestionResult.CANCELLED)
        val terminalStates = setOf(AgentQuestionState.ANSWERED, AgentQuestionState.CANCELLED, AgentQuestionState.CLOSED)
    }
}
