package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TimelineContractComposeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `展开过程卡能看见播报且终答继续使用原气泡`() {
        val note = assistant("note", "Checking the source.", ReplyPhase.PROGRESS)
        val live = assistant("remote-stream:draft", "The source is intact.", ReplyPhase.UNKNOWN)
            .copy(isStreaming = true, presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 1L))
        val entries = mutableStateOf(listOf(note, live))
        val generation = mutableStateOf(GenerationState.RUNNING)
        compose.setContent {
            MaterialTheme {
                MessageTimeline(
                    entries = entries.value,
                    generation = generation.value,
                    generationId = "turn",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            }
        }
        val answerTag = "message-bubble:${live.key}"
        compose.onNodeWithTag(answerTag).assertIsDisplayed()
        compose.onNodeWithText(live.text).assertIsDisplayed()
        compose.onNodeWithText(note.text).assertDoesNotExist()

        compose.onNodeWithTag(processRevealKey(note.key)).performClick()
        compose.onNodeWithText(note.text).assertIsDisplayed()
        compose.onNodeWithTag(answerTag).assertIsDisplayed()

        compose.runOnIdle {
            entries.value = listOf(note, live.copy(key = "host-reply", isStreaming = false, replyPhase = ReplyPhase.FINAL))
            generation.value = GenerationState.COMPLETED
        }
        compose.onNodeWithTag(answerTag).assertIsDisplayed()
        compose.onNodeWithText(live.text).assertIsDisplayed()
        compose.onNodeWithText(note.text).assertIsDisplayed()
    }

    private fun assistant(key: String, text: String, phase: ReplyPhase) = TimelineEntry(
        key = key,
        sender = "assistant",
        text = text,
        isUser = false,
        timestamp = 1L,
        pendingAcceptance = false,
        batchGroupId = null,
        generationId = "turn",
        replyPhase = phase,
    )

    @Test
    fun `带过程的回复在部分正文上屏后确认时继续原有进度`() {
        val payload = "字".repeat(150)
        val note = assistant("note", "Checking the source.", ReplyPhase.PROGRESS)
        val live = assistant("remote-stream:draft", payload, ReplyPhase.UNKNOWN)
            .copy(isStreaming = true, presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 5L))
        val entries = mutableStateOf(listOf(note))
        val generation = mutableStateOf(GenerationState.RUNNING)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries.value, modifier = Modifier.width(320.dp), generation = generation.value, generationId = "turn")
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.runOnIdle { entries.value = listOf(note, live) }
        compose.waitUntil(5_000) {
            compose.mainClock.advanceTimeByFrame()
            visibleReply().length in 4 until payload.length
        }
        val before = visibleReply()

        compose.runOnIdle {
            val settled = live.copy(
                key = "host-reply",
                replyPhase = ReplyPhase.FINAL,
                presentation = StreamPresentationMetadata(StreamPresentationOrigin.SNAPSHOT, 1L),
                isStreaming = false,
            )
            entries.value = listOf(note, settled)
            generation.value = GenerationState.COMPLETED
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        val nextFrame = visibleReply()
        assertTrue(
            "确认前后可见字符数应连续，起始 ${before.length}，确认后 ${nextFrame.length}",
            nextFrame.startsWith(before) && nextFrame.length < payload.length,
        )
        compose.onNodeWithTag("message-bubble:${live.key}").assertIsDisplayed()
        compose.waitUntil(5_000) {
            compose.mainClock.advanceTimeByFrame()
            visibleReply() == payload
        }
    }

    private fun visibleReply(): String = compose.onAllNodes(hasText("字", substring = true), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .flatMap { it.config[SemanticsProperties.Text] }
        .map { it.text }
        .filter { text -> text.all { it == '字' } }
        .maxByOrNull { it.length }.orEmpty()
}
