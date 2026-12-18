package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalOption
import com.openandroidintelligence.conversation.model.ApprovalRequest
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.TimelineEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 纯函数折叠矩阵：覆盖规格 §3.1 的全部分支、跨条聚合、缓存与异常兜底。
 * 不依赖 Compose，纯 JVM 即可运行。
 */
class ExecutionDisplayTest : ExecutionDisplayFixture() {
    @Test
    fun ordinaryAssistantMessagesWithoutExecutionBlocksStaySingle() {
        val items = TimelineDisplayModel().build(
            listOf(
                assistantEntry("a1", "第一条普通回答"),
                assistantEntry("a2", "第二条普通回答"),
            ),
        )

        assertEquals(2, items.size)
        assertEquals("a1", items[0].key)
        assertEquals("a2", items[1].key)
        assertTrue(items[0] is TimelineDisplayItem.Single)
        assertTrue(items[1] is TimelineDisplayItem.Single)
    }

    @Test
    fun completedOrdinaryAnswerIsNeverMovedIntoLaterExecutionSteps() {
        val items = TimelineDisplayModel().build(
            listOf(
                assistantEntry("previous", "上一轮已完成的正常长回答"),
                assistantEntry("tool", "<tool_call name=\"read_file\"><command>Reading config.yaml...</command>"),
                assistantEntry("latest", "本轮最终回答"),
            ),
        )

        assertEquals(2, items.size)
        assertEquals("previous", (items.first() as TimelineDisplayItem.Single).entry.key)
        val run = (items.last() as TimelineDisplayItem.Execution).run
        assertEquals("latest", run.finalEntry.key)
        assertFalse(run.steps.any { it.entryKey == "previous" })
    }

    @Test
    fun completedGenerationProtectsEarlierAnswerWithStaleStreamingFlags() {
        val items = TimelineDisplayModel().build(
            listOf(
                assistantEntry("previous", "上一轮完整回答", streaming = true),
                assistantEntry("tool", "<tool_call name=\"read_file\"><command>读取配置</command>", streaming = true),
                assistantEntry("latest", "本轮最终回答", streaming = true),
            ),
            generation = GenerationState.COMPLETED,
        )

        assertEquals(2, items.size)
        val previous = (items.first() as TimelineDisplayItem.Single).entry
        assertEquals("previous", previous.key)
        assertFalse(previous.isStreaming)
        val run = (items.last() as TimelineDisplayItem.Execution).run
        assertEquals("latest", run.finalEntry.key)
        assertFalse(run.steps.any { it.entryKey == "previous" })
        assertFalse(run.isStreaming)
    }

    @Test
    fun completedGenerationStopsUnclosedToolIndicatorsDespiteStaleStreamingFlags() {
        val run = executionRun(
            TimelineDisplayModel().build(
                listOf(assistantEntry("tool", "<tool_call name=\"read_file\"><command>Reading config.yaml...</command>", streaming = true)),
                generation = GenerationState.COMPLETED,
            ),
        )

        assertFalse(run.isStreaming)
        assertFalse(run.finalEntryIsStreaming)
        assertTrue(run.steps.filterIsInstance<ExecutionStep.ToolCall>().none { it.entryIsStreaming })
    }

