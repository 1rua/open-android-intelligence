package com.openandroidintelligence.mobile.assistant

import com.openandroidintelligence.conversation.assistant.AssistantReadingCommand
import com.openandroidintelligence.conversation.assistant.AssistantReadingState
import com.openandroidintelligence.conversation.assistant.AssistantReadingTarget
import com.openandroidintelligence.conversation.assistant.loadAssistantReadingState
import com.openandroidintelligence.conversation.assistant.validatedAgainst
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 每次绑定或切换活动会话后异步读取共享镜像，不在主线程读盘。 */
internal class AssistantBridgeReadingProgress {
    private var owner: WorkbenchController? = null
    private var target: AssistantReadingTarget? = null
    private var state: AssistantReadingState? = null
    private var loading: Job? = null

    fun reset() {
        loading?.cancel()
        loading = null
        owner = null
        target = null
        state = null
    }

    fun project(
        sessionId: String?,
        controller: WorkbenchController?,
        snapshot: WorkbenchUiState?,
        jobs: CoroutineScope,
        publish: () -> Unit,
    ): AssistantReadingState? {
        val current = snapshot.readingTarget(sessionId)
        if (controller == null || current == null) {
            reset()
            return null
        }
        if (owner !== controller || target != current) {
            reset()
            owner = controller
            target = current
            state = AssistantReadingState(current.navigationEpoch, loading = true)
            loading = jobs.launch {
                val result = controller.loadAssistantReadingState(current)
                if (owner === controller && target == current) {
                    state = result
                    publish()
                }
            }
        }
        return state?.copy(emptyConversation = snapshot.isHydratedEmpty())
    }

    fun record(sessionId: String?, controller: WorkbenchController, request: AssistantReadingCommand) {
        val snapshot = controller.state.value
        val current = snapshot.readingTarget(sessionId)
        if (owner !== controller || current != target || current != request.target) return
        val initial = state?.takeIf { it.available && !it.loading } ?: return
        val entries = (snapshot.displayedTimeline as? Loadable.Ready)?.value.orEmpty()
        val verified = request.progress.validatedAgainst(entries, snapshot.isHydratedEmpty()) ?: return
        val combined = verified.retainingNewerMarks(initial.progress)
        state = initial.copy(progress = combined)
        controller.recordReadingProgress(request.target.conversationId, verified, request.flush)
    }
}

private fun WorkbenchUiState?.readingTarget(sessionId: String?): AssistantReadingTarget? {
    if (this == null || sessionId.isNullOrBlank() || activeThreadId.isNullOrBlank()) return null
    return AssistantReadingTarget(sessionId, requireNotNull(activeThreadId), timelineRequestEpoch)
}

private fun WorkbenchUiState?.isHydratedEmpty(): Boolean =
    this != null && historyHydrated && displayedTimeline == Loadable.Empty
