package com.openandroidintelligence.assistant

import android.os.SystemClock
import com.openandroidintelligence.conversation.assistant.ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS
import com.openandroidintelligence.conversation.assistant.AssistantHandoffDto
import com.openandroidintelligence.conversation.assistant.AssistantHandoffState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 两个入口共用请求身份、期限和回执处理。 */
internal class AssistantHandoffCoordinator(
    private val client: AssistantBridgeClient,
    private val onFinished: () -> Unit,
    private val onAccepted: (AssistantHandoffDto, String) -> Boolean,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var accepted: Pair<AssistantHandoffDto, String>? = null

    fun request() {
        if (job?.isActive == true) return
        accepted?.let { (result, token) ->
            if (client.state.value.sessionId == token) {
                if (onAccepted(result, token)) accepted = null
                onFinished()
                return
            }
            accepted = null
        }
        val token = client.state.value.sessionId
        if (token.isNullOrBlank()) {
            client.showHandoffAdvisory(AssistantHandoffMessages.notConnected(client.context))
            onFinished()
            return
        }
        val id = java.util.UUID.randomUUID().toString()
        val deadline = SystemClock.elapsedRealtime() + ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS
        if (!client.requestHandoff(id, deadline)) {
            client.showHandoffAdvisory(AssistantHandoffMessages.notConnected(client.context))
            onFinished()
            return
        }
        job = scope.launch {
            val state = withTimeoutOrNull(ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS) {
                client.state.first { state ->
                    val result = state.handoff
                    state.sessionId != token ||
                        (result?.handoffId == id && AssistantHandoffState.of(result.state) != AssistantHandoffState.PENDING)
                }
            }
            onFinished()
            val result = state?.handoff
            when {
                state == null -> client.showHandoffAdvisory(AssistantHandoffMessages.timeout(client.context))
                state.sessionId != token -> Unit
                result != null && AssistantHandoffState.of(result.state) == AssistantHandoffState.ACCEPTED -> {
                    accepted = result to token
                    if (onAccepted(result, token)) accepted = null
                }
                result != null && AssistantHandoffState.of(result.state) == AssistantHandoffState.REJECTED ->
                    client.showHandoffAdvisory(result.reason.ifBlank { AssistantHandoffMessages.rejected(client.context) })
            }
        }
    }

    fun reset() {
        job?.cancel()
        job = null
        accepted = null
    }
}