    @Test
    fun streamingLegacyMarkupKeepsExecutionContainerBeforeAndAfterFinalAnswer() {
        val model = TimelineDisplayModel()
        val entry = assistantEntry("a1", "<think>正在分析设备状态", streaming = true)

        val initialItems = model.build(listOf(entry), GenerationState.RUNNING)
        val initialRun = executionRun(initialItems)
        assertTrue(initialRun.isStreaming)
        assertFalse(initialRun.hasFinalAnswer)
        assertTrue(initialRun.finalBlocks.isEmpty(), "执行中没有最终正文时不能伪造回答")

        val incrementalItems = model.build(
            listOf(entry.copy(text = "<think>正在分析设备状态与电池信息")),
            GenerationState.RUNNING,
        )
        val incrementalRun = executionRun(incrementalItems)
        assertTrue(incrementalRun.isStreaming)
        assertFalse(incrementalRun.hasFinalAnswer)
        assertEquals(initialRun.steps.single().stepKey, incrementalRun.steps.single().stepKey)
        assertEquals("正在分析设备状态与电池信息", (incrementalRun.steps.single() as ExecutionStep.Thought).block.thought)

        val completedItems = model.build(
            listOf(entry.copy(text = "<think>正在分析设备状态与电池信息</think>设备状态正常。", isStreaming = false)),
            GenerationState.COMPLETED,
        )
        val completedRun = executionRun(completedItems)
        assertFalse(completedRun.isStreaming)
        assertTrue(completedRun.hasFinalAnswer)
        assertEquals("设备状态正常。", (completedRun.finalBlocks.single() as TimelineBlock.Paragraph).text)
        val snapshots = listOf(initialItems.single(), incrementalItems.single(), completedItems.single())
        assertEquals(listOf("a1", "a1", "a1"), snapshots.map { it.key })
        assertEquals(listOf("execution", "execution", "execution"), snapshots.map { it.contentType })
    }

    @Test
    fun finalAnswerStartingWhileStreamingAggregatesRun() {
        val first = assistantEntry("a1", "<think>先检查设备</think>")
        val second = assistantEntry("a2", "最终回答：已完成。", streaming = true)

        val run = executionRun(TimelineDisplayModel().build(listOf(first, second)))

        assertEquals("a1", run.segmentKey)
        assertEquals("a2", run.finalEntry.key)
        assertTrue(run.hasFinalAnswer)
        assertTrue(run.isStreaming)
        assertFalse(run.interrupted)
        assertEquals(1, run.stepCount)
        assertEquals(0, run.failedStepCount)
        assertEquals(listOf("a1"), run.steps.map { it.entryKey })
        val finalParagraph = run.finalBlocks.single() as TimelineBlock.Paragraph
        assertEquals("最终回答：已完成。", finalParagraph.text)
    }

    @Test
    fun executionEndingWithoutFinalAnswerAggregatesWithEmptyAnswer() {
        val entry = assistantEntry(
            "a1",
            "<tool_call name=\"adb_shell\"><command>pm list packages</command><output>package:a</output></tool_call>",
        )

        val run = executionRun(TimelineDisplayModel().build(listOf(entry)))

        assertFalse(run.hasFinalAnswer)
        assertTrue(run.finalBlocks.isEmpty(), "没有最终正文时不能伪造回答块")
        assertEquals(1, run.stepCount)
        assertEquals("a1", run.finalEntry.key)
        assertFalse(run.isStreaming)
        assertFalse(run.interrupted)
    }

    @Test
    fun interruptedThoughtCountsAsFailureAndInterruption() {
        val entry = assistantEntry("a1", "<think>流式分析到一半就断了")

        val run = executionRun(TimelineDisplayModel().build(listOf(entry)))

        assertTrue(run.interrupted, "流已结束但思考未闭合应判定为中断")
        assertEquals(1, run.stepCount)
        assertEquals(1, run.failedStepCount)
        assertFalse(run.hasFinalAnswer)
    }

    @Test
    fun interruptedToolCallCountsAsFailureAndInterruption() {
        val entry = assistantEntry(
            "a1",
            "<tool_call name=\"adb_shell\"><command>sleep 999</command>",
        )

        val run = executionRun(TimelineDisplayModel().build(listOf(entry)))

        assertTrue(run.interrupted)
        assertEquals(1, run.stepCount)
        assertEquals(1, run.failedStepCount)
        val step = run.steps.single() as ExecutionStep.ToolCall
        assertTrue(step.block.isRunning)
    }

