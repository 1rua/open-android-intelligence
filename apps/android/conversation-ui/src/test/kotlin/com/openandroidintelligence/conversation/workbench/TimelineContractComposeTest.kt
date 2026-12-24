package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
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
@Config(sdk = [34], qualifiers = "zh-rCN-w400dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TimelineContractComposeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test fun 旧格式中的隐藏思考和重复分隔线不能越过正文气泡边界() {
        val raw = "甲\n\n---\n\n<think><system-reminder>内部记录</system-reminder></think>" +
            "乙\n\n<tool_call name=\"read\">查</tool_call>丙\n\n---\n\n结论"
        val mixed = assistant("mixed", raw, ReplyPhase.UNKNOWN)
        compose.setContent { MaterialTheme { MessageTimeline(listOf(mixed), generation = GenerationState.COMPLETED) } }
        compose.onNodeWithText("内部记录", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("甲").assertIsDisplayed()
        compose.onNodeWithText("乙").assertIsDisplayed()
        compose.onAllNodes(hasText("丙"), useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun `过程回答气泡隔开前后工具卡且终答继续使用原气泡`() {
        val prepare = tool("prepare", "read_file")
        val note = assistant("note", "Checking the source.", ReplyPhase.PROGRESS)
        val verify = tool("verify", "check_file")
        val live = assistant("remote-stream:draft", "The source is intact.", ReplyPhase.UNKNOWN)
            .copy(isStreaming = true, presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 1L))
        val entries = mutableStateOf(listOf(prepare, note, verify, live))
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
        val noteTag = "message-bubble:${note.key}"
        val prepareTag = processRevealKey(prepare.key)
        val verifyTag = processRevealKey(verify.key)
        assertRowOrder(prepareTag, noteTag, verifyTag, answerTag)
        compose.onNodeWithText(note.text).assertIsDisplayed()
        compose.onNodeWithText("[read_file]").assertDoesNotExist()
        compose.onNodeWithText("[check_file]").assertDoesNotExist()

        compose.onNodeWithTag(prepareTag).performClick()
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        compose.onNodeWithText("[check_file]").assertDoesNotExist()

        compose.runOnIdle {
            val settled = live.copy(key = "host-reply", isStreaming = false, replyPhase = ReplyPhase.FINAL)
            entries.value = listOf(prepare, note, verify, settled)
            generation.value = GenerationState.COMPLETED
        }
        assertRowOrder(prepareTag, noteTag, verifyTag, answerTag)
        compose.onNodeWithText(live.text).assertIsDisplayed()
        compose.onNodeWithText(note.text).assertIsDisplayed()
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        compose.onNodeWithText("[check_file]").assertDoesNotExist()
    }

    private fun assertRowOrder(vararg tags: String) {
        val positions = tags.map { compose.onNodeWithTag(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top }
        assertTrue("工具卡与回复气泡应从上到下按发生顺序排列，实际位置为 $positions", positions.zipWithNext().all { (a, b) -> a < b })
    }

    private fun tool(key: String, name: String) = assistant(key, "", ReplyPhase.UNKNOWN).copy(
        executionSteps = listOf(NativeExecutionStep(key, key, name, "{}", status = NativeExecutionStatus.COMPLETED)),
    )

    @Test
    fun `共用宿主编号的思考中途回复工具和终答按各自位置只显示一次`() {
        val progress = "正在核对原始数据。"
        val final = "核对完成。"
        val call = NativeExecutionStep("read", "event", "read_file", "{}", status = NativeExecutionStatus.COMPLETED)
        val answer = assistant("mixed", progress + final, ReplyPhase.UNKNOWN).copy(
            executionSteps = listOf(call),
            timelineSteps = listOf(
                ExecutionTimelineStep.ThinkingStep("thought", "确定数据来源", 0, true, 0),
                ExecutionTimelineStep.ToolCallStep(call, progress.length, 1),
            ),
        )
        val current = mutableStateOf(answer)
        compose.setContent {
            MaterialTheme { MessageTimeline(listOf(current.value), generation = GenerationState.COMPLETED, generationId = "turn") }
        }
        compose.onNodeWithText(progress).assertIsDisplayed()
        compose.onNodeWithText(final).assertIsDisplayed()
        // 归档只补齐终答标记，正文范围和工具顺序都没有改变。
        compose.runOnIdle { current.value = answer.copy(replyPhase = ReplyPhase.FINAL) }

        val first = compose.onNodeWithTag(processRevealKey(answer.key)).assertIsDisplayed()
        val middle = compose.onNodeWithText(progress).assertIsDisplayed()
        val second = compose.onNodeWithText("1 次工具调用").assertIsDisplayed()
        val last = compose.onNodeWithText(final).assertIsDisplayed()
        val positions = listOf(first, middle, second, last).map { it.fetchSemanticsNode().boundsInRoot.top }
        assertTrue("思考、过程回答、工具和终答应按顺序出现，实际位置为 $positions", positions.zipWithNext().all { (a, b) -> a < b })

        second.performClick()
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        compose.onNodeWithText("确定数据来源").assertDoesNotExist()
        first.performClick()
        compose.onAllNodes(hasText(progress), useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodes(hasText(final), useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodes(hasTestTag("message-bubble:${answer.key}"), useUnmergedTree = true).assertCountEquals(1)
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
