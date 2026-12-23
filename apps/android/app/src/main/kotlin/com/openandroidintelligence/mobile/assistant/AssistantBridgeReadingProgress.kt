package com.openandroidintelligence.mobile.assistant

import com.openandroidintelligence.conversation.assistant.AssistantReadingCommand
import com.openandroidintelligence.conversation.assistant.AssistantReadingState
import com.openandroidintelligence.conversation.assistant.AssistantReadingTarget
import com.openandroidintelligence.conversation.assistant.canRecordAssistantVisitWithoutReply
import com.openandroidintelligence.conversation.assistant.loadAssistantReadingState
import com.openandroidintelligence.conversation.assistant.validatedAgainst
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 每次绑定或切换活动会话后异步读取共享镜像，不在主线程读盘。 */
internal class AssistantBridgeReadingProgress {
    private var owner: WorkbenchController? = null
    private var target: AssistantReadingTarget? = null
    private var state: AssistantReadingState? = null
    private var loading: Job? = null
    private var offeredVisitWithoutReply = false

    fun reset() {
        loading?.cancel()
        loading = null
        owner = null
        target = null
        state = null
        offeredVisitWithoutReply = false
    }

    fun project(
        sessionId: String?,
        controller: WorkbenchController?,
        snapshot: WorkbenchUiState?,
        jobs: CoroutineScope,
        refreshRequested: Boolean,
        visible: Boolean,
        publish: () -> Unit,
    ): AssistantReadingState? {
        val current = snapshot.readingTarget(sessionId)
        if (controller == null || snapshot == null || current == null) {
            reset()
            return null
        }
        val changed = owner !== controller || target != current
        if (changed) {
            reset()
            owner = controller
            target = current
            state = AssistantReadingState(current.navigationEpoch, loading = true)
        }
        if (changed || refreshRequested) refresh(controller, current, jobs, publish)
        return projectVisit(snapshot, visible)
    }

    private fun projectVisit(snapshot: WorkbenchUiState, visible: Boolean): AssistantReadingState? {
        val projected = state?.copy(emptyConversation = snapshot.canRecordAssistantVisitWithoutReply()) ?: return null
        // 少量延迟合并回传时首答可能已到达。只接受当前导航曾在可见状态收到的访问机会。
        if (visible && projected.available && !projected.loading && projected.emptyConversation) {
            offeredVisitWithoutReply = true
        }
        return projected
    }

    /** 首帧优先使用共享缓存，回到同一会话时保留已经显示的位置并刷新。 */
    private fun refresh(
        controller: WorkbenchController,
        current: AssistantReadingTarget,
        jobs: CoroutineScope,
        publish: () -> Unit,
    ) {
        val cached = controller.cachedReadingProgress(current.conversationId)
        if (cached != null) {
            loading?.cancel()
            loading = null
            state = AssistantReadingState(current.navigationEpoch, cached)
        } else if (loading?.isActive != true) {
            loading = jobs.launch(Dispatchers.Main) {
                val result = controller.loadAssistantReadingState(current)
                if (owner !== controller || target != current) return@launch
                if (result != state && (result.available || state?.loading == true)) {
                    state = result
                    publish()
                }
            }
        }
    }

    fun record(sessionId: String?, controller: WorkbenchController, request: AssistantReadingCommand) {
        val snapshot = controller.state.value
        val current = snapshot.readingTarget(sessionId)
        if (owner !== controller || current != target || current != request.target) return
        val initial = state?.takeIf { it.available && !it.loading } ?: return
        val entries = (snapshot.displayedTimeline as? Loadable.Ready)?.value.orEmpty()
        val verified = request.progress.validatedAgainst(entries, offeredVisitWithoutReply) ?: return
        controller.recordReadingProgress(request.target.conversationId, verified, request.flush)
        val shared = controller.cachedReadingProgress(request.target.conversationId)
        state = initial.copy(progress = shared ?: verified.retainingNewerMarks(initial.progress))
    }
}

private fun WorkbenchUiState?.readingTarget(sessionId: String?): AssistantReadingTarget? {
    if (this == null || sessionId.isNullOrBlank() || activeThreadId.isNullOrBlank()) return null
    return AssistantReadingTarget(sessionId, requireNotNull(activeThreadId), timelineRequestEpoch)
}