    @Test
    fun streamedToolCallStaysRunningWhileEntryStreaming() {
        val entry = assistantEntry(
            "a1",
            "<tool_call name=\"adb_shell\"><command>dumpsys battery</command>",
            streaming = true,
        )

        // 运行中的工具从开始就位于统一容器内，步骤自身仍保留真实运行状态。
        val run = executionRun(TimelineDisplayModel().build(listOf(entry)))
        assertTrue(run.isStreaming)
        assertFalse(run.hasFinalAnswer)
        val tool = run.steps.single() as ExecutionStep.ToolCall
        assertTrue(tool.block.isRunning)
        assertTrue(tool.entryIsStreaming)
        assertEquals("adb_shell", tool.block.toolName)
        assertEquals("dumpsys battery", tool.block.command)
    }

    @Test
    fun streamingPreambleCanBecomeProcessNarrativeAsTheSameTurnContinues() {
        val first = assistantEntry("a1", "先说明一下\n<think>展开分析</think>\n初步结论", streaming = true)
        val second = assistantEntry("a2", "最终回答：完成")

        val run = executionRun(TimelineDisplayModel().build(listOf(first, second)))

        assertEquals("a2", run.finalEntry.key)
        assertEquals(1, run.stepCount)
        assertEquals(0, run.failedStepCount)
        assertEquals(listOf("a1", "a1", "a1"), run.steps.map { it.entryKey })
        assertTrue(run.steps[0] is ExecutionStep.Narrative)
        assertTrue(run.steps[1] is ExecutionStep.Thought)
        assertTrue(run.steps[2] is ExecutionStep.Narrative)
        val finalParagraph = run.finalBlocks.single() as TimelineBlock.Paragraph
        assertEquals("最终回答：完成", finalParagraph.text)
    }

    @Test
    fun finalBlocksExcludeProcessBlocksOfFinalEntry() {
        val entry = assistantEntry("a1", "<think>过程思考</think>\n\n最终答案")

        val run = executionRun(TimelineDisplayModel().build(listOf(entry)))

        assertEquals(1, run.stepCount)
        assertTrue(run.hasFinalAnswer)
        val finalParagraph = run.finalBlocks.single() as TimelineBlock.Paragraph
        assertEquals("最终答案", finalParagraph.text)
        assertTrue((run.steps.single() as ExecutionStep.Thought).block.isComplete)
    }

    @Test
    fun adjacentLegacyMarkupWithDifferentGenerationsRemainsSeparate() {
        val first = assistantEntry("g-one-thought", "<think>任务一的思考</think>")
            .copy(generationId = "g-one")
        val second = assistantEntry("g-two-thought", "<think>任务二的思考", streaming = true)
            .copy(generationId = "g-two")

        val items = TimelineDisplayModel().build(listOf(first, second))

        assertEquals(2, items.size, "相邻的明确执行块不能跨真实 generation 聚合")
        val runs = items.map { (it as TimelineDisplayItem.Execution).run }
        assertEquals(listOf("g-one", "g-two"), runs.map { it.generationId })
        assertEquals(listOf("g-one-thought", "g-two-thought"), items.map { it.key })
        assertEquals(listOf("任务一的思考", "任务二的思考"),
            runs.map { (it.steps.single() as ExecutionStep.Thought).block.thought })
        assertFalse(runs.first().isStreaming)
        assertTrue(runs.last().isStreaming)
        assertTrue(runs.none { it.hasFinalAnswer })
    }

    @Test
    fun approvalInterruptsContinuousExecutionSegment() {
        val thought = assistantEntry("a1", "<think>准备执行危险命令</think>")
        val approval = waitingApprovalEntry()
        val finalAnswer = assistantEntry("a3", "已等待你的审批")

        val items = TimelineDisplayModel().build(listOf(thought, approval, finalAnswer))

        assertEquals(3, items.size)
        assertTrue(items[0] is TimelineDisplayItem.Execution)
        assertTrue(items[1] is TimelineDisplayItem.Single)
        assertTrue(items[2] is TimelineDisplayItem.Single)
        assertEquals("approval-1", items[1].key)
        assertEquals("a3", items[2].key)
    }

