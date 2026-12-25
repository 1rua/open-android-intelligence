package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 验证 R3 / F3：真实时间线宿主下的异构步骤时序排列与消除大段空白空行。
 * 所有 UI 用例均通过真实宿主 [MessageTimeline]（经过 [TimelineDisplayModel] -> [TimelineDisplayRow]
 * -> [ExecutionTurnRow] -> [AssistantExecutionTurnBody]）驱动，绝不绕过宿主直调子组件；
 * 检查展开过程卡后各步骤的纵坐标按发生顺序递增，并保留最终回答的位置。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HeterogeneousStepTimelineTest : HeterogeneousStepTimelineFixture() {
    @Test
    @Config(qualifiers = "+h1100dp")
    fun t1_F3_01_Step_Sequence_Order() {
        // 验证异构时序：通过真实 MessageTimeline 渲染 思考 -> 工具1 -> 中间叙述 -> 工具2 -> 最终回答，
        // 展开段内过程卡，验证屏幕纵坐标严格按真实发生顺序递增。
        val text = """
            <tool_call name="check_wifi">
              <command>get_wifi_status</command>
              <result status="success">Connected</result>
            </tool_call>
            中间过渡叙述
            <tool_call name="ping_host">
              <command>ping -c 1 8.8.8.8</command>
              <result status="success">1 packets transmitted, 1 received</result>
            </tool_call>
            网络正常可用。
        """.trimIndent()

        val reasoningList = listOf(
            MessageReasoning("r1", "先思考第一步：检查无线网连接", 0, true),
        )
        val entry = assistantEntry(text = text, reasoning = reasoningList)

        val blocks = structuredTimelineBlocks(entry)
        assertTrue(blocks.isNotEmpty())
        assertTrue(blocks[0] is TimelineBlock.ThoughtBlock)
        assertEquals("先思考第一步：检查无线网连接", (blocks[0] as TimelineBlock.ThoughtBlock).thought)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        assertToolOrdering()
    }

    private fun assertToolOrdering() {
        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()

        // 叙述保留为气泡，两侧的工具独立折叠。
        val cards = compose.onAllNodesWithText("1 次工具调用").assertCountEquals(2)
        val summaryTop = cards[0].assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val finalTopCollapsed = compose.onNodeWithText("网络正常可用。").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(summaryTop < finalTopCollapsed, "折叠大卡必须在最终回答之上")
        compose.onNodeWithText("[check_wifi]").assertDoesNotExist()

        // 点击展开后内部异构步骤按真实发生顺序单调递增
        compose.onNodeWithText("中间过渡叙述").assertIsDisplayed()
        cards[0].performClick()
        cards[1].performClick()
        val thoughtTop = compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val tool1Top = compose.onNodeWithText("[check_wifi]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val narrativeTop = compose.onNodeWithText("中间过渡叙述").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val tool2Top = compose.onNodeWithText("[ping_host]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val finalTop = compose.onNodeWithText("网络正常可用。").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top

        assertTrue(thoughtTop < tool1Top, "思考卡必须在工具1之上: $thoughtTop < $tool1Top")
        assertTrue(tool1Top < narrativeTop, "工具1必须在中间叙述之上: $tool1Top < $narrativeTop")
        assertTrue(narrativeTop < tool2Top, "中间叙述必须在工具2之上: $narrativeTop < $tool2Top")
        assertTrue(tool2Top < finalTop, "工具2必须在最终回答之上: $tool2Top < $finalTop")
    }

    @Test
    fun t1_F3_02_No_Global_Collapse_Panel() {
        // 通过真实 MessageTimeline 宿主验证回合结束折叠为「2 次工具调用」且不出现旧版“执行过程/已执行”文案
        val toolXml = """
            <tool_call name="tool_a">
              <command>cmd_a</command>
              <result status="success">ok_a</result>
            </tool_call>
            <tool_call name="tool_b">
              <command>cmd_b</command>
              <result status="success">ok_b</result>
            </tool_call>
            操作已全部完成。
        """.trimIndent()
        val entry = assistantEntry(text = toolXml)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("2 次工具调用").assertIsDisplayed().performClick()
        val toolATop = compose.onNodeWithText("[tool_a]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val toolBTop = compose.onNodeWithText("[tool_b]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val finalTop = compose.onNodeWithText("操作已全部完成。").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(toolATop < toolBTop, "tool_a 必须在 tool_b 之上")
        assertTrue(toolBTop < finalTop, "tool_b 必须在最终回答之上")
    }

    @Test
    fun t1_F3_03_Blank_Paragraph_Filtered() {
        // 验证思考卡与工具卡之间的空白换行符被严格过滤，不生成空白 Paragraph 节点
        val textWithBlankLines = "\n\n\n<tool_call name=\"query_data\"><command>select</command></tool_call>\n\n\n"
        val reasoning = listOf(MessageReasoning("r1", "思考内容", 0, true))
        val entry = assistantEntry(text = textWithBlankLines, reasoning = reasoning)

        val blocks = structuredTimelineBlocks(entry)

        val emptyParagraphs = blocks.filterIsInstance<TimelineBlock.Paragraph>().filter { it.text.isBlank() }
        assertEquals(0, emptyParagraphs.size, "所有纯空白段落节点必须被彻底过滤")

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").performClick()
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("[query_data]").assertIsDisplayed()
    }

    @Test
    fun t1_F3_04_Step_Key_Unique() {
        // 通过真实 MessageTimeline 验证各步骤具备独立 Key，展开/收起状态互不干扰
        val toolXml = """
            <tool_call name="step_one">
              <command>cmd1</command>
              <result status="success">res1</result>
            </tool_call>
            <tool_call name="step_two">
              <command>cmd2</command>
              <result status="success">res2</result>
            </tool_call>
        """.trimIndent()
        val entry = assistantEntry(key = "turn_keys", text = toolXml)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("2 次工具调用").performClick()
        val card1 = compose.onNodeWithText("res1")
        val card2 = compose.onNodeWithText("res2")
        card1.assertIsDisplayed()
        card2.assertIsDisplayed()

        card1.performClick()
        compose.onNodeWithText("cmd1").assertIsDisplayed()
        compose.onNodeWithText("cmd2").assertDoesNotExist()
    }

    @Test
    fun t1_F3_05_Final_Answer_Separation() {
        // 验证最终回答正文在所有执行步骤下方独立展示，不被折叠隐藏
        val text = """
            <tool_call name="fetch_status">
              <command>status</command>
              <result status="success">running</result>
            </tool_call>
            这是最终的完整分析报告结论。
        """.trimIndent()
        val entry = assistantEntry(text = text)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        val summaryTop = compose.onNodeWithText("1 次工具调用").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val finalTopBefore = compose.onNodeWithText("这是最终的完整分析报告结论。").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(summaryTop < finalTopBefore, "过程折叠大卡必须在最终回答上方")

        compose.onNodeWithText("1 次工具调用").performClick()
        val toolTop = compose.onNodeWithText("[fetch_status]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val finalTop = compose.onNodeWithText("这是最终的完整分析报告结论。").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(toolTop < finalTop, "工具步骤必须在最终回答上方")
    }

    @Test
    fun t1_F3_06_Mixed_NativeSteps_And_Reasoning_Same_Entry_Via_Host() {
        // 验证单条 TimelineEntry 同时携带原生 executionSteps 与 reasoning（且正文为空）时，
        // 经真实 MessageTimeline 渲染绝不丢弃 reasoning，且思考在工具之上按序呈现。
        val entry = assistantEntry(
            key = "mixed_entry",
            text = "",
            reasoning = listOf(MessageReasoning("r1", "混合思考", 0, true)),
            generationId = "g1",
            executionSteps = listOf(
                NativeExecutionStep(
                    stepId = "step_grep",
                    eventId = "ev_1",
                    toolName = "grep_code",
                    arguments = "{\"pattern\":\"MessageTimeline\"}",
                    output = "Found 3 matches",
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
        compose.onNodeWithText("此消息没有可显示的文本").assertDoesNotExist()

        compose.onNodeWithText("1 次工具调用").performClick()
        val thoughtTop = compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val toolTop = compose.onNodeWithText("[grep_code]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(thoughtTop < toolTop, "混合条目中的思考必须在原生工具之前: $thoughtTop < $toolTop")

        compose.onNodeWithText("已思考", substring = true).performClick()
        compose.onNodeWithText("混合思考", substring = true).assertIsDisplayed()
    }

    @Test
    fun t1_F3_07_Multi_Entry_Interleaved_Turn_Via_Host() {
        // 验证多条相邻同 generationId 条目穿插时序：[思考1 -> 原生工具1 -> 思考2 -> 原生工具2 -> 最终正文]
        val entries = interleavedEntries()

        compose.setContent {
            MaterialTheme {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    MessageTimeline(entries = entries, generation = GenerationState.COMPLETED)
                }
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("2 次工具调用").assertIsDisplayed().performClick()

        val thoughtNodes = compose.onAllNodesWithText("已思考", substring = true).fetchSemanticsNodes()
        assertEquals(2, thoughtNodes.size, "两条独立思考步必须各自渲染")
        val thought1Top = thoughtNodes[0].positionInRoot.y
        val tool1Top = compose.onNodeWithText("[read_file]").fetchSemanticsNode().positionInRoot.y
        val thought2Top = thoughtNodes[1].positionInRoot.y
        val tool2Top = compose.onNodeWithText("[bash]").fetchSemanticsNode().positionInRoot.y
        val finalTop = compose.onNodeWithText("最终整合结论。").fetchSemanticsNode().positionInRoot.y

        assertTrue(thought1Top < tool1Top, "思考1 < 工具1 ($thought1Top vs $tool1Top)")
        assertTrue(tool1Top < thought2Top, "工具1 < 思考2 ($tool1Top vs $thought2Top)")
        assertTrue(thought2Top < tool2Top, "思考2 < 工具2 ($thought2Top vs $tool2Top)")
        assertTrue(tool2Top < finalTop, "工具2 < 最终正文 ($tool2Top vs $finalTop)")
    }

    private fun interleavedEntries(): List<TimelineEntry> {
        return listOf(
            assistantEntry(
                key = "e_t1",
                text = "",
                reasoning = listOf(MessageReasoning("r1", "思考阶段一", 0, true)),
                generationId = "g_interleaved",
                timestamp = 100L,
            ),
            assistantEntry(
                key = "e_tool1",
                text = "",
                generationId = "g_interleaved",
                executionFact = true,
                executionGenerationState = GenerationState.COMPLETED,
                executionSteps = listOf(
                    NativeExecutionStep("s1", "ev1", "read_file", "{\"path\":\"a.kt\"}", "ok1", NativeExecutionStatus.COMPLETED),
                ),
                timestamp = 200L,
            ),
            assistantEntry(
                key = "e_t2",
                text = "",
                reasoning = listOf(MessageReasoning("r2", "思考阶段二", 0, true)),
                generationId = "g_interleaved",
                timestamp = 300L,
            ),
            assistantEntry(
                key = "e_tool2",
                text = "",
                generationId = "g_interleaved",
                executionFact = true,
                executionGenerationState = GenerationState.COMPLETED,
                executionSteps = listOf(
                    NativeExecutionStep("s2", "ev2", "bash", "ls", "ok2", NativeExecutionStatus.COMPLETED),
                ),
                timestamp = 400L,
            ),
            assistantEntry(
                key = "e_final",
                text = "最终整合结论。",
                generationId = "g_interleaved",
                timestamp = 500L,
            ),
        )
    }
}

abstract class HeterogeneousStepTimelineFixture {
    @get:Rule
    val compose = createComposeRule()

    internal fun assistantEntry(
        key: String = "msg_turn",
        text: String = "",
        streaming: Boolean = false,
        reasoning: List<MessageReasoning> = emptyList(),
        generationId: String? = "gen_turn",
        executionSteps: List<NativeExecutionStep> = emptyList(),
        executionFact: Boolean = false,
        executionGenerationState: GenerationState? = null,
        timestamp: Long = 1000L,
    ) = TimelineEntry(
        key = key,
        sender = if (executionFact) "system" else "assistant",
        text = text,
        isUser = false,
        timestamp = timestamp,
        pendingAcceptance = false,
        batchGroupId = null,
        isStreaming = streaming,
        generationId = generationId,
        executionSteps = executionSteps,
        executionFact = executionFact,
        executionGenerationState = executionGenerationState,
        reasoning = reasoning,
    )
}
