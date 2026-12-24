package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExecutionSegmentIdentityTest : StructuredExecutionDisplayFixture() {
    private fun thoughtEntry(key: String, generation: String?, streaming: Boolean = false) =
        entry(key, generation).copy(
            reasoning = listOf(MessageReasoning("thought:$key", "检查状态", 0, !streaming)),
            isStreaming = streaming,
        )

    @Test
    fun `同轮唯一纯思考段在历史行接替临时行时保留首键`() {
        val live = thoughtEntry("remote-stream:a", "turn", streaming = true)
        val confirmed = thoughtEntry("confirmed", "turn").copy(text = "检查完成")

        for (overlap in listOf(false, true)) {
            val model = TimelineDisplayModel()
            assertEquals(live.key, model.build(listOf(live)).single().key)
            if (overlap) assertEquals(live.key, model.build(listOf(live, confirmed)).single().key)

            val history = (model.build(listOf(confirmed)).single() as TimelineDisplayItem.Execution).run
            assertEquals(live.key, history.segmentKey)
            assertEquals(confirmed.key, history.finalEntry.key)
            assertEquals(0, history.toolCallCount)
            assertEquals(live.key, model.build(listOf(confirmed.copy(text = "检查完成。"))).single().key)
        }
    }

    @Test
    fun `纯思考回退要求前后回合同一确证标识且各有唯一段`() {
        val live = thoughtEntry("remote-stream:a", "turn", streaming = true)
        val confirmed = thoughtEntry("confirmed", "turn")
        val user = TimelineEntry("user", "user", "继续", true, 1L, false, null)
        val another = thoughtEntry("another", "turn")
        val cases = listOf(
            listOf(live, user, another) to listOf(confirmed),
            listOf(live) to listOf(confirmed, user, another),
            listOf(live, user) to listOf(user, confirmed),
            listOf(live) to listOf(confirmed.copy(generationId = "other-turn")),
            listOf(live.copy(generationId = "request:a")) to listOf(confirmed.copy(generationId = "request:a")),
            listOf(live.copy(generationId = null)) to listOf(confirmed.copy(generationId = null)),
            listOf(live) to listOf(thoughtEntry("remote-stream:b", "turn", streaming = true)),
            listOf(confirmed) to listOf(another),
        )
        for ((before, after) in cases) {
            val model = TimelineDisplayModel()
            model.build(before)
            assertEquals(after.map { it.key }, model.build(after).map { it.key })
        }
    }

    @Test
    fun `已知调用标识的空名称在多次快照中只计一次`() {
        val pending = step(" call ", status = NativeExecutionStatus.RUNNING).copy(toolName = "", output = null)
        val update = pending.copy(stepId = "call", status = NativeExecutionStatus.COMPLETED, output = "先到达的结果", revision = 2)
        val live = entry("live", "request:turn", steps = listOf(pending)).copy(
            timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(pending, bodyOffset = 0, orderIndex = 0)),
        )
        val duplicate = entry("duplicate", "request:turn", steps = listOf(update))
        val model = TimelineDisplayModel()
        val first = (model.build(listOf(live, duplicate)).single() as TimelineDisplayItem.Execution).run

        assertEquals(1, first.toolCallCount)
        val unnamed = first.steps.single() as ExecutionStep.ToolCall
        assertFalse(unnamed.hasVisibleCard)
        assertEquals("call", unnamed.nativeStepId)

        val named = pending.copy(stepId = "call", toolName = "read_file", arguments = "a.kt", sourceMessageId = "source")
        val history = entry("source", "turn", steps = listOf(update, named)).copy(
            timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(named, bodyOffset = 0, orderIndex = 0)),
        )
        val settled = (model.build(listOf(history)).single() as TimelineDisplayItem.Execution).run
        assertEquals(first.segmentKey, settled.segmentKey)
        assertEquals(1, settled.toolCallCount)
        val tool = settled.steps.single() as ExecutionStep.ToolCall
        assertTrue(tool.hasVisibleCard)
        assertEquals("read_file", tool.block.toolName)
        assertEquals("a.kt", tool.block.command)
        assertEquals("先到达的结果", tool.block.output)
        assertEquals(NativeExecutionStatus.COMPLETED, tool.block.executionStatus)
    }

    @Test
    fun `无任务标识时只在当前段内合并同一调用`() {
        val pending = step("call", status = NativeExecutionStatus.RUNNING).copy(toolName = "", output = null)
        val live = entry("live", null, steps = listOf(pending))
        val result = entry("result", null, steps = listOf(pending.copy(output = "先收到结果", revision = 2)))
        val named = entry("named", null, steps = listOf(pending.copy(toolName = "read_file", arguments = "a.kt", revision = 3)))
        val model = TimelineDisplayModel()
        val first = (model.build(listOf(live, result)).single() as TimelineDisplayItem.Execution).run
        assertEquals(1, first.toolCallCount)
        assertFalse((first.steps.single() as ExecutionStep.ToolCall).hasVisibleCard)

        val updated = (model.build(listOf(live, result, named)).single() as TimelineDisplayItem.Execution).run
        assertEquals(first.segmentKey, updated.segmentKey)
        val tool = updated.steps.single() as ExecutionStep.ToolCall
        assertEquals("read_file", tool.block.toolName)
        assertEquals("先收到结果", tool.block.output)

        val user = TimelineEntry("user", "user", "继续", true, 1L, false, null)
        val separated = model.build(listOf(live, user, named))
        val runs = separated.filterIsInstance<TimelineDisplayItem.Execution>().map { it.run }
        assertEquals(listOf(live.key, user.key, named.key), separated.map { it.key })
        assertEquals(listOf(false, true), runs.map { (it.steps.single() as ExecutionStep.ToolCall).hasVisibleCard })
    }

    @Test
    fun `同一源消息补上终答正文后过程卡与答案各有独立展示键`() {
        val live = entry("assistant", "turn", steps = listOf(step("call")))
        val model = TimelineDisplayModel()
        val liveProcess = model.build(listOf(live)).single()

        val items = model.build(listOf(live.copy(text = "终答")))
        assertEquals(2, items.size)
        assertEquals(liveProcess.key, items[0].key)
        assertEquals(2, items.map { it.key }.toSet().size)
        val answer = (items[1] as TimelineDisplayItem.Single).entry
        assertEquals(live.key, answer.key)
        assertEquals("终答", answer.text)
    }

    @Test
    fun unboundMetadataStaysOrdinaryAndNeverGuessesGeneration() {
        val items = TimelineDisplayModel().build(listOf(entry("unbound", null, "ordinary", listOf(step("call")))))
        assertEquals("ordinary", (items.single() as TimelineDisplayItem.Single).entry.text)
    }

    @Test
    fun nativeResultCompletionDoesNotClaimSuccessAndMissingResultStaysUnknown() {
        val items = TimelineDisplayModel().build(listOf(entry("tools", "g", steps = listOf(
            step("done"), step("missing", status = NativeExecutionStatus.UNKNOWN),
        ))))
        val run = (items.single() as TimelineDisplayItem.Execution).run
        assertEquals(0, run.failedStepCount)
        assertTrue(!run.interrupted)
        assertEquals(listOf(NativeExecutionStatus.COMPLETED, NativeExecutionStatus.UNKNOWN),
            run.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.block.executionStatus })
    }

    @Test
    fun approvalBetweenToolSourcesKeepsOrderedSegmentsOfTheSameGeneration() {
        val approval = TimelineEntry("approval", "system", "", false, 0L, false, null,
            approval = ApprovalCardState.Waiting(ApprovalRequest(approvalId = ApprovalId("approval"), conversationId = null, command = "synthetic", reason = "reason", options = emptyList(), timeoutSeconds = 30L, requestedAt = 0L)))
        val items = TimelineDisplayModel().build(listOf(
            entry("tool-one", "g", steps = listOf(step("call-one", status = NativeExecutionStatus.RUNNING))),
            approval,
            entry("tool-two", "g", steps = listOf(step("call-two"))),
            entry("final", "g", "final"),
        ))
        assertEquals(4, items.size)
        val before = (items[0] as TimelineDisplayItem.Execution).run
        val after = (items[2] as TimelineDisplayItem.Execution).run
        assertTrue(before.isStreaming)
        assertEquals(listOf("g", "g"), listOf(before.generationId, after.generationId))
        assertEquals(listOf("call-one"), before.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertEquals(listOf("call-two"), after.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertEquals(approval, (items[1] as TimelineDisplayItem.Single).entry)
        val final = (items[3] as TimelineDisplayItem.Single).entry
        assertEquals("final", final.key)
        assertEquals("final", final.text)
    }

    @Test
    fun completedNativeRunFollowedBySameTurnFinalAnswerMarksHasCompletedFinalAnswer() {
        val model = TimelineDisplayModel()
        val runningFinal = model.build(
            listOf(
                entry("call-1", "g-one", steps = listOf(step("s1"))),
                entry("final", "g-one", "正在输出最终回答").copy(isStreaming = true),
            ),
            generation = GenerationState.RUNNING,
        )
        assertFalse((runningFinal[0] as TimelineDisplayItem.Execution).run.hasCompletedFinalAnswer)

        val completed = model.build(
            listOf(
                entry("call-1", "g-one", steps = listOf(step("s1"))),
                entry("final", "g-one", "完整最终回答"),
            ),
            generation = GenerationState.COMPLETED,
        )
        assertEquals(2, completed.size)
        val run = (completed[0] as TimelineDisplayItem.Execution).run
        assertFalse(run.hasFinalAnswer, "兼容既有 [Execution, Single(final)] 拆分契约")
        assertTrue(run.hasCompletedFinalAnswer, "紧随同回合已完成独立回答时应允许回合折叠")
    }

    @Test
    fun `没有阶段字段的同轮过程回答仍隔开两段工具`() {
        val groups = TimelineDisplayModel().build(
            listOf(
                entry("fact-1", "g-multi", steps = listOf(step("s1"))).copy(executionFact = true),
                entry("mid-note", "g-multi", "先读取配置，继续执行第二项检查。"),
                entry("fact-2", "g-multi", steps = listOf(step("s2"))).copy(executionFact = true),
                entry("final-note", "g-multi", "全部检查完毕。"),
            ),
            generation = GenerationState.COMPLETED,
        )
        val items = TimelineRowPresentation().separateAnswers(groups)
        assertEquals(4, items.size)
        val before = (items[0] as TimelineDisplayItem.Execution).run
        val after = (items[2] as TimelineDisplayItem.Execution).run
        assertEquals(listOf("s1"), before.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertEquals("先读取配置，继续执行第二项检查。", (items[1] as TimelineDisplayItem.Single).entry.text)
        assertEquals(listOf("s2"), after.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertEquals("全部检查完毕。", (items[3] as TimelineDisplayItem.Single).entry.text)
        assertFalse(before.hasCompletedFinalAnswer)
        assertTrue(after.hasCompletedFinalAnswer)
    }

    @Test
    fun duplicateStepIdAcrossEphemeralGenerationMergesNonDestructivelyWithoutDuplicatingCard() {
        val initial = NativeExecutionStep(
            stepId = "  call_abc  ",
            eventId = "ev-1",
            toolName = "read_file",
            arguments = """{"path":"README.md"}""",
            output = null,
            status = NativeExecutionStatus.RUNNING,
            revision = 1L,
        )
        val degradedLater = NativeExecutionStep(
            stepId = "call_abc",
            eventId = "ev-2",
            toolName = "tool",
            arguments = "",
            output = "README content",
            status = NativeExecutionStatus.COMPLETED,
            revision = 2L,
        )
        val degradedBlankOutput = NativeExecutionStep(
            stepId = "call_abc",
            eventId = "ev-3",
            toolName = "",
            arguments = "",
            output = null,
            status = NativeExecutionStatus.UNKNOWN,
            revision = 3L,
        )
        val items = TimelineDisplayModel().build(
            listOf(
                entry("live-exec", "remote-execution:tmp-1", steps = listOf(initial)).copy(executionFact = true),
                entry("hist-exec", "g-authoritative", text = "读取结果如上。", steps = listOf(degradedLater)),
                entry("late-noise", "history-turn:tmp-2", steps = listOf(degradedBlankOutput)).copy(executionFact = true),
            ),
            generation = GenerationState.COMPLETED,
        )
        val runs = items.filterIsInstance<TimelineDisplayItem.Execution>().map { it.run }
        assertEquals(1, runs.size, "跨临时 generationId 别名不得拆出第二张执行卡")
        val tools = runs.single().steps.filterIsInstance<ExecutionStep.ToolCall>()
        assertEquals(1, tools.size, "同 stepId 去空白后必须归并为唯一工具卡")
        val merged = tools.single().block
        assertEquals("read_file", merged.toolName, "不得以占位名 tool 或空白覆盖有效工具名")
        assertEquals("""{"path":"README.md"}""", merged.command, "不得以空白覆盖已有入参")
        assertEquals("README content", merged.output, "不得以 null 覆盖已有工具输出")
        assertEquals(NativeExecutionStatus.COMPLETED, merged.executionStatus, "已终态不得退化为 UNKNOWN")
        assertTrue(runs.single().hasCompletedFinalAnswer)
    }

    @Test
    fun acpProvisionalGenerationMergesWithToolCallPairingAndMarksSplitFinalAnswerCompleted() {
        val callStep = NativeExecutionStep(
            stepId = "call_acp_1",
            eventId = "ev-acp-1",
            toolName = "shell_exec",
            arguments = """{"cmd":"uname -a"}""",
            output = null,
            status = NativeExecutionStatus.RUNNING,
            revision = 1L,
        )
        val resultWithWrapperNameAndEmptyJsonArgs = NativeExecutionStep(
            stepId = " call_acp_1 ",
            eventId = "ev-acp-2",
            toolName = "tool_result",
            arguments = "{}",
            output = "Linux android",
            status = NativeExecutionStatus.COMPLETED,
            revision = 2L,
        )
        val items = TimelineDisplayModel().build(
            listOf(
                entry("acp-exec", "acp-turn:7", steps = listOf(callStep)).copy(executionFact = true),
                entry("acp-result", "g-acp-auth", steps = listOf(resultWithWrapperNameAndEmptyJsonArgs)).copy(executionFact = true),
                entry("acp-final", "g-acp-auth", text = "系统版本已确认。"),
            ),
            generation = GenerationState.COMPLETED,
        )
        assertEquals(2, items.size)
        val run = (items[0] as TimelineDisplayItem.Execution).run
        val tools = run.steps.filterIsInstance<ExecutionStep.ToolCall>()
        assertEquals(1, tools.size, "acp-turn 临时 generation 与权威 generation 的同 stepId 必须归并")
        assertEquals("shell_exec", tools.single().block.toolName, "不得以 ToolCallPairing 占位名 tool_result 覆盖真实工具名")
        assertEquals("""{"cmd":"uname -a"}""", tools.single().block.command, "不得以退化空对象 {} 覆盖已有有效入参")
        assertEquals("Linux android", tools.single().block.output)
        assertTrue(run.hasCompletedFinalAnswer, "拆分独立最终回答到达后应允许回合折叠")
    }

    @Test
    fun provisionalNativeExecutionFollowedByAuthoritativeSingleFinalAnswerCollapses() {
        val items = TimelineDisplayModel().build(
            listOf(
                entry("fact-tmp", "remote-execution:s1", steps = listOf(step("s-only"))).copy(executionFact = true),
                entry("final-auth", "g-server-42", text = "最终回答。"),
            ),
            generation = GenerationState.COMPLETED,
        )
        assertEquals(2, items.size)
        val run = (items[0] as TimelineDisplayItem.Execution).run
        assertTrue(run.hasCompletedFinalAnswer, "临时 generation 的纯工具段紧随权威 generation 最终回答也应折叠")
    }

    @Test
    fun completedNativeRunFollowedByAttachmentOnlyFinalAnswerCollapses() {
        val items = TimelineDisplayModel().build(
            listOf(
                entry("fact-img", "g-img", steps = listOf(step("s-img"))).copy(executionFact = true),
                entry("final-img", "g-img", text = "").copy(
                    attachments = listOf(TimelineAttachment(draftId = "att-1", filename = "result.png", mediaType = "image/png")),
                ),
            ),
            generation = GenerationState.COMPLETED,
        )
        assertEquals(2, items.size)
        val run = (items[0] as TimelineDisplayItem.Execution).run
        assertTrue(run.hasCompletedFinalAnswer, "纯原生工具段紧跟仅含附件的最终回答也应允许折叠")
    }

    @Test
    fun `过程回答隔开工具且最后的纯附件回复保持独立`() {
        val finalAttachment = TimelineAttachment(draftId = "att-final", filename = "result.png", mediaType = "image/png")
        val items = TimelineDisplayModel().build(
            listOf(
                entry("step-1", "g-att-mid", text = "", steps = listOf(step("tool-1"))).copy(
                    reasoning = listOf(MessageReasoning("r1", "先分析日志", 0, complete = true)),
                ),
                entry("mid-body", "g-att-mid", text = "已完成第一阶段排查，继续生成结果图。"),
                entry("step-2", "g-att-mid", text = "", steps = listOf(step("tool-2"))).copy(executionFact = true),
                entry("final-att", "g-att-mid", text = "").copy(attachments = listOf(finalAttachment)),
            ),
            generation = GenerationState.COMPLETED,
        )

        val rows = TimelineRowPresentation().separateAnswers(items)
        assertEquals(4, rows.size)
        val before = (rows[0] as TimelineDisplayItem.Execution).run
        val progress = (rows[1] as TimelineDisplayItem.Single).entry
        val after = (rows[2] as TimelineDisplayItem.Execution).run
        val reply = (rows[3] as TimelineDisplayItem.Single).entry
        assertTrue(before.steps.any { it is ExecutionStep.Thought })
        assertEquals(listOf("tool-1"), before.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertEquals("已完成第一阶段排查，继续生成结果图。", progress.text)
        assertEquals(listOf("tool-2"), after.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertFalse(before.hasCompletedFinalAnswer)
        assertTrue(after.hasCompletedFinalAnswer)
        assertEquals("final-att", reply.key)
        assertEquals(listOf(finalAttachment), reply.attachments)
    }

    @Test
    fun thinkingAndToolThenAttachmentOnlyFinalAnswerWithoutIntermediateNarrativeCollapses() {
        val finalAttachment = TimelineAttachment(draftId = "att-only", filename = "chart.png", mediaType = "image/png")
        val items = TimelineDisplayModel().build(
            listOf(
                entry("step-1", "g-att-direct", text = "", steps = listOf(step("tool-1"))).copy(
                    reasoning = listOf(MessageReasoning("r1", "直接生成图表", 0, complete = true)),
                ),
                entry("final-att", "g-att-direct", text = "").copy(attachments = listOf(finalAttachment)),
            ),
            generation = GenerationState.COMPLETED,
        )

        assertEquals(1, items.size)
        val run = (items.single() as TimelineDisplayItem.Execution).run
        assertEquals("final-att", run.finalEntry.key)
        assertTrue(run.hasFinalAnswer)
        assertTrue(run.hasCompletedFinalAnswer)
        assertTrue(run.finalBlocks.isEmpty())
        assertTrue(run.steps.filterIsInstance<ExecutionStep.Attachments>().isEmpty())
        assertEquals(listOf("tool-1"), run.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertTrue(run.steps.any { it is ExecutionStep.Thought })
    }

    @Test
    fun `流式过程附件保持在执行步骤里`() {
        val attachment = TimelineAttachment(draftId = "att-live", filename = "draft.png", mediaType = "image/png")
        val items = TimelineDisplayModel().build(
            listOf(
                entry("step-1", "g-att-live", text = "", steps = listOf(step("tool-1"))).copy(
                    reasoning = listOf(MessageReasoning("r1", "生成中", 0, complete = true)),
                ),
                entry("live-att", "g-att-live", text = "").copy(
                    attachments = listOf(attachment),
                    isStreaming = true,
                ),
            ),
            generation = GenerationState.RUNNING,
        )

        assertEquals(1, items.size)
        val run = (items.single() as TimelineDisplayItem.Execution).run
        assertFalse(run.hasFinalAnswer)
        assertFalse(run.hasCompletedFinalAnswer)
        assertEquals(listOf("live-att"), run.steps.filterIsInstance<ExecutionStep.Attachments>().map { it.entry.key })
    }
}