    @Test
    fun ordinarySystemMarkupRemainsSingleOutsideAssistantExecution() {
        val systemAck = assistantEntry(
            "system-ack",
            "<think>系统记录的执行回执</think>",
        ).copy(sender = "system")

        val item = TimelineDisplayModel().build(listOf(systemAck)).single()

        assertTrue(item is TimelineDisplayItem.Single, "普通 system 回执不能因为含 markup 就折成助手执行过程")
        assertEquals(systemAck, (item as TimelineDisplayItem.Single).entry)
    }

    @Test
    fun systemRowInterruptsContinuousExecutionSegment() {
        val thought = assistantEntry("a1", "<think>思考</think>")
        val systemRow = TimelineEntry(
            key = "created-thread",
            sender = "system",
            text = "",
            isUser = false,
            timestamp = 0L,
            pendingAcceptance = false,
            batchGroupId = null,
            systemThreadId = "thread-2",
        )
        val finalAnswer = assistantEntry("a3", "回答")

        val items = TimelineDisplayModel().build(listOf(thought, systemRow, finalAnswer))

        assertEquals(3, items.size)
        assertTrue(items[0] is TimelineDisplayItem.Execution)
        assertTrue(items[1] is TimelineDisplayItem.Single)
        assertTrue(items[2] is TimelineDisplayItem.Single)
    }

    @Test
    fun userMessageInterruptsContinuousExecutionSegment() {
        val thought = assistantEntry("a1", "<think>思考</think>")
        val user = userEntry("u1", "打断一下")
        val finalAnswer = assistantEntry("a3", "回答")

        val items = TimelineDisplayModel().build(listOf(thought, user, finalAnswer))

        assertEquals(3, items.size)
        assertTrue(items[0] is TimelineDisplayItem.Execution)
        assertEquals("u1", items[1].key)
        assertTrue(items[2] is TimelineDisplayItem.Single)
    }
}

abstract class ExecutionDisplayFixture {
    internal fun assistantEntry(
        key: String,
        text: String,
        streaming: Boolean = false,
        attachments: List<TimelineAttachment> = emptyList(),
        approval: ApprovalCardState? = null,
        systemThreadId: String? = null,
    ) = TimelineEntry(
        key = key,
        sender = "assistant",
        text = text,
        isUser = false,
        timestamp = 0L,
        pendingAcceptance = false,
        batchGroupId = null,
        attachments = attachments,
        isStreaming = streaming,
        approval = approval,
        systemThreadId = systemThreadId,
    )

    internal fun userEntry(key: String, text: String) = TimelineEntry(
        key = key,
        sender = "user",
        text = text,
        isUser = true,
        timestamp = 0L,
        pendingAcceptance = false,
        batchGroupId = null,
    )

    internal fun waitingApprovalEntry(key: String = "approval-1"): TimelineEntry {
        val request = ApprovalRequest(
            approvalId = ApprovalId("approval-1"),
            conversationId = null,
            command = "rm -rf /tmp/demo",
            reason = "危险命令需要确认",
            options = listOf(ApprovalOption(choice = ApprovalChoice.ONCE)),
            timeoutSeconds = 30L,
            requestedAt = 0L,
        )
        return TimelineEntry(
            key = key,
            sender = "system",
            text = "",
            isUser = false,
            timestamp = 0L,
            pendingAcceptance = false,
            batchGroupId = null,
            approval = ApprovalCardState.Waiting(request),
        )
    }

    internal fun executionRun(items: List<TimelineDisplayItem>): AssistantExecutionRun {
        val item = items.single()
        assertTrue(item is TimelineDisplayItem.Execution, "期望单个执行聚合项，实际为 $item")
        return (item as TimelineDisplayItem.Execution).run
    }
}
