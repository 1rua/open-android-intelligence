package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OrderedTimelineRenderingTest : UnifiedExecutionTimelineOrderFixture() {
    @Test
    fun `单条消息含前置叙述与交错timelineSteps时MessageTimeline与AssistantMessageContent均严格按序渲染`() {
        val toolA = NativeExecutionStep("ta", "e1", "list_files", "{}", "ok-a", NativeExecutionStatus.COMPLETED)
        val toolB = NativeExecutionStep("tb", "e2", "run_tests", "{}", "ok-b", NativeExecutionStatus.COMPLETED)
        val prefix = "先说明背景。\n"
        val entry = TimelineEntry(
            key = "single-acp-turn",
            sender = "assistant",
            text = "${prefix}最终验收通过。",
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = "g-single",
            executionGenerationState = GenerationState.COMPLETED,
            executionSteps = listOf(toolA, toolB),
            reasoning = listOf(
                MessageReasoning("r1", "思考一", prefix.length, true),
                MessageReasoning("r2", "思考二", prefix.length, true),
            ),
            timelineSteps = listOf(
                ExecutionTimelineStep.ThinkingStep("r1", "思考一", prefix.length, true, 0),
                ExecutionTimelineStep.ToolCallStep(toolA, prefix.length, 1),
                ExecutionTimelineStep.ThinkingStep("r2", "思考二", prefix.length, true, 2),
                ExecutionTimelineStep.ToolCallStep(toolB, prefix.length, 3),
            ),
        )

        compose.setContent {
            MaterialTheme {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
                }
            }
        }

        assertPrefixedOrder()
    }

    private fun assertPrefixedOrder() {
        compose.onNodeWithText("2 次工具调用").assertIsDisplayed().performClick()
        val narrativeTop = compose.onNodeWithText("先说明背景。").fetchSemanticsNode().positionInRoot.y
        val thoughts = compose.onAllNodesWithText("已思考", substring = true).fetchSemanticsNodes()
        assertEquals(2, thoughts.size)
        val thought1Top = thoughts[0].positionInRoot.y
        val toolATop = compose.onNodeWithText("[list_files]").fetchSemanticsNode().positionInRoot.y
        val thought2Top = thoughts[1].positionInRoot.y
        val toolBTop = compose.onNodeWithText("[run_tests]").fetchSemanticsNode().positionInRoot.y
        val finalTop = compose.onNodeWithText("最终验收通过。").fetchSemanticsNode().positionInRoot.y

        assertTrue(narrativeTop < thought1Top, "前置叙述 < 思考1 ($narrativeTop vs $thought1Top)")
        assertTrue(thought1Top < toolATop, "思考1 < 工具A ($thought1Top vs $toolATop)")
        assertTrue(toolATop < thought2Top, "工具A < 思考2 ($toolATop vs $thought2Top)")
        assertTrue(thought2Top < toolBTop, "思考2 < 工具B ($thought2Top vs $toolBTop)")
        assertTrue(toolBTop < finalTop, "工具B < 最终回答 ($toolBTop vs $finalTop)")
    }

    @Test
    fun `单条消息直接通过AssistantMessageContent渲染交错步骤不发生同类归堆`() {
        val toolA = NativeExecutionStep("ta", "e1", "fetch_logs", "{}", "logs", NativeExecutionStatus.COMPLETED)
        val toolB = NativeExecutionStep("tb", "e2", "verify_fix", "{}", "verified", NativeExecutionStatus.COMPLETED)
        val prefix = "准备开始排查。\n"
        val entry = TimelineEntry(
            key = "direct-content-turn",
            sender = "assistant",
            text = "${prefix}排查结束。",
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = "g-direct",
            executionGenerationState = GenerationState.COMPLETED,
            executionSteps = listOf(toolA, toolB),
            reasoning = listOf(
                MessageReasoning("r1", "先看日志", prefix.length, true),
                MessageReasoning("r2", "再验证修复", prefix.length, true),
            ),
            timelineSteps = listOf(
                ExecutionTimelineStep.ThinkingStep("r1", "先看日志", prefix.length, true, 0),
                ExecutionTimelineStep.ToolCallStep(toolA, prefix.length, 1),
                ExecutionTimelineStep.ThinkingStep("r2", "再验证修复", prefix.length, true, 2),
                ExecutionTimelineStep.ToolCallStep(toolB, prefix.length, 3),
            ),
        )

        compose.setContent {
            MaterialTheme {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    AssistantMessageContent(entry = entry)
                }
            }
        }

        compose.onNodeWithText("2 次工具调用").assertIsDisplayed().performClick()
        val prefixTop = compose.onNodeWithText("准备开始排查。").fetchSemanticsNode().positionInRoot.y
        val thoughts = compose.onAllNodesWithText("已思考", substring = true).fetchSemanticsNodes()
        assertEquals(2, thoughts.size)
        val t1Top = thoughts[0].positionInRoot.y
        val toolATop = compose.onNodeWithText("[fetch_logs]").fetchSemanticsNode().positionInRoot.y
        val t2Top = thoughts[1].positionInRoot.y
        val toolBTop = compose.onNodeWithText("[verify_fix]").fetchSemanticsNode().positionInRoot.y
        val endTop = compose.onNodeWithText("排查结束。").fetchSemanticsNode().positionInRoot.y

        assertTrue(prefixTop < t1Top && t1Top < toolATop && toolATop < t2Top && t2Top < toolBTop && toolBTop < endTop)
    }

    @Test
    fun `单条消息纯工具带前置叙述偏移时保留前置叙述在工具上方`() {
        val tool = NativeExecutionStep("t-read", "e1", "read_file", "{}", "ok", NativeExecutionStatus.COMPLETED)
        val prefix = "我先读取配置文件。\n"
        val entry = TimelineEntry(
            key = "narrative-before-tool",
            sender = "assistant",
            text = "${prefix}读取结果正常。",
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = "g-tool-offset",
            executionGenerationState = GenerationState.COMPLETED,
            executionSteps = listOf(tool),
            timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(tool, prefix.length, 0)),
        )

        compose.setContent {
            MaterialTheme {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
                }
            }
        }

        compose.onNodeWithText("1 次工具调用").assertIsDisplayed().performClick()
        compose.onAllNodesWithText("[read_file]").assertCountEquals(1)
        val prefixTop = compose.onNodeWithText("我先读取配置文件。").fetchSemanticsNode().positionInRoot.y
        val toolTop = compose.onNodeWithText("[read_file]").fetchSemanticsNode().positionInRoot.y
        val suffixTop = compose.onNodeWithText("读取结果正常。").fetchSemanticsNode().positionInRoot.y
        assertTrue(prefixTop < toolTop && toolTop < suffixTop)
    }

    @Test
    fun `流式思考与工具交替推进保持流式思考呈现与最终有序布局`() {
        val toolRunning = NativeExecutionStep("s-live", "e1", "shell_exec", "{}", null, NativeExecutionStatus.RUNNING, revision = 1L)
        val toolDone = toolRunning.copy(output = "done", status = NativeExecutionStatus.COMPLETED, revision = 2L)

        var entries by mutableStateOf(initialThought())
        var generation by mutableStateOf(GenerationState.RUNNING)

        compose.setContent {
            MaterialTheme {
                val registry = rememberStreamingPresentations(entries = entries, owner = "live-test", generation = generation)
                CompositionLocalProvider(LocalStreamingPresentationRegistry provides registry) {
                    Box(Modifier.verticalScroll(rememberScrollState())) {
                        MessageTimeline(entries = entries, generation = generation)
                    }
                }
            }
        }

        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("正在思考", substring = true).assertIsDisplayed()

        // 推进到：思考1闭合 -> 工具A完成 -> 思考2流式 -> 最终回答
        entries = listOf(
            entries.single().copy(
                text = "最终答复已完成。",
                isStreaming = false,
                executionGenerationState = GenerationState.COMPLETED,
                executionSteps = listOf(toolDone),
                presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 4L),
                timelineSteps = listOf(
                    ExecutionTimelineStep.ThinkingStep("r1", "正在分析需求", 0, complete = true, orderIndex = 0),
                    ExecutionTimelineStep.ToolCallStep(toolDone, 0, orderIndex = 1),
                    ExecutionTimelineStep.ThinkingStep("r2", "汇总工具输出", 0, complete = true, orderIndex = 2),
                ),
            ),
        )
        generation = GenerationState.COMPLETED
        compose.waitForIdle()

        compose.onNodeWithText("1 次工具调用").assertIsDisplayed()
        val thoughts = compose.onAllNodesWithText("已思考", substring = true).fetchSemanticsNodes()
        assertEquals(2, thoughts.size)
        val t1Top = thoughts[0].positionInRoot.y
        val toolTop = compose.onNodeWithText("[shell_exec]").fetchSemanticsNode().positionInRoot.y
        val t2Top = thoughts[1].positionInRoot.y
        val finalTop = compose.onNodeWithText("最终答复已完成。").fetchSemanticsNode().positionInRoot.y
        assertTrue(t1Top < toolTop && toolTop < t2Top && t2Top < finalTop)
    }

    private fun initialThought() = listOf(
        TimelineEntry(
            key = "live-turn",
            sender = "assistant",
            text = "",
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = true,
            generationId = "g-live",
            executionGenerationState = GenerationState.RUNNING,
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 1L),
            timelineSteps = listOf(
                ExecutionTimelineStep.ThinkingStep("r1", "正在分析需求", 0, complete = false, orderIndex = 0),
            ),
        ),
    )

    @Test
    fun `旧XML思考与工具标记交错按原序渲染且卡片展开与稳定stepKey互不干扰`() {
        val text = """
            <think>第一段旧标记思考</think>
            <tool_call name="xml_tool_a">
              <command>cmd_a</command>
              <result status="success">res_a</result>
            </tool_call>
            <think>第二段旧标记思考</think>
            <tool_call name="xml_tool_b">
              <command>cmd_b</command>
              <result status="success">res_b</result>
            </tool_call>
            旧格式最终答案。
        """.trimIndent()
        val entry = TimelineEntry(
            key = "legacy-xml-turn",
            sender = "assistant",
            text = text,
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = "g-xml",
        )

        compose.setContent {
            MaterialTheme {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    MessageTimeline(entries = listOf(entry), generation = GenerationState.COMPLETED)
                }
            }
        }

        compose.onNodeWithText("2 次工具调用").assertIsDisplayed().performClick()
        val thoughts = compose.onAllNodesWithText("已思考", substring = true).fetchSemanticsNodes()
        assertEquals(2, thoughts.size)
        val t1Top = thoughts[0].positionInRoot.y
        val toolATop = compose.onNodeWithText("[xml_tool_a]").fetchSemanticsNode().positionInRoot.y
        val t2Top = thoughts[1].positionInRoot.y
        val toolBTop = compose.onNodeWithText("[xml_tool_b]").fetchSemanticsNode().positionInRoot.y
        val finalTop = compose.onNodeWithText("旧格式最终答案。").fetchSemanticsNode().positionInRoot.y
        assertTrue(t1Top < toolATop && toolATop < t2Top && t2Top < toolBTop && toolBTop < finalTop)

        // 点击展开第一张思考卡，第二张思考卡保持折叠互不干扰
        compose.onAllNodesWithText("已思考", substring = true)[0].performClick()
        compose.onNodeWithText("第一段旧标记思考").assertIsDisplayed()

        assertStableThoughtKey()
    }

    private fun assertStableThoughtKey() {
        // 验证原生 ThinkingStep 的 stepKey 基于 stepId 保持稳定（前置块增加不导致 key 漂移）
        val toolBefore = NativeExecutionStep("s-pre", "ev-pre", "read_file", "{}", "ok", NativeExecutionStatus.COMPLETED)
        val withoutPrefix = TimelineEntry(
            key = "stable-key-entry",
            sender = "assistant",
            text = "",
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = "g-key",
            timelineSteps = listOf(ExecutionTimelineStep.ThinkingStep("r-stable", "稳定思考", 0, true, 0)),
        )
        val withPrefixTool = withoutPrefix.copy(
            executionSteps = listOf(toolBefore),
            timelineSteps = listOf(
                ExecutionTimelineStep.ToolCallStep(toolBefore, 0, 0),
                ExecutionTimelineStep.ThinkingStep("r-stable", "稳定思考", 0, true, 1),
            ),
        )
        val model = TimelineDisplayModel()
        val keyBefore = (model.build(listOf(withoutPrefix), GenerationState.COMPLETED).single() as TimelineDisplayItem.Execution)
            .run.steps.filterIsInstance<ExecutionStep.Thought>().single().stepKey
        val keyAfter = (model.build(listOf(withPrefixTool), GenerationState.COMPLETED).single() as TimelineDisplayItem.Execution)
            .run.steps.filterIsInstance<ExecutionStep.Thought>().single().stepKey
        assertEquals(keyBefore, keyAfter, "前置块变化不得导致原生思考卡 stepKey 漂移")
        val clock = longArrayOf(1_000L)
        val timing = ExecutionTimingStore { clock[0] }
        timing.observe(keyBefore, running = true)
        clock[0] = 2_500L
        timing.observe(keyAfter, running = false)
        assertEquals(1_500L, timing.durationOf(keyAfter))
    }

    @Test
    fun `单条消息先创建后追加同回合工具且在同条消息完成最终回答时工具不跳到回答下方`() {
        val tool = NativeExecutionStep("t-after", "ev-after", "verify_build", "{}", "build ok", NativeExecutionStatus.COMPLETED, orderSequence = 2L)
        val msgCompleted = TimelineEntry(
            key = "msg-early",
            sender = "assistant",
            text = "构建校验已全部通过。",
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = false,
            generationId = "g-early",
            executionGenerationState = GenerationState.COMPLETED,
            reasoning = listOf(MessageReasoning("r1", "先构思校验方案", 0, true)),
            timelineSteps = listOf(ExecutionTimelineStep.ThinkingStep("r1", "先构思校验方案", 0, true, 0)),
            orderSequence = 1L,
        )
        val trailingToolFact = TimelineEntry(
            key = "execution-fact:g-early:t-after",
            sender = "system",
            text = "",
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = false,
            generationId = "g-early",
            executionFact = true,
            executionGenerationState = GenerationState.COMPLETED,
            executionSteps = listOf(tool),
            timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(tool, 0, 0)),
            orderSequence = 2L,
        )

        assertUnlabelledToolOrder(msgCompleted, trailingToolFact)
        val final = msgCompleted.copy(replyPhase = ReplyPhase.FINAL)
        val items = TimelineDisplayModel().build(listOf(final, trailingToolFact), GenerationState.COMPLETED)
        assertEquals(1, items.size, "同回合后置工具事实必须归并入同一执行段而非拆到最终回答下方")
        val run = (items.single() as TimelineDisplayItem.Execution).run
        assertTrue(run.hasFinalAnswer)
        assertEquals(
            listOf("thought", "verify_build"),
            run.steps.map {
                when (it) {
                    is ExecutionStep.Thought -> "thought"
                    is ExecutionStep.ToolCall -> it.block.toolName
                    else -> "other"
                }
            },
        )
    }

    private fun assertUnlabelledToolOrder(msgCompleted: TimelineEntry, trailingToolFact: TimelineEntry) {
        // 先发的消息只有明确成为终答时才允许把随后到达的无来源工具归入前面的过程。
        val rows = TimelineRowPresentation().separateAnswers(
            TimelineDisplayModel().build(listOf(msgCompleted, trailingToolFact), GenerationState.COMPLETED),
        )
        assertEquals(3, rows.size)
        assertTrue((rows[1] as TimelineDisplayItem.Single).isProcessReply)
        assertEquals(1, (rows[2] as TimelineDisplayItem.Execution).run.toolCallCount)
    }

    @Test
    fun `buildOrderedEntryBlocks补齐extraNative工具与遗漏reasoning时继承最大bodyOffset不插队到前置叙述上方`() {
        val prefix = "前置过渡说明。\n"
        val extraTool = NativeExecutionStep("t-extra", "ev-e", "extra_tool", "{}", "ok", NativeExecutionStatus.COMPLETED)
        val entry = TimelineEntry(
            key = "extra-offset-entry",
            sender = "assistant",
            text = "${prefix}最终总结。",
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = "g-extra",
            executionSteps = listOf(extraTool),
            reasoning = listOf(MessageReasoning("r1", "前置思考", prefix.length, true)),
        )

        val blocks = buildOrderedEntryBlocks(entry = entry)
        assertEquals(4, blocks.size)
        assertTrue(blocks[0] is OrderedTimelineBlock.Other, "第 0 块必须是前置过渡说明")
        assertTrue(blocks[1] is OrderedTimelineBlock.Thought, "第 1 块必须是思考卡")
        assertTrue(blocks[2] is OrderedTimelineBlock.ToolCall, "第 2 块必须是补齐的工具卡")
        assertTrue(blocks[3] is OrderedTimelineBlock.Other, "第 3 块必须是最终总结")
    }
}
