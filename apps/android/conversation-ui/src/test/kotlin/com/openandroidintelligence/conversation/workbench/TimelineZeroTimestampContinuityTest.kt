package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.state.TimelineEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 覆盖 Issue #372 工具卡跨临时/归档轮次连续性及 #367 过程回答气泡拆分保护。 */
class TimelineZeroTimestampContinuityTest {

    @Test
    fun `跨临时与归档轮次之间存在未清理重复用户回显时不双倍渲染工具卡`() {
        val archiveUser = TimelineEntry(
            key = "archive-u1", sender = "user", text = "帮我检查", isUser = true,
            timestamp = 0L, pendingAcceptance = false, batchGroupId = null,
            generationId = "g1", historySequence = 1L,
        )
        val staleEcho = TimelineEntry(
            key = "remote-acp-user:1", sender = "user", text = "帮我检查", isUser = true,
            timestamp = 20_000L, pendingAcceptance = false, batchGroupId = null,
            generationId = "acp-turn:1",
        )
        val call1 = step("call-1", "read_file", NativeExecutionStatus.RUNNING, revision = 1L)
        val call1Done = step("call-1", "read_file", NativeExecutionStatus.COMPLETED, output = "ok", revision = 2L)
        val call2 = step("call-2", "grep_code", NativeExecutionStatus.COMPLETED, output = "hit", revision = 2L)
        val liveExec = fact("live-exec", "acp-turn:1", listOf(call1))
        val archiveExec = fact("archive-exec", "g1", listOf(call1Done, call2))

        val items = TimelineDisplayModel().build(
            listOf(archiveUser, liveExec, staleEcho, archiveExec),
            generation = GenerationState.COMPLETED,
        )
        val toolCalls = items.filterIsInstance<TimelineDisplayItem.Execution>()
            .flatMap { it.run.steps.filterIsInstance<ExecutionStep.ToolCall>() }
        assertEquals(listOf("call-1", "call-2"), toolCalls.map { it.nativeStepId })
        assertEquals(NativeExecutionStatus.COMPLETED, toolCalls.first().block.executionStatus)
        assertTrue(items.filterIsInstance<TimelineDisplayItem.Execution>().all { it.run.generationId == "g1" })

        // 对照：真实的新轮次用户消息仍必须打断并保持两段独立
        val realNextUser = TimelineEntry(
            key = "archive-u2", sender = "user", text = "继续", isUser = true,
            timestamp = 0L, pendingAcceptance = false, batchGroupId = null,
            generationId = "g2", historySequence = 2L,
        )
        val separated = TimelineDisplayModel().build(
            listOf(archiveUser, liveExec, realNextUser, archiveExec.copy(generationId = "g2")),
            generation = GenerationState.COMPLETED,
        )
        val separatedTools = separated.filterIsInstance<TimelineDisplayItem.Execution>()
            .flatMap { it.run.steps.filterIsInstance<ExecutionStep.ToolCall>() }
        assertEquals(listOf("call-1", "call-1", "call-2"), separatedTools.map { it.nativeStepId })
    }

    @Test
    fun `链式临时轮次request与acp-turn先后收敛到权威轮次`() {
        val call1 = step("call-1", "bash", NativeExecutionStatus.RUNNING, revision = 1L)
        val call2 = step("call-2", "read_file", NativeExecutionStatus.COMPLETED, output = "ok", revision = 2L)
        val call1Done = step("call-1", "bash", NativeExecutionStatus.COMPLETED, output = "done", revision = 3L)

        val items = TimelineDisplayModel().build(
            listOf(
                fact("e1", "request:1", listOf(call1)),
                fact("e2", "acp-turn:1", listOf(call1, call2)),
                fact("e3", "g-auth", listOf(call1Done)),
                assistant("final", "g-auth", "全部完成。", ReplyPhase.FINAL),
            ),
            generation = GenerationState.COMPLETED,
        )

        assertEquals(2, items.size)
        val run = assertIs<TimelineDisplayItem.Execution>(items.first()).run
        assertEquals("g-auth", run.generationId)
        assertEquals(
            listOf("call-1", "call-2"),
            run.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId },
        )
        assertTrue(run.hasCompletedFinalAnswer)
        assertEquals("全部完成。", assertIs<TimelineDisplayItem.Single>(items.last()).entry.text)
    }

    @Test
    fun `跨临时与归档轮次保留367过程回答气泡并正确拆分前后工具卡`() {
        val call1 = step("call-1", "read_file", NativeExecutionStatus.COMPLETED, output = "cfg", revision = 1L)
        val call2 = step("call-2", "run_check", NativeExecutionStatus.COMPLETED, output = "pass", revision = 2L)

        val grouped = TimelineDisplayModel().build(
            listOf(
                fact("live-1", "acp-turn:1", listOf(call1)),
                assistant("mid-reply", "g-auth", "已完成第一步，继续检查。", ReplyPhase.PROGRESS),
                fact("arch-2", "g-auth", listOf(call1, call2)),
                assistant("final-reply", "g-auth", "全部检查完成。", ReplyPhase.FINAL),
            ),
            generation = GenerationState.COMPLETED,
        )
        val rows = TimelineRowPresentation().separateAnswers(grouped)

        assertEquals(4, rows.size)
        val before = assertIs<TimelineDisplayItem.Execution>(rows[0]).run
        val progress = assertIs<TimelineDisplayItem.Single>(rows[1])
        val after = assertIs<TimelineDisplayItem.Execution>(rows[2]).run
        val final = assertIs<TimelineDisplayItem.Single>(rows[3])
        assertEquals("g-auth", before.generationId)
        assertEquals("g-auth", after.generationId)
        assertEquals(listOf("call-1"), before.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertTrue(progress.isProcessReply)
        assertEquals("已完成第一步，继续检查。", progress.entry.text)
        assertEquals(listOf("call-2"), after.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })
        assertFalse(before.hasCompletedFinalAnswer)
        assertTrue(after.hasCompletedFinalAnswer)
        assertEquals("全部检查完成。", final.entry.text)
    }

    private fun fact(key: String, generationId: String, steps: List<NativeExecutionStep>) = TimelineEntry(
        key = key, sender = "system", text = "", isUser = false, timestamp = 0L,
        pendingAcceptance = false, batchGroupId = null, generationId = generationId,
        executionSteps = steps, executionFact = true,
    )

    private fun assistant(key: String, generationId: String, text: String, phase: ReplyPhase) = TimelineEntry(
        key = key, sender = "assistant", text = text, isUser = false, timestamp = 0L,
        pendingAcceptance = false, batchGroupId = null, generationId = generationId,
        replyPhase = phase,
    )

    private fun step(
        id: String,
        toolName: String,
        status: NativeExecutionStatus,
        output: String? = null,
        revision: Long = 1L,
    ) = NativeExecutionStep(
        stepId = id, eventId = "ev-$id-$revision", toolName = toolName,
        arguments = "{}", output = output, status = status, revision = revision,
    )
}
