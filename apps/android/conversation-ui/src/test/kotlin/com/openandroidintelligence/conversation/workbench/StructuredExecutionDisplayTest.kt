package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.TimelineEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StructuredExecutionDisplayTest : StructuredExecutionDisplayFixture() {
    @Test
    fun finishedAttachmentAnswerKeepsThoughtAndToolFromSameMessageInProcess() {
        val opening = entry("opening", "turn-1").copy(
            reasoning = listOf(MessageReasoning("opening-thought", "检查数据", 0, true)),
        )
        val progress = entry("progress", "turn-1", "正在生成报告")
        val answer = entry("answer", "turn-1", steps = listOf(step("export"))).copy(
            reasoning = listOf(MessageReasoning("answer-thought", "整理结果", 0, true)),
            attachments = listOf(TimelineAttachment("report", "报告.pdf", "application/pdf")),
            executionGenerationState = GenerationState.COMPLETED,
        )

        val items = TimelineDisplayModel().build(listOf(opening, progress, answer))
        val before = (items[0] as TimelineDisplayItem.Execution).run
        assertEquals(progress, (items[1] as TimelineDisplayItem.Single).entry)
        val run = (items[2] as TimelineDisplayItem.Execution).run

        assertEquals(answer.key, run.finalEntry.key)
        assertEquals(answer.attachments, run.finalEntry.attachments)
        assertTrue(run.hasCompletedFinalAnswer)
        assertTrue(run.finalBlocks.isEmpty())
        assertEquals(listOf(opening.key), before.steps.filterIsInstance<ExecutionStep.Thought>().map { it.entryKey })
        assertEquals(listOf(answer.key), run.steps.filterIsInstance<ExecutionStep.Thought>().map { it.entryKey })
        assertEquals(listOf("export"), run.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertTrue(run.steps.none { it is ExecutionStep.Narrative })
        assertTrue(run.steps.none { it is ExecutionStep.Attachments })
    }

    @Test
    fun startingLaterTurnDoesNotReclassifyOldAttachmentAnswer() {
        val opening = entry("old-opening", "old-turn").copy(
            reasoning = listOf(MessageReasoning("old-thought", "检查旧轮数据", 0, true)),
        )
        val progress = entry("old-progress", "old-turn", "正在生成旧报告")
        val export = entry("old-export", "old-turn", steps = listOf(step("old-export")))
        val answer = entry("old-answer", "old-turn").copy(
            attachments = listOf(TimelineAttachment("old-report", "旧报告.pdf", "application/pdf")),
        )
        val oldTurn = listOf(opening, progress, export, answer)
        val newRequest = entry("new-request", "new-turn", "再检查一份数据").copy(isUser = true, sender = "user")
        val newProgress = entry("new-progress", "new-turn").copy(
            reasoning = listOf(MessageReasoning("new-thought", "检查新轮数据", 0, false)),
            isStreaming = true,
        )
        val newAttachment = entry("new-attachment", "new-turn").copy(
            attachments = listOf(TimelineAttachment("new-report", "处理中的报告.pdf", "application/pdf")),
        )
        val model = TimelineDisplayModel()

        val completed = model.build(oldTurn, GenerationState.COMPLETED)
        val visible = TimelineRowPresentation().separateAnswers(completed)
        assertEquals(answer.attachments, (visible.last() as TimelineDisplayItem.Single).entry.attachments)
        assertTrue((completed[2] as TimelineDisplayItem.Execution).run.hasCompletedFinalAnswer)

        val beforeNewRows = TimelineDisplayModel().build(oldTurn, GenerationState.RUNNING, generationId = "new-turn")
        assertEquals(completed, beforeNewRows)

        val beforeNewReply = model.build(oldTurn + newRequest, GenerationState.RUNNING)
        assertEquals(completed, beforeNewReply.take(completed.size))

        val duringNewReply = model.build(oldTurn + newRequest + newProgress + newAttachment, GenerationState.RUNNING)
        assertEquals(completed, duringNewReply.take(completed.size))
        val active = (duringNewReply.last() as TimelineDisplayItem.Execution).run
        assertFalse(active.hasCompletedFinalAnswer)
        assertEquals(listOf(newAttachment.key), active.steps.filterIsInstance<ExecutionStep.Attachments>().map { it.entryKey })
    }

    @Test
    fun steeringWithinActiveTurnKeepsItsEarlierAttachmentsInProcess() {
        val opening = entry("opening", "turn").copy(
            reasoning = listOf(MessageReasoning("thought", "正在检查", 0, true)),
        )
        val progress = entry("progress", "turn", "已生成一份临时报告")
        val export = entry("export", "turn", steps = listOf(step("export")))
        val attachment = entry("attachment", "turn").copy(
            attachments = listOf(TimelineAttachment("draft", "临时报告.pdf", "application/pdf")),
        )
        val steering = entry("steering", "turn", "继续检查").copy(isUser = true, sender = "user")

        val items = TimelineDisplayModel().build(listOf(opening, progress, export, attachment, steering), GenerationState.RUNNING)
        val run = (items[2] as TimelineDisplayItem.Execution).run

        assertTrue(run.isStreaming)
        assertFalse(run.hasCompletedFinalAnswer)
        assertEquals(listOf(attachment.key), run.steps.filterIsInstance<ExecutionStep.Attachments>().map { it.entryKey })
    }

    @Test
    fun steeringBeforeFinalAnswerKeepsEarlierAttachmentInProcess() {
        val attachment = entry("temporary", "turn", steps = listOf(step("export"))).copy(
            attachments = listOf(TimelineAttachment("draft", "临时报告.pdf", "application/pdf")),
        )
        val steering = entry("steering", "turn", "继续检查").copy(isUser = true, sender = "user")
        val answer = entry("answer", "turn", "核对完成。")

        val formats = listOf(
            attachment,
            attachment.copy(reasoning = listOf(MessageReasoning("thought", "先导出一份临时报告", 0, true))),
        )
        val caption = "这是用于核对的临时报告。"
        for (process in formats + formats.map { it.copy(text = caption) }) {
            val items = TimelineDisplayModel().build(listOf(process, steering, answer), GenerationState.COMPLETED)
            assertEquals(3, items.size)
            val beforeSteering = (items.first() as TimelineDisplayItem.Execution).run
            assertFalse(beforeSteering.hasCompletedFinalAnswer)
            assertEquals(listOf(process.key), beforeSteering.steps.filterIsInstance<ExecutionStep.Attachments>().map { it.entryKey })
            assertEquals(listOf("export"), beforeSteering.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
            val narrative = beforeSteering.steps.filterIsInstance<ExecutionStep.Narrative>()
            assertEquals(listOfNotNull(process.text.takeIf { it.isNotEmpty() }), narrative.map { (it.block as TimelineBlock.Paragraph).text })
            assertEquals(steering, (items[1] as TimelineDisplayItem.Single).entry)
            assertEquals(answer, (items.last() as TimelineDisplayItem.Single).entry)
        }
    }

    @Test
    fun duplicateToolUpdateAfterAttachmentAnswerDoesNotChangeItsPosition() {
        val tool = step("export")
        val opening = entry("opening", "turn", steps = listOf(tool)).copy(
            reasoning = listOf(MessageReasoning("thought", "导出报告", 0, true)),
        )
        val answer = entry("answer", "turn").copy(
            attachments = listOf(TimelineAttachment("report", "报告.pdf", "application/pdf")),
        )
        val duplicate = entry("tool-update", "turn", steps = listOf(tool.copy(revision = tool.revision + 1)))

        val item = TimelineDisplayModel().build(listOf(opening, answer, duplicate), GenerationState.COMPLETED).single()
        val run = (item as TimelineDisplayItem.Execution).run
        assertEquals(answer.key, run.finalEntry.key)
        assertTrue(run.hasCompletedFinalAnswer)
        assertEquals(listOf("export"), run.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertTrue(run.steps.none { it is ExecutionStep.Attachments })
    }

    @Test
    fun nativeStepsAreOneCardBeforeIndependentFinalAnswer() {
        val items = TimelineDisplayModel().build(listOf(
            entry("call-message-one", "g-one", steps = listOf(step("call-one"))),
            entry("call-message-two", "g-one", steps = listOf(step("call-two"))),
            entry("final", "g-one", "final answer"),
        ))
        assertEquals(2, items.size)
        val run = (items[0] as TimelineDisplayItem.Execution).run
        assertEquals("call-message-one", run.segmentKey)
        assertEquals("g-one", run.generationId)
        assertEquals(2, run.stepCount)
        assertTrue(!run.hasFinalAnswer)
        assertEquals("final", (items[1] as TimelineDisplayItem.Single).entry.key)
    }

    @Test
    fun steeringBetweenNativeToolSourcesKeepsTwoOrderedSegmentsOfTheSameGeneration() {
        val firstSource = entry(
            "execution:gen1:source1",
            "gen1",
            steps = listOf(step("step1")),
        ).copy(timestamp = 1_000L, executionFact = true)
        val steering = TimelineEntry(
            key = "user-steer",
            sender = "user",
            text = "继续检查下一项",
            isUser = true,
            timestamp = 2_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = "gen1",
        )
        val secondSource = entry(
            "execution:gen1:source2",
            "gen1",
            steps = listOf(step("step2")),
        ).copy(timestamp = 3_000L, executionFact = true)

        val items = TimelineDisplayModel().build(listOf(firstSource, steering, secondSource))

        assertEquals(3, items.size, "引导前后的工具必须留在各自位置，形成两个连续展示段")
        val firstRun = (items[0] as TimelineDisplayItem.Execution).run
        assertEquals(steering, (items[1] as TimelineDisplayItem.Single).entry)
        val secondRun = (items[2] as TimelineDisplayItem.Execution).run
        assertEquals(listOf("gen1", "gen1"), listOf(firstRun.finalEntry.generationId, secondRun.finalEntry.generationId))
        assertEquals(listOf("step1"), firstRun.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertEquals(listOf("step2"), secondRun.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertEquals(3, items.map { it.key }.distinct().size, "同一任务的不同展示段必须有各自稳定的列表身份")
    }

    @Test
    fun nativeSegmentsShareGenerationLifecycleAcrossSteeringAndCompletion() {
        val before = entry(
            "execution-fact:g:source-before",
            "g",
            steps = listOf(step("step-before").copy(sourceMessageId = "source-before", occurredAt = 1_000L)),
        ).copy(timestamp = 1_000L, executionFact = true, executionGenerationState = GenerationState.RUNNING)
        val steering = TimelineEntry(
            key = "steering",
            sender = "user",
            text = "继续下一项",
            isUser = true,
            timestamp = 2_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = "g",
        )
        val after = entry(
            "execution-fact:g:source-after",
            "g",
            steps = listOf(step("step-after", status = NativeExecutionStatus.RUNNING)
                .copy(sourceMessageId = "source-after", occurredAt = 3_000L)),
        ).copy(timestamp = 3_000L, executionFact = true, executionGenerationState = GenerationState.RUNNING)
        val model = TimelineDisplayModel()

        val runningItems = model.build(listOf(before, steering, after))
        val runningRuns = runningItems.filterIsInstance<TimelineDisplayItem.Execution>().map { it.run }
        assertEquals(3, runningItems.size)
        assertEquals(listOf("g", "g"), runningRuns.map { it.generationId })
        assertEquals(listOf(true, true), runningRuns.map { it.isStreaming }, "步骤完成不能提前结束引导前的同任务展示段")
        assertEquals(steering, (runningItems[1] as TimelineDisplayItem.Single).entry)
        assertEquals(NativeExecutionStatus.COMPLETED,
            (runningRuns.first().steps.single() as ExecutionStep.ToolCall).block.executionStatus)
        assertFalse((runningRuns.first().steps.single() as ExecutionStep.ToolCall).entryIsStreaming,
            "任务仍运行不代表已完成的步骤仍在执行")
        assertTrue(runningRuns.none { it.finalEntry.isStreaming }, "任务生命周期不能改写原消息的正文流式状态")

        // 终态只结束所属任务；即使最后一步的旧快照仍为 RUNNING，也不能重开任务。
        val completedItems = model.build(listOf(
            before.copy(executionGenerationState = GenerationState.COMPLETED),
            steering,
            after.copy(executionGenerationState = GenerationState.COMPLETED),
        ))
        val completedRuns = completedItems.filterIsInstance<TimelineDisplayItem.Execution>().map { it.run }
        assertEquals(listOf("g", "g"), completedRuns.map { it.generationId })
        assertEquals(listOf(false, false), completedRuns.map { it.isStreaming })
        assertTrue(completedRuns.flatMap { it.steps }.filterIsInstance<ExecutionStep.ToolCall>().none { it.entryIsStreaming })
        assertEquals(runningItems.map { it.key }, completedItems.map { it.key })
        assertEquals(runningRuns.flatMap { it.steps }.map { it.stepKey }, completedRuns.flatMap { it.steps }.map { it.stepKey })
    }

    @Test
    fun sameToolNameAndTextNeverMovesStepsAcrossGenerations() {
        val items = TimelineDisplayModel().build(listOf(
            entry("tool-one", "g-one", steps = listOf(step("call-one"))),
            entry("answer-one", "g-one", "same answer"),
            entry("tool-two", "g-two", steps = listOf(step("call-two"))),
            entry("answer-two", "g-two", "same answer"),
        ))
        val runs = items.filterIsInstance<TimelineDisplayItem.Execution>().map { it.run }
        assertEquals(listOf("tool-one", "tool-two"), runs.map { it.segmentKey })
        assertEquals(listOf("g-one", "g-two"), runs.map { it.generationId })
        assertEquals(listOf("call-one", "call-two"), runs.map { (it.steps.single() as ExecutionStep.ToolCall).nativeStepId })
        assertEquals(listOf("answer-one", "answer-two"), items.filterIsInstance<TimelineDisplayItem.Single>().map { it.entry.key })
    }

    @Test
    fun duplicateStepSnapshotsRetainNewestRevisionAndStableKey() {
        val items = TimelineDisplayModel().build(listOf(
            entry("latest", "g", steps = listOf(step("call", 5))),
            entry("late-old", "g", steps = listOf(step("call", 2, NativeExecutionStatus.RUNNING))),
        ))
        val run = (items.single() as TimelineDisplayItem.Execution).run
        val tool = run.steps.single() as ExecutionStep.ToolCall
        assertEquals("execution:g:call", tool.stepKey)
        assertEquals(NativeExecutionStatus.COMPLETED, tool.block.executionStatus)
        assertTrue(!run.isStreaming)
    }

    @Test
    fun repeatedStepAcrossSteeringUpdatesOriginalCardWithoutMergingOtherGenerations() {
        val runningStep = step("shared-step", status = NativeExecutionStatus.RUNNING)
            .copy(output = null, sourceMessageId = "first-source", occurredAt = 1_000L)
        val first = entry("execution-fact:g-one:first-source", "g-one", steps = listOf(runningStep))
            .copy(sender = "system", timestamp = 1_000L, executionFact = true,
                executionGenerationState = GenerationState.RUNNING)
        val steering = TimelineEntry("steering", "user", "继续检查", true, 2_000L, false, null,
            generationId = "g-one")
        val completedStep = runningStep.copy(eventId = "completed-event", output = "第一任务的结果",
            status = NativeExecutionStatus.COMPLETED, revision = 2L)
        val repeated = first.copy(key = "later-step-snapshot", timestamp = 3_000L,
            executionSteps = listOf(completedStep))
        val model = TimelineDisplayModel()
        val initialRun = (model.build(listOf(first, steering)).first() as TimelineDisplayItem.Execution).run

        val updated = model.build(listOf(first, steering, repeated))

        assertEquals(2, updated.size, "同一步骤的迟到结果只更新原位卡片，不在引导后新增执行段")
        val updatedRun = (updated[0] as TimelineDisplayItem.Execution).run
        val updatedTool = updatedRun.steps.single() as ExecutionStep.ToolCall
        assertEquals(initialRun.segmentKey, updatedRun.segmentKey)
        assertEquals(initialRun.steps.single().stepKey, updatedTool.stepKey)
        assertEquals(NativeExecutionStatus.COMPLETED, updatedTool.block.executionStatus)
        assertEquals("第一任务的结果", updatedTool.block.output)
        assertFalse(updatedTool.entryIsStreaming)
        assertEquals(steering, (updated[1] as TimelineDisplayItem.Single).entry)

        val nextSource = entry("execution-fact:g-one:next-source", "g-one", steps = listOf(
            step("next-step").copy(sourceMessageId = "next-source", occurredAt = 4_000L),
        )).copy(sender = "system", timestamp = 4_000L, executionFact = true,
            executionGenerationState = GenerationState.RUNNING)
        val otherGeneration = entry("execution-fact:g-two:other-source", "g-two", steps = listOf(
            step("shared-step", revision = 9L).copy(output = "第二任务的结果",
                sourceMessageId = "other-source", occurredAt = 5_000L),
        )).copy(sender = "system", timestamp = 5_000L, executionFact = true,
            executionGenerationState = GenerationState.COMPLETED)
        val continued = model.build(listOf(first, steering, repeated, nextSource, otherGeneration))
        val runs = continued.filterIsInstance<TimelineDisplayItem.Execution>().map { it.run }
        assertEquals(4, continued.size)
        assertEquals(steering, (continued[1] as TimelineDisplayItem.Single).entry)
        assertEquals(listOf("g-one", "g-one", "g-two"), runs.map { it.generationId })
        assertEquals(listOf(listOf("shared-step"), listOf("next-step"), listOf("shared-step")),
            runs.map { run -> run.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId } })
        assertEquals(listOf("execution:g-one:shared-step", "execution:g-one:next-step", "execution:g-two:shared-step"),
            runs.flatMap { it.steps }.map { it.stepKey })
        assertEquals("第一任务的结果", (runs.first().steps.single() as ExecutionStep.ToolCall).block.output)
        assertEquals("第二任务的结果", (runs.last().steps.single() as ExecutionStep.ToolCall).block.output)
        assertEquals(initialRun.segmentKey, runs.first().segmentKey)
    }

    @Test
    fun executionSourceKeepsSegmentKeyWhenLiveFactBecomesHistoryMessage() {
        val running = step("call", status = NativeExecutionStatus.RUNNING)
            .copy(output = null, sourceMessageId = "source", occurredAt = 1_000L)
        val fact = entry("execution-fact:g:source", "g", steps = listOf(running))
            .copy(sender = "system", timestamp = 1_000L, executionFact = true,
                executionGenerationState = GenerationState.RUNNING)
        val history = entry("source", "g", text = "源消息中的合法正文", steps = listOf(
            running.copy(eventId = "result-event", output = "完整工具结果",
                status = NativeExecutionStatus.COMPLETED, revision = 2L),
        )).copy(timestamp = 1_000L, executionGenerationState = GenerationState.COMPLETED)
        val model = TimelineDisplayModel()

        val liveRun = (model.build(listOf(fact)).single() as TimelineDisplayItem.Execution).run
        val historyItems = model.build(listOf(history))
        val historyRun = (historyItems.first() as TimelineDisplayItem.Execution).run

        assertEquals("execution:g:source", liveRun.segmentKey, "段身份应取任务与公共 source，不随投影行 key 改变")
        assertEquals(liveRun.segmentKey, historyRun.segmentKey)
        assertEquals("g", historyRun.generationId)
        assertEquals("execution:g:call", liveRun.steps.single().stepKey)
        assertEquals(liveRun.steps.single().stepKey, historyRun.steps.single().stepKey)
        assertEquals("完整工具结果", (historyRun.steps.single() as ExecutionStep.ToolCall).block.output)
        assertEquals(2, historyItems.size)
        assertEquals(history.copy(executionSteps = emptyList()), (historyItems[1] as TimelineDisplayItem.Single).entry,
            "真实来源消息的合法正文仍须独立保留，且已由执行段消费的步骤不重复下发")
        assertFalse(historyRun.hasFinalAnswer)
    }
}

abstract class StructuredExecutionDisplayFixture {
    internal fun entry(key: String, generation: String?, text: String = "", steps: List<NativeExecutionStep> = emptyList()) =
        TimelineEntry(key, "assistant", text, false, 0L, false, null,
            generationId = generation, executionSteps = steps)

    internal fun step(id: String, revision: Long = 1, status: NativeExecutionStatus = NativeExecutionStatus.COMPLETED) =
        NativeExecutionStep(id, "event-$revision", "read_file", "{}", "synthetic result", status, revision)
}
