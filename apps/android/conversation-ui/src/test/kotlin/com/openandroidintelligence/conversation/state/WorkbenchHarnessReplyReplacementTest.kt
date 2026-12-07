package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.TimelineUpsert
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchHarnessReplyReplacementTest {
    @Test fun `停止后的旧分片与原生回复一次替换`() = runTest {
        val host = WorkbenchGenerationHost()
        val controller = openGenerationWorkbench(host)
        val observed = mutableListOf<List<String>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            controller.state.collect { state ->
                observed += (state.timeline as? Loadable.Ready)?.value.orEmpty().map { it.key }
            }
        }
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            host.emit(reply("remote-stream:attempt", "临时正文", "STREAMING", 2L, placeholder = true))
            runCurrent()
            host.setGeneration("turn-a", GenerationState.CANCELLED)
            runCurrent()
            assertEquals(listOf("remote-stream:attempt"), observed.last())
            val afterStop = observed.size

            host.emit(reply("native", "持久正文", "CONFIRMED", 3L)
                .copy(projectionRetractions = mapOf("remote-stream:attempt" to 3L)))
            runCurrent()
            assertEquals(listOf(listOf("native")), observed.drop(afterStop).distinct())
        } finally {
            controller.close()
        }
    }

    private fun reply(id: String, text: String, state: String, revision: Long, placeholder: Boolean = false) =
        TimelineUpsert("event-$revision", revision, revision, TimelineMessage(
            id, "assistant", listOf(MessagePart.Text(text)), revision, state, generationTestThread,
            contentRevision = revision, generationId = "turn-a", localPlaceholder = placeholder,
        ))
}
