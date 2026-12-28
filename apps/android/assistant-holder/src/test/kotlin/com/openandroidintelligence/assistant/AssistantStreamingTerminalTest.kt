package com.openandroidintelligence.assistant

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantStreamingTerminalTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `系统助理收到本轮终态后立刻显示实时末段`() {
        val question = TimelineEntry("u1", "user", "核对结果", true, 1L, false, null)
        val previews = AssistantLocalPreviews()
        val reply = TimelineEntry("a1", "assistant", "字".repeat(116), false, 2L, false, null,
            isStreaming = true,
            generationId = "current-turn",
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 1),
        )
        var entries by mutableStateOf(listOf(question))
        var generation by mutableStateOf(GenerationState.RUNNING)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                AssistantTimelineView(entries, previews, threadId = "turn-thread", generation = generation,
                    generationId = "current-turn")
            }
        }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithText("正在思考").assertIsDisplayed()

        compose.runOnIdle { entries = listOf(question, reply) }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithText("字", substring = true).assertIsDisplayed()
        compose.onNodeWithText(reply.text).assertDoesNotExist()

        compose.runOnIdle {
            entries = listOf(question, reply.copy(text = reply.text + "\n\n实时末段已到", isStreaming = false,
                presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 2)))
            generation = GenerationState.COMPLETED
        }
        repeat(4) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithText("实时末段已到").assertIsDisplayed()
        compose.onNodeWithText("正在思考").assertDoesNotExist()
    }
}
