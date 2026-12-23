package com.openandroidintelligence.assistant

import android.os.Handler
import com.openandroidintelligence.conversation.assistant.AssistantReadingBinding
import com.openandroidintelligence.conversation.assistant.AssistantReadingCommand
import com.openandroidintelligence.conversation.assistant.AssistantReadingTarget
import com.openandroidintelligence.conversation.assistant.encodeReadingProgressCommand
import com.openandroidintelligence.conversation.state.ConversationReadingProgress

/** 同一客户端内合并排版回调，离开浮层前及时交给主进程持久化。 */
internal class AssistantReadingReporter(
    private val handler: Handler,
    private val visible: () -> Boolean,
    private val send: (String) -> Boolean,
) {
    private var target: AssistantReadingTarget? = null
    private var bindingGeneration = 0L
    private var localProgress: ConversationReadingProgress? = null
    private var pending = false
    private var dirty = false
    private val deliver = Runnable { dispatch(flush = false) }

    fun published(state: AssistantState, scopeChanged: Boolean) {
        val current = state.readingTarget()
        if (scopeChanged || target != current) {
            reset()
            target = current
        }
    }

    fun binding(state: AssistantState): AssistantReadingBinding? {
        val current = state.readingTarget()?.takeIf { it == target } ?: return null
        val initial = state.reading ?: return null
        val generation = bindingGeneration
        val progress = localProgress?.retainingNewerMarks(initial.progress) ?: initial.progress
        return AssistantReadingBinding(current, initial.copy(progress = progress),
            state.readingIncompleteKeys, state.readingIncompleteThoughtKeys) { mark, flush ->
            if (generation == bindingGeneration) record(current, mark, flush)
        }
    }

    private fun record(current: AssistantReadingTarget, progress: ConversationReadingProgress, flush: Boolean) {
        if (current != target || !visible()) return
        localProgress = progress.retainingNewerMarks(localProgress)
        dirty = true
        if (flush) dispatch(flush = true)
        else if (!pending) {
            pending = true
            handler.postDelayed(deliver, REPORT_INTERVAL_MILLIS)
        }
    }

    private fun dispatch(flush: Boolean) {
        handler.removeCallbacks(deliver)
        pending = false
        val current = target ?: return
        val progress = localProgress ?: return
        if (!dirty) return
        val payload = encodeReadingProgressCommand(AssistantReadingCommand(current, progress, flush)) ?: return
        if (send(payload) && flush) dirty = false
    }

    fun flush() = dispatch(flush = true)

    fun reset() {
        handler.removeCallbacks(deliver)
        bindingGeneration++
        target = null
        localProgress = null
        pending = false
        dirty = false
    }

    private companion object {
        const val REPORT_INTERVAL_MILLIS = 250L
    }
}
