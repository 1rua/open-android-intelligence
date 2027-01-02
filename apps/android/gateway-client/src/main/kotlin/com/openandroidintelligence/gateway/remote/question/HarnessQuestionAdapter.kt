package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.gateway.remote.rpc.recordRemoteFailure
import com.openandroidintelligence.gateway.remote.rpc.remoteOperation
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 同一会话的一次连接内使用。前台答复依赖原事件源，下一轮答复依赖 Host 投影。 */
class HarnessQuestionAdapter(
    private val sessionId: String,
    private val scope: CoroutineScope,
    private val call: suspend (String, JsonValue.JObject) -> JsonValue,
    private val attachWait: (JsonValue.JObject) -> Flow<JsonValue>,
    private val emit: suspend (RemoteQuestionUpdate) -> Unit,
) {
    private class EventSource(val clientId: String)

    private class Event(val source: EventSource, val id: String) {
        var deadline: Deadline? = null
        var claim: Job? = null
        var timer: Job? = null
        var available = true
        var rejectCode: String? = null
        var rejecting: Job? = null

        fun releaseWait() {
            claim?.cancel()
            timer?.cancel()
            claim = null
            timer = null
            deadline = null
        }

        fun revoke() {
            available = false
            releaseWait()
            rejecting?.cancel()
        }
    }

    private data class Deadline(val wallMillis: Long, val monotonicNanos: Long) {
        fun elapsed() = System.nanoTime() - monotonicNanos >= 0
    }

    private data class Presentation(
        val form: AgentQuestionForm,
        val event: Event?,
        val nextTurn: Boolean,
        val deadlineAtMillis: Long?,
    )

    private data class Retraction(val afterSequence: Long?) {
        fun precedes(sequence: Long?) = afterSequence == null || (sequence != null && sequence > afterSequence)
    }

    private class Question(val key: String, val callId: String?, var form: AgentQuestionForm) {
        var event: Event? = null
        var projected = false
        var retraction: Retraction? = null
        var nextTurn = false
        var presentation: Presentation? = null
        var attempt: Any? = null
        var result: RemoteQuestionResult? = null
        var ended: AgentQuestionState? = null
    }

    private val mutex = Mutex()
    private val questions = mutableMapOf<String, Question>()
    private val settledCalls = mutableSetOf<String>()
    private var eventSource: EventSource? = null
    private val retiredEventIds = mutableSetOf<String>()
    private var projectionSequence: Long? = null

    suspend fun acceptEvent(frame: JsonValue) = mutex.withLock {
        if (!scope.isActive) return@withLock
        when (frame.text("type")) {
            "ready" -> {
                val clientId = frame.text("clientId")
                if (eventSource?.clientId != clientId) {
                    closeEventSourceLocked()
                    eventSource = clientId?.let(::EventSource)
                }
            }
            "waterfall" -> acceptRequest(frame)
            "cancel" -> cancelEvent(frame.text("eventId") ?: return@withLock)
            "remote-stream-closed" -> closeEventSourceLocked()
        }
    }

    private suspend fun cancelEvent(id: String) {
        if (eventSource == null) return
        retiredEventIds += id
        val question = questions.values.firstOrNull { it.event?.id == id } ?: return
        if (question.callId == null) {
            // 其他客户端的回复也会触发 cancel，不能据此判断本端操作结果。
            end(question, AgentQuestionState.CLOSED)
        } else {
            revokeEvent(question)
            // 先撤下前台入口，再由后续投影确定该题还能否迟答。
            question.retraction = Retraction(projectionSequence)
            publish(question)
        }
    }

    private suspend fun acceptRequest(frame: JsonValue) {
        if (frame.text("event") != "user-questions/request" || frame.text("agentId") != sessionId) return
        val source = eventSource ?: return
        val id = frame.text("eventId") ?: return
        if (id in retiredEventIds) return
        val request = frame.field("request")
        val wait = request.field("wait")
        val callId = if (wait.flag("timed") == true) wait.text("callId") ?: return else null
        if (callId != null && callId in settledCalls) return
        presentRequest(request, Event(source, id), callId)
    }

    private suspend fun presentRequest(request: JsonValue?, event: Event, callId: String?) {
        val key = if (callId == null) eventKey(event.id) else timedKey(callId)
        val existing = questions[key]
        if (existing?.nextTurn == true || existing?.event?.id == event.id) return
        val form = decodeQuestionForm(request) ?: return
        val question = existing ?: Question(key, callId, form).also { questions[key] = it }
        revokeEvent(question)
        question.attempt = null
        question.result = null
        question.form = form
        question.retraction = null
        question.event = event
        if (callId != null) {
            event.claim = scope.launch { claimWait(question, event, callId) }
        }
        publish(question)
    }

    suspend fun acceptProjection(frame: JsonValue, fromSessionFollow: Boolean = false) = mutex.withLock {
        if (!scope.isActive) return@withLock
        when (frame.text("type")) {
            "snapshot" -> {
                val sessions = listOfNotNull(frame.text("sessionId"), frame.field("header").text("id"))
                if (sessions.any { it != sessionId } || (sessions.isEmpty() && !fromSessionFollow)) return@withLock
                applyBaseline(frame.field("projections"))
            }
            "baseline" -> applyBaseline(frame.field("value").field("projections").field(sessionId))
            "projection" -> acceptChanges(frame, fromSessionFollow)
        }
    }

    private suspend fun acceptChanges(frame: JsonValue, fromSessionFollow: Boolean) {
        // Host 对缓存快照的投影补帧可省略会话标识，此时使用跟随流绑定的会话。
        val scopedByFollow = fromSessionFollow && frame.field("sessionId") == null
        if (!scopedByFollow && frame.text("sessionId") != sessionId) return
        val changes = frame.rows("changes")
        val view = if (changes != null) changes.lastOrNull { it.text("key") == PROJECTION_KEY }.field("val")
            else if (frame.text("key") == PROJECTION_KEY) frame.field("value") else null
        applyProjection(view, frame.number("seq"))
    }

    private suspend fun applyBaseline(block: JsonValue?) =
        applyProjection(block.field("values").field(PROJECTION_KEY), block.number("asOfSeq"))

    private suspend fun applyProjection(view: JsonValue?, sequence: Long?) {
        if (sequence != null && projectionSequence?.let { sequence < it } == true) return
        val activeByCall = activeQuestions(view.rows("active") ?: return) ?: return
        val settled = view.rows("settled") ?: return
        if (sequence != null) projectionSequence = sequence
        settleQuestions(settled)
        for ((callId, row) in activeByCall) if (callId !in settledCalls) projectQuestion(callId, row)
        closeMissingQuestions(activeByCall.keys, sequence)
    }

    // 不完整的活动列表不能作为关闭已有问题的依据。
    private fun activeQuestions(active: List<JsonValue>): Map<String, JsonValue>? {
        val activeByCall = linkedMapOf<String, JsonValue>()
        for (row in active) {
            val callId = row.text("callId") ?: return null
            if (row.text("state") !in setOf("open", "continued") || activeByCall.put(callId, row) != null) return null
        }
        return activeByCall
    }

    private suspend fun settleQuestions(settled: List<JsonValue>) {
        for (row in settled) {
            val callId = row.text("callId") ?: continue
            if (!settledCalls.add(callId)) continue
            val key = timedKey(callId)
            questions[key]?.let { retire(it, AgentQuestionState.ANSWERED) }
            // 重开订阅后适配器可能没有旧问题，仓储仍可用同会话的调用标识结算原卡。
            emit(RemoteQuestionUpdate.Ended(key, AgentQuestionState.ANSWERED, decodeHarnessAnswers(row)))
        }
    }

    private suspend fun projectQuestion(callId: String, row: JsonValue) {
        val key = timedKey(callId)
        val form = decodeQuestionForm(row) ?: questions[key]?.form ?: return
        val question = questions.getOrPut(key) { Question(key, callId, form) }
        question.projected = true
        question.form = form
        if (row.text("state") == "continued" && !question.nextTurn) {
            revokeEvent(question)
            question.attempt = null
            question.result = null
            question.nextTurn = true
        }
        publish(question)
    }

    private suspend fun closeMissingQuestions(activeByCall: Set<String>, sequence: Long?) {
        for (question in questions.values.toList()) {
            if (question.callId == null || question.callId in activeByCall) continue
            if (question.projected || question.retraction?.precedes(sequence) == true) {
                end(question, AgentQuestionState.CLOSED)
            }
        }
    }

    suspend fun closeEventSource() = mutex.withLock { closeEventSourceLocked() }

    private suspend fun closeEventSourceLocked() {
        eventSource = null
        for (question in questions.values.toList()) {
            if (question.event == null) continue
            if (question.callId == null) end(question, AgentQuestionState.CLOSED, recoverable = true)
            else {
                question.attempt = null
                revokeEvent(question, retire = false)
                publish(question)
            }
        }
    }

    private suspend fun claimWait(question: Question, event: Event, callId: String) {
        var opened = false
        val claimFailure = remoteOperation {
            attachWait(obj("agentId" to sessionId, "callId" to callId)).takeWhile { frame ->
                if (opened) return@takeWhile false
                val remaining = frame.number("remainingMs")?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }
                    ?: return@takeWhile false
                val deadline = Deadline(System.currentTimeMillis() + remaining, System.nanoTime() + remaining * 1_000_000)
                mutex.withLock {
                    if (!current(question, event)) return@withLock false
                    opened = true
                    event.deadline = deadline
                    if (remaining == 0L) expireWait(question, event, "ASK_TIMED_OUT")
                    else {
                        event.timer = scope.launch {
                            delay(remaining)
                            mutex.withLock { expireWait(question, event, "ASK_TIMED_OUT") }
                        }
                        publish(question)
                    }
                    true
                }
            }.collect()
        }.exceptionOrNull()
        if (claimFailure != null) recordRemoteFailure("QUESTION_CLAIM_FAILED", claimFailure)
        val rejectCode = if (claimFailure == null || opened) null else "ASK_ABORTED"
        mutex.withLock {
            if (!current(question, event)) return@withLock
            event.claim = null
            event.releaseWait()
            expireWait(question, event, rejectCode)
        }
    }

    private suspend fun expireWait(question: Question, event: Event, rejectCode: String?) {
        if (!current(question, event)) return
        event.available = false
        if (event.rejectCode == null) event.rejectCode = rejectCode
        rejectExpiredWait(question, event)
        publish(question)
    }

    private fun rejectExpiredWait(question: Question, event: Event) {
        val code = event.rejectCode ?: return
        if (question.attempt != null || question.result != null || event.rejecting != null) return
        event.rejecting = scope.launch {
            val active = mutex.withLock { current(question, event) }
            if (!active) return@launch
            val message = if (code == "ASK_TIMED_OUT") "The question answer window ended." else "The question claim could not be opened."
            questionWrite { ack(call(EVENT_RESULT, eventArgs(event, rejection(code, message))), nextTurn = false) }
            mutex.withLock { if (current(question, event)) event.releaseWait() }
        }
    }

    private fun blockedOffer(question: Question, offer: Presentation): RemoteQuestionResult? {
        if (!scope.isActive || questions[question.key] !== question || question.presentation !== offer) {
            return RemoteQuestionResult.CLOSED
        }
        question.result?.let { result ->
            // 迟答由 Host 按 callId 去重。用户可以在回复被宿主丢弃后手动再交一次。
            if (offer.event != null || result != RemoteQuestionResult.QUEUED) return result
        }
        return if (question.attempt != null) RemoteQuestionResult.CONFIRMING else null
    }

    private suspend fun canRespond(question: Question, event: Event?, action: AgentQuestionAction): Boolean {
        if (event == null) return question.nextTurn && action != AgentQuestionAction.Cancel
        if (!current(question, event) || !event.available) return false
        if (event.deadline?.elapsed() != true) return true
        expireWait(question, event, "ASK_TIMED_OUT")
        return false
    }

    private suspend fun respond(question: Question, offer: Presentation, action: AgentQuestionAction): RemoteQuestionResult {
        val event = offer.event
        val attempt = Any()
        val args = mutex.withLock {
            blockedOffer(question, offer)?.let { return it }
            if (!canRespond(question, event, action)) return RemoteQuestionResult.CLOSED
            val args = answerArgs(question, event, action) ?: return RemoteQuestionResult.UNSUPPORTED_ANSWER
            question.attempt = attempt
            args
        }
        val result = try {
            questionWrite {
                val endpoint = if (event == null) "userQuestions/answer" else EVENT_RESULT
                val result = ack(call(endpoint, args), nextTurn = event == null)
                if (question.callId == null && result == RemoteQuestionResult.CONFIRMING) RemoteQuestionResult.RECEIVED
                else result
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { finishWrite(question, event, attempt, RemoteQuestionResult.UNKNOWN) }
            throw cancelled
        }
        return withContext(NonCancellable) { finishWrite(question, event, attempt, result) }
    }

    private fun answerArgs(question: Question, event: Event?, action: AgentQuestionAction): JsonValue.JObject? {
        val answer = if (action is AgentQuestionAction.Answer) {
            question.form.encodeAnswers(action.answers) ?: return null
        } else null
        return if (event == null) obj("agentId" to sessionId, "callId" to question.callId, "answer" to answer)
        else eventArgs(event, if (answer == null) rejection("ASK_CANCELLED", "The user cancelled the question.")
            else obj("kind" to "result", "value" to answer))
    }

    private suspend fun finishWrite(
        question: Question,
        event: Event?,
        attempt: Any,
        result: RemoteQuestionResult,
    ): RemoteQuestionResult = mutex.withLock {
        if (!scope.isActive || question.attempt !== attempt) return@withLock RemoteQuestionResult.CLOSED
        question.attempt = null
        // 并发投影会单独送达真实答案，不能把本地草稿标成已答。
        if (question.ended != null) return@withLock RemoteQuestionResult.CLOSED
        if (result in setOf(RemoteQuestionResult.RETRY, RemoteQuestionResult.UNSUPPORTED_ANSWER)) {
            if (event != null && current(question, event)) rejectExpiredWait(question, event)
            publish(question)
        } else {
            question.result = result
            event?.releaseWait()
        }
        result
    }

    private fun current(question: Question, event: Event): Boolean =
        scope.isActive && eventSource === event.source && questions[question.key] === question && question.event === event

    private fun Question.availableEvent() = event?.takeIf { it.available && (callId == null || it.deadline != null) }

    private suspend fun publish(question: Question) {
        if (question.ended != null || question.result != null) return
        val event = question.availableEvent()
        if (event == null && !question.projected && question.presentation == null) return
        val offer = Presentation(question.form, event, question.nextTurn, event?.deadline?.wallMillis)
        if (question.presentation == offer) return
        question.presentation = offer
        val canSubmit = offer.nextTurn || event != null
        emit(RemoteQuestionUpdate.Present(
            key = question.key,
            form = offer.form,
            canSubmit = canSubmit,
            canCancel = event != null,
            nextTurn = offer.nextTurn,
            deadlineAtMillis = offer.deadlineAtMillis,
            respond = if (canSubmit) ({ action -> respond(question, offer, action) }) else null,
            managedByProjection = question.callId != null,
            nativeCallId = question.callId,
        ))
    }

    private suspend fun end(
        question: Question,
        state: AgentQuestionState,
        recoverable: Boolean = false,
    ) {
        retire(question, state, retireEvent = !recoverable)
        if (question.presentation != null) emit(RemoteQuestionUpdate.Ended(question.key, state, recoverable = recoverable))
    }

    private fun retire(question: Question, state: AgentQuestionState, retireEvent: Boolean = true) {
        questions.remove(question.key)
        revokeEvent(question, retire = retireEvent)
        question.ended = state
    }

    private fun revokeEvent(question: Question, retire: Boolean = true) {
        question.event?.let { event ->
            if (retire) retiredEventIds += event.id
            event.revoke()
        }
        question.event = null
    }

    // Host 给每次请求分配事件 ID，重开订阅只会改变负责答复的客户端 ID。
    private fun eventKey(id: String) = "harness:event:" + Json.canonical(Json.of(listOf(sessionId, id)))
    private fun timedKey(callId: String) = "harness:timed:" + Json.canonical(Json.of(listOf(sessionId, callId)))

    private fun eventArgs(event: Event, outcome: JsonValue.JObject) =
        obj("clientId" to event.source.clientId, "eventId" to event.id, "outcome" to outcome)

    private fun rejection(code: String, message: String) =
        obj("kind" to "rejected", "error" to obj("name" to "UserQuestionError", "code" to code, "message" to message))

    private fun ack(value: JsonValue, nextTurn: Boolean): RemoteQuestionResult {
        var payload: JsonValue? = value
        // 桥接和 Native 业务各可能包一层。必须处理两层的显式拒绝。
        for (depth in 0..1) {
            val error = payload.field("error")?.takeUnless { it == JsonValue.JNull }
            if (error != null || payload.flag("ok") == false) return rejectedQuestionWrite(error.text("code"))
            if (payload.flag("ok") != true) {
                if (depth == 0) return RemoteQuestionResult.UNKNOWN
                break
            }
            payload = payload.field("value")
        }
        return answerReceipt(payload, nextTurn)
    }

    private fun answerReceipt(payload: JsonValue?, nextTurn: Boolean): RemoteQuestionResult {
        return if (nextTurn) when (payload) {
            JsonValue.JBool(true) -> RemoteQuestionResult.QUEUED
            JsonValue.JBool(false) -> RemoteQuestionResult.CLOSED
            else -> RemoteQuestionResult.UNKNOWN
        } else when (payload) {
            null, JsonValue.JNull -> RemoteQuestionResult.CONFIRMING
            else -> RemoteQuestionResult.UNKNOWN
        }
    }

    private companion object {
        const val EVENT_RESULT = "\$events/result"
        const val PROJECTION_KEY = "userQuestions"
    }
}
