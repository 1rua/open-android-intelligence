package com.openandroidintelligence.assistant

import android.os.SystemClock
import com.openandroidintelligence.conversation.assistant.ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS
import com.openandroidintelligence.conversation.assistant.AssistantHandoffDto
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.assistant.AssistantHandoffState
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 两个助手入口先启动目标工作台，收到接管回执后再关闭本次会话。 */
internal class AssistantHandoffCoordinator(
    private val client: AssistantBridgeClient,
    private val onFinished: () -> Unit,
    private val onPrepared: (AssistantHandoffDto, AssistantHandoffKey) -> Boolean,
    private val onCommitted: () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    var awaitingWorkbench = false
        private set

    fun request() {
        if (job?.isActive == true) return
        if (client.screenPreparation.hasPending) {
            client.showAdvisory(client.context.getString(UiR.string.conv_composer_attachment_preparing))
            onFinished()
            return
        }
        val token = client.state.value.sessionId
        if (token.isNullOrBlank()) {
            client.showHandoffAdvisory(AssistantHandoffMessages.notConnected(client.context))
            onFinished()
            return
        }
        val key = AssistantHandoffKey(token, java.util.UUID.randomUUID().toString())
        val deadline = SystemClock.elapsedRealtime() + ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS
        if (!client.requestHandoff(key.handoffId, deadline)) {
            client.showHandoffAdvisory(AssistantHandoffMessages.notConnected(client.context))
            onFinished()
            return
        }
        observeHandoff(key, deadline)
    }

    private fun observeHandoff(key: AssistantHandoffKey, deadline: Long) {
        val token = key.sessionToken
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val prepared = awaitResult(key, deadline, AssistantHandoffState.PREPARED, AssistantHandoffState.REJECTED)
                if (prepared == null) {
                    client.cancelHandoff(key.handoffId)
                    if (client.state.value.sessionId == token) {
                        client.showHandoffAdvisory(AssistantHandoffMessages.timeout(client.context))
                    }
                    return@launch
                }
                if (AssistantHandoffState.of(prepared.state) == AssistantHandoffState.REJECTED) {
                    showRejected(prepared)
                    return@launch
                }
                awaitingWorkbench = true
                if (!onPrepared(prepared, key)) {
                    client.cancelHandoff(key.handoffId)
                    client.showHandoffAdvisory(AssistantHandoffMessages.rejected(client.context))
                    return@launch
                }
                val committed = awaitResult(key, deadline, AssistantHandoffState.ACCEPTED, AssistantHandoffState.REJECTED)
                awaitingWorkbench = false
                when (AssistantHandoffState.of(committed?.state)) {
                    AssistantHandoffState.ACCEPTED -> onCommitted()
                    AssistantHandoffState.REJECTED -> showRejected(requireNotNull(committed))
                    else -> if (client.state.value.sessionId == token) {
                        client.cancelHandoff(key.handoffId)
                        // 启动后若收不到回执，主工作台可能已完成接管，不能断言草稿仍归助手。
                        client.showHandoffAdvisory(client.context.getString(UiR.string.assistant_main_enter_session_failed))
                    }
                }
            } finally {
                awaitingWorkbench = false
                onFinished()
            }
        }.also { it.start() }
    }

    private suspend fun awaitResult(
        key: AssistantHandoffKey,
        deadline: Long,
        expected: AssistantHandoffState,
        rejected: AssistantHandoffState,
    ): AssistantHandoffDto? = withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
        client.state.first { state ->
            val result = state.handoff
            val phase = AssistantHandoffState.of(result?.state)
            state.sessionId != key.sessionToken || (result?.handoffId == key.handoffId &&
                (phase == expected || phase == rejected))
        }.takeIf { it.sessionId == key.sessionToken }?.handoff
    }

    private fun showRejected(result: AssistantHandoffDto) {
        client.showHandoffAdvisory(result.reason.ifBlank { AssistantHandoffMessages.rejected(client.context) })
    }

    fun reset() {
        job?.cancel()
        job = null
    }
}
