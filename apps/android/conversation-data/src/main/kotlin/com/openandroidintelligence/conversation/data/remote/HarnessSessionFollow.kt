package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.question.HarnessQuestionAdapter
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/** 将 Harness 正文、审批和提问帧按会话交给同一跟随流。 */
internal class HarnessSessionFollow(
    private val channel: RemoteRpcChannel,
    private val wire: RemoteCarrierWire,
    private val stream: (String, JsonValue.JObject) -> Flow<JsonValue>,
) {
    fun eventSubscriptions(scope: CoroutineScope) = HarnessEventSubscriptions(
        scope, channel, frames = { stream("\$events", obj()) },
        sendResult = { args, beforeDispatch ->
            wire.call(obj("endpoint" to "\$events/result", "payload" to obj("args" to args)), beforeDispatch = beforeDispatch)
        },
    )

    fun open(
        sessionId: String,
        questionControls: Flow<RemoteFollowFrame>?,
        sharedEvents: HarnessEventSubscriptions? = null,
    ): Flow<RemoteFollowFrame> = channelFlow {
        val questionLifetime = SupervisorJob(coroutineContext[Job])
        val questionScope = CoroutineScope(coroutineContext + questionLifetime)
        val localEventLifetime = if (sharedEvents == null) Job(coroutineContext[Job]) else null
        val subscriptions = sharedEvents ?: eventSubscriptions(CoroutineScope(coroutineContext + checkNotNull(localEventLifetime)))
        val questions = HarnessQuestionAdapter(
            sessionId,
            questionScope,
            call = { endpoint, args ->
                if (endpoint == "\$events/result") subscriptions.replyQuestion(sessionId, args) { questionLifetime.isActive }
                else wire.call(obj("endpoint" to endpoint, "payload" to obj("args" to args)))
            },
            attachWait = { args -> stream("userQuestions/attachWait", args).filter { !it.isCarrierMarker() } },
            emit = { send(RemoteFollowFrame(JsonValue.JNull, questionUpdate = it)) },
        )
        val control = questionControls?.let { controls ->
            launch(start = CoroutineStart.UNDISPATCHED) {
                controls.collect { frame ->
                    questions.acceptProjection(frame.value)
                    frame.questionControlStatus?.let { send(RemoteFollowFrame(JsonValue.JNull, questionControlStatus = it)) }
                }
            }
        }
        val events = launch(start = CoroutineStart.UNDISPATCHED) {
            subscriptions.forSession(sessionId).collect { frame ->
                questions.acceptEvent(frame.value)
                if (frame.sharedEventsStatus != null || !frame.value.isCarrierMarker()) send(frame)
            }
            questions.closeEventSource()
        }
        try {
            stream("session/follow", obj("request" to obj("address" to obj("kind" to "session", "sessionId" to sessionId),
                "assistantStream" to true))).collect { value ->
                questions.acceptProjection(value, fromSessionFollow = true)
                send(RemoteFollowFrame(value, approvalJournal = true))
            }
        } finally {
            questionLifetime.cancel()
            localEventLifetime?.cancel()
            events.cancel()
            control?.cancel()
        }
    }

    private fun JsonValue.isCarrierMarker(): Boolean = text("type") in setOf("remote-stream-ready", "remote-stream-closed")
}
