package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NativeToolTimelineTest : HeterogeneousStepTimelineFixture() {
    @Test
    fun t2_F3_01_Multiple_Consecutive_Newlines() {
        // 边界测试：思考与工具之间存在多重连续换行（\n\n\n\n\n\n），界面不产生空白间距空行
        val text = "\n\n\n\n\n\n<tool_call name=\"clean_tool\"><command>clean</command></tool_call>\n\n\n\n\n\n"
        val reasoning = listOf(MessageReasoning("r1", "思考步骤", 0, true))
        val entry = assistantEntry(text = text, reasoning = reasoning)

        val blocks = structuredTimelineBlocks(entry)
        val blankParagraphs = blocks.filterIsInstance<TimelineBlock.Paragraph>().filter { it.text.isBlank() }
        assertTrue(blankParagraphs.isEmpty(), "多重连续换行产生的空白段落必须全量过滤")

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
            }
        }
        compose.onNodeWithText("1 次工具调用").performClick()
        compose.onNodeWithText("[clean_tool]").assertIsDisplayed()
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
    }

    @Test
    fun t2_F3_02_Only_Thoughts_No_Tools() {
        // 边界测试：只有思考步骤没有工具调用
        val text = "最终回答内容"
        val reasoning = listOf(
            MessageReasoning("r1", "思考第一阶段", 0, true),
            MessageReasoning("r2", "思考第二阶段", 0, true),
        )
        val entry = assistantEntry(text = text, reasoning = reasoning)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("0 次工具调用").assertDoesNotExist()
        compose.onNodeWithText("最终回答内容").assertIsDisplayed()
        compose.onNodeWithText("思考过程").performClick()
        compose.onAllNodesWithText("已思考", substring = true).assertCountEquals(2)
    }

    @Test
    fun t2_F3_03_Only_Tools_No_Thoughts() {
        // 边界测试：只有工具调用没有思考步骤
        val text = """
            <tool_call name="device_info">
              <command>getprop ro.build.version.release</command>
              <result status="success">15</result>
            </tool_call>
            设备系统版本为 Android 15。
        """.trimIndent()
        val entry = assistantEntry(text = text, reasoning = emptyList())

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").assertIsDisplayed().performClick()
        compose.onNodeWithText("[device_info]").assertIsDisplayed()
        compose.onNodeWithText("设备系统版本为 Android 15。").assertIsDisplayed()
    }

    @Test
    fun t2_F3_04_Zero_Duration_Instant_Steps() {
        // 边界测试：零耗时瞬间完成的步骤正常渲染不崩溃
        val text = """
            <tool_call name="instant_tool">
              <command>noop</command>
              <result status="success">done</result>
            </tool_call>
        """.trimIndent()
        val entry = assistantEntry(text = text)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").performClick()
        compose.onNodeWithText("[instant_tool]").assertIsDisplayed()
        compose.onNodeWithText("done").assertIsDisplayed()
    }

    @Test
    fun t2_F3_05_Long_Tool_Output_Interleaved() {
        // 边界测试：极长工具输出与大段文本交替穿插
        val hugeResult = "Output line: " + "X".repeat(5000)
        val text = """
            <tool_call name="heavy_tool">
              <command>heavy_run</command>
              <result status="success">$hugeResult</result>
            </tool_call>
            中间长分析段落：${"Y".repeat(2000)}
            <tool_call name="finish_tool">
              <command>finish</command>
              <result status="success">ok</result>
            </tool_call>
            全部执行完毕。
        """.trimIndent()
        val entry = assistantEntry(text = text)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED,
                    modifier = Modifier.verticalScroll(rememberScrollState()))
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        val cards = compose.onAllNodesWithText("1 次工具调用").assertCountEquals(2)
        compose.onNodeWithText("中间长分析段落", substring = true).assertIsDisplayed()
        cards[0].performClick()
        compose.onNodeWithText("[heavy_tool]").assertIsDisplayed()
        cards[1].performScrollTo().performClick()
        compose.onNodeWithText("[finish_tool]").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("全部执行完毕。").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun t2_F3_06_Single_Entry_NativeSteps_And_PlainText_No_Duplication() {
        // 回归测试：单条 TimelineEntry 同时携带原生 executionSteps 与纯正文回复（无 reasoning 且无 XML 标记）时，
        // 经真实宿主 MessageTimeline 渲染后，折叠为「1 次工具调用」大卡，展开后工具卡片严格只渲染 1 次且位于正文上方。
        val entry = assistantEntry(
            key = "single_native_and_plain_text",
            text = "我已经查看了目录内容，一切正常。",
            reasoning = emptyList(),
            generationId = "gen_single_native",
            executionSteps = listOf(
                NativeExecutionStep(
                    stepId = "step_bash_1",
                    eventId = "ev_bash_1",
                    toolName = "bash",
                    arguments = "ls -la",
                    output = "total 16",
                    status = NativeExecutionStatus.COMPLETED,
                ),
            ),
            executionGenerationState = GenerationState.COMPLETED,
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").assertIsDisplayed().performClick()
        compose.onAllNodesWithText("[bash]").assertCountEquals(1)

        val toolTop = compose.onNodeWithText("[bash]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val finalTop = compose.onNodeWithText("我已经查看了目录内容，一切正常。").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(toolTop < finalTop, "原生工具卡片必须在最终正文上方: $toolTop < $finalTop")
    }

    @Test
    fun t2_F3_07_Repeated_NativeSteps_Across_Entries_No_Duplication() {
        // 回归测试：多条同 generationId 条目跨条目重复携带 step1，且末条带有新增 step2 与纯正文回复时，
        // 经真实宿主 MessageTimeline 渲染后折叠为「2 次工具调用」，展开后每个工具卡片严格只出现 1 次。
        val entries = repeatedTools()

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = entries, generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("2 次工具调用").assertIsDisplayed().performClick()
        compose.onAllNodesWithText("[read_file]").assertCountEquals(1)
        compose.onAllNodesWithText("[grep_code]").assertCountEquals(1)
        val readTop = compose.onNodeWithText("[read_file]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val grepTop = compose.onNodeWithText("[grep_code]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val finalTop = compose.onNodeWithText("已完成全部检查。").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(readTop < grepTop, "step1 必须在 step2 上方: $readTop < $grepTop")
        assertTrue(grepTop < finalTop, "step2 必须在最终正文上方: $grepTop < $finalTop")
    }

    private fun repeatedTools(): List<TimelineEntry> {
        val step1 = NativeExecutionStep(
            stepId = "step_read",
            eventId = "ev_1",
            toolName = "read_file",
            arguments = "{\"path\":\"Main.kt\"}",
            output = "fun main() {}",
            status = NativeExecutionStatus.COMPLETED,
        )
        val step2 = NativeExecutionStep(
            stepId = "step_grep",
            eventId = "ev_2",
            toolName = "grep_code",
            arguments = "{\"pattern\":\"main\"}",
            output = "Main.kt:1",
            status = NativeExecutionStatus.COMPLETED,
        )
        return listOf(
            assistantEntry(
                key = "e1_fact",
                text = "",
                generationId = "gen_multi_native",
                executionFact = true,
                executionSteps = listOf(step1),
                executionGenerationState = GenerationState.COMPLETED,
                timestamp = 100L,
            ),
            assistantEntry(
                key = "e2_final",
                text = "已完成全部检查。",
                generationId = "gen_multi_native",
                executionSteps = listOf(step1, step2),
                executionGenerationState = GenerationState.COMPLETED,
                timestamp = 200L,
            ),
        )
    }
}
