package com.openandroidintelligence.conversation.workbench

import android.content.ClipboardManager
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import kotlin.test.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 回合级执行步骤在真实 [MessageTimeline] 中的界面契约（R3）：
 * - 从首个执行步骤起显示默认收起的过程卡，展开后按发生顺序显示思考与工具；
 * - 完成后的单步思考/工具卡默认收起，点击各自独立展开/收起；
 * - 没有执行块的普通多条助手消息保持逐条；
 * - 中断、只有工具没有最终回答时也不伪造回答。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MessageTimelineExecutionTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun executionStepsRenderInChronologicalOrderAboveFinalAnswerWithoutGlobalPanel() {
        val entries = listOf(
            user("帮我打开设置"),
            assistant("<think>先确认设备状态</think>", key = "msg_thought", timestamp = 2L),
            assistant(
                """
                <tool_call name="adb_shell">
                  <command>am start -a android.settings.SETTINGS</command>
                  <result status="success">设置已打开</result>
                </tool_call>
                """.trimIndent(),
                key = "msg_tool",
                timestamp = 3L,
            ),
            assistant("设置应用已经打开了。", key = "msg_final", timestamp = 4L),
        )

        compose.setContent {
            MaterialTheme { MessageTimeline(entries) }
        }

        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()

        val summaryTop = compose.onNodeWithText("1 次工具调用").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val finalTopCollapsed = compose.onNodeWithText("设置应用已经打开了。", substring = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(summaryTop < finalTopCollapsed, "过程折叠大卡片应在最终回答上方")
        compose.onNodeWithText("[adb_shell]", substring = true).assertDoesNotExist()

        compose.onNodeWithText("1 次工具调用").performClick()
        val thoughtTop = compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val toolTop = compose.onNodeWithText("[adb_shell]", substring = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val finalTop = compose.onNodeWithText("设置应用已经打开了。", substring = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top

        assertTrue(thoughtTop < toolTop, "思考卡片应在工具卡片上方")
        assertTrue(toolTop < finalTop, "工具卡片应在最终回答上方")

        // 单张思考卡完成后默认收起，点击自身可独立展开
        compose.onNodeWithText("先确认设备状态", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已思考", substring = true).performClick()
        compose.onNodeWithText("先确认设备状态", substring = true).assertIsDisplayed()
    }

    @Test
    fun copyingToolCommandKeepsTheToolAndItsProcessExpanded() {
        val command = "printf 'tool-command'"
        val entry = assistant(
            """
            <tool_call name="bash">
              <command>$command</command>
              <output>命令结果</output>
            </tool_call>
            """.trimIndent(),
            key = "tool-command",
            timestamp = 2L,
        )
        compose.setContent { MaterialTheme { MessageTimeline(listOf(entry)) } }

        val process = compose.onNodeWithText("1 次工具调用")
        val width = process.fetchSemanticsNode().boundsInRoot.width
        compose.mainClock.autoAdvance = false
        process.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(300)
        assertEquals(width, process.fetchSemanticsNode().boundsInRoot.width, 0.5f)
        process.performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        val tool = compose.onNodeWithText("[bash]", substring = true)
        tool.performClick()
        compose.onNodeWithContentDescription("复制").assertIsDisplayed().performClick()

        val expanded = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开")
        process.assert(expanded)
        tool.assert(expanded)
        compose.onNodeWithText("命令结果", substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("已复制").assertIsDisplayed()
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        assertEquals(command, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `首个实时思考挂载收起的过程卡`() {
        val entries = listOf(
            user("现在几点"),
            assistant("<think>正在查询系统时间", key = "msg_live", timestamp = 2L, isStreaming = true),
        )

        compose.setContent {
            MaterialTheme { MessageTimeline(entries) }
        }

        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已收起") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("正在思考", substring = true).assertDoesNotExist()
        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("正在思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("正在查询系统时间", substring = true).assertIsDisplayed()
        compose.onNodeWithText("已完成", substring = true).assertDoesNotExist()
    }

    @Test
    fun `无共同步骤标识的纯思考卡交接到历史行后仍展开`() {
        val live = assistant("", key = "remote-stream:a", timestamp = 2L, isStreaming = true).copy(
            generationId = "turn",
            reasoning = listOf(MessageReasoning("live-thought", "检查状态", 0, false)),
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 1),
        )
        val confirmed = live.copy(
            key = "confirmed",
            text = "检查完成。",
            isStreaming = false,
            reasoning = listOf(MessageReasoning("history-thought", "已核对状态", 0, true)),
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.SNAPSHOT, 2),
        )
        val request = user("检查一下")
        var current by mutableStateOf(live)
        compose.setContent { MaterialTheme { MessageTimeline(listOf(request, current)) } }

        val process = compose.onNodeWithText("思考过程")
        process.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已收起"))
        process.performClick()
        compose.runOnIdle { current = confirmed }

        process.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开"))
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("检查完成。").assertIsDisplayed()
    }

    @Test
    fun `只有调用标识时首帧可见计数且补名与终答保留展开状态`() {
        val unnamed = NativeExecutionStep("call-1", "start", "", "{}", status = NativeExecutionStatus.RUNNING)
        val waiting = assistant("", key = "live", timestamp = 2L, isStreaming = true).copy(
            generationId = "run",
            executionSteps = listOf(unnamed),
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 1),
        )
        var entries by mutableStateOf(emptyList<TimelineEntry>())
        compose.setContent { MaterialTheme { MessageTimeline(entries) } }

        compose.runOnIdle { entries = listOf(waiting) }
        compose.onNodeWithText("1 次工具调用").assertIsDisplayed()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已收起") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("1 次工具调用").performClick()
        // 展开后依然只有外层卡可点击，匿名调用不会生成子卡。
        compose.onAllNodes(hasClickAction()).assertCountEquals(1)

        val named = unnamed.copy(toolName = "read_file", arguments = "a.kt")
        val second = unnamed.copy(stepId = "call-2", eventId = "second")
        compose.runOnIdle { entries = listOf(waiting.copy(executionSteps = listOf(named, second))) }
        compose.onNodeWithText("2 次工具调用").assertIsDisplayed()
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        compose.onNodeWithText("[tool]").assertDoesNotExist()

        val finished = waiting.copy(
            key = "history",
            text = "检查已完成。",
            isStreaming = false,
            executionGenerationState = GenerationState.COMPLETED,
            executionSteps = listOf(named.copy(output = "检查结果", status = NativeExecutionStatus.COMPLETED), second),
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.SNAPSHOT, 2),
        )
        compose.runOnIdle { entries = listOf(finished) }
        compose.onNodeWithText("2 次工具调用").assertIsDisplayed()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        compose.onNodeWithText("检查已完成。").assertIsDisplayed()
    }

    @Test
    fun ordinaryMultipleAssistantMessagesStaySeparate() {
        val entries = listOf(
            user("你好"),
            assistant("第一段回复", key = "msg_1", timestamp = 2L),
            assistant("第二段回复", key = "msg_2", timestamp = 3L),
        )

        compose.setContent {
            MaterialTheme { MessageTimeline(entries) }
        }

        compose.onNodeWithText("第一段回复", substring = true).assertIsDisplayed()
        compose.onNodeWithText("第二段回复", substring = true).assertIsDisplayed()
        compose.onNodeWithText("已完成", substring = true).assertDoesNotExist()
    }

    @Test
    fun finishedToolOnlyTurnRendersCardWithoutInventingAFinalAnswer() {
        val entries = listOf(
            user("执行一下"),
            assistant(
                """
                <tool_call name="adb_shell">
                  <command>input keyevent KEYCODE_HOME</command>
                  <result status="success">已回到桌面</result>
                </tool_call>
                """.trimIndent(),
                key = "msg_tool_only",
                timestamp = 2L,
            ),
        )

        compose.setContent {
            MaterialTheme { MessageTimeline(entries) }
        }

        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").performClick()
        compose.onNodeWithText("[adb_shell]", substring = true).assertIsDisplayed()
        compose.onNodeWithText("已回到桌面", substring = true).assertIsDisplayed()
        compose.onNodeWithText("此消息没有可显示的文本", substring = true).assertDoesNotExist()
    }

    @Test
    fun interruptedThoughtRendersCardWithExplicitInterruptedStatus() {
        val entries = listOf(
            user("分析一下"),
            assistant("<think>还没分析完就中断了", key = "msg_interrupted", timestamp = 2L),
        )

        compose.setContent {
            MaterialTheme { MessageTimeline(entries) }
        }

        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("思考已中断", substring = true).assertIsDisplayed()
        compose.onNodeWithText("还没分析完就中断了", substring = true).assertDoesNotExist()

        compose.onNodeWithText("思考已中断", substring = true).performClick()
        compose.onNodeWithText("还没分析完就中断了", substring = true).assertIsDisplayed()
    }

    @Test
    fun userExpansionSurvivesStreamingIncrementsOfTheFinalAnswer() {
        var streamingText by mutableStateOf("<think>先检查</think>最终答案第一段")
        val entry = assistant("", key = "msg_stream_fold", timestamp = 2L, isStreaming = true)
        compose.setContent {
            val current = entry.copy(text = streamingText)
            MaterialTheme { MessageTimeline(listOf(user("继续"), current)) }
        }

        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("已思考", substring = true).performClick()
        compose.onNodeWithText("先检查", substring = true).assertIsDisplayed()

        compose.runOnIdle { streamingText = "$streamingText，第二段" }

        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("先检查", substring = true).assertIsDisplayed()
        compose.onNodeWithText("第二段", substring = true).assertIsDisplayed()
    }

    private fun user(text: String) = TimelineEntry(
        key = "user_$text",
        sender = "user",
        text = text,
        isUser = true,
        timestamp = 1L,
        pendingAcceptance = false,
        batchGroupId = null,
    )

    private fun assistant(
        text: String,
        key: String,
        timestamp: Long,
        isStreaming: Boolean = false,
    ) = TimelineEntry(
        key = key,
        sender = "assistant",
        text = text,
        isUser = false,
        timestamp = timestamp,
        pendingAcceptance = false,
        batchGroupId = null,
        isStreaming = isStreaming,
    )
}
