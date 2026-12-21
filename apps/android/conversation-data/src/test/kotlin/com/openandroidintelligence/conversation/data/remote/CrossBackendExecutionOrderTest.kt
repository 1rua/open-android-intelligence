package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CrossBackendExecutionOrderTest : ExecutionOrderFixture() {
    @Test
    fun `ACP实时流严格按思考1-工具A-思考2-工具B-最终回答顺序交错且不合并思考`() {
        var now = 1_000L
        val projection = RemoteTimelineProjection(local, clock = { now })
        projection.beginTurn("req-acp-1")

        projection.accept(acp("agent_thought_chunk", "先分析代码结构"))
        now = 1_100L
        startFirstAcpTool(projection)
        now = 1_200L
        projection.accept(
            acp(
                "tool_call_update",
                extra = listOf(
                    "toolCallId" to "call-a",
                    "status" to "completed",
                    "rawOutput" to "file content ok",
                ),
            ),
        )
        now = 1_300L
        projection.accept(acp("agent_thought_chunk", "再运行单元测试"))
        now = 1_400L
        projection.accept(
            acp(
                "tool_call",
                extra = listOf(
                    "toolCallId" to "call-b",
                    "title" to "bash",
                    "rawInput" to obj("command" to "./gradlew test"),
                ),
            ),
        )
        now = 1_500L
        projection.accept(
            acp(
                "tool_call_update",
                extra = listOf(
                    "toolCallId" to "call-b",
                    "status" to "completed",
                    "rawOutput" to "BUILD SUCCESSFUL",
                ),
            ),
        )
        now = 1_600L
        projection.accept(acp("agent_message_chunk", "已修复全部问题。"))
        now = 1_700L
        projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn")))

        assertAcpStepOrder(projection)
    }

    private fun assertAcpStepOrder(projection: RemoteTimelineProjection) {
        assertEquals(1, projection.rows.size)
        val row = projection.rows.values.single()
        assertEquals(1_000L, row.timestamp)
        assertEquals("已修复全部问题。", row.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value })

        assertEquals(4, row.timelineSteps.size)
        val s0 = row.timelineSteps[0] as ExecutionTimelineStep.ThinkingStep
        val s1 = row.timelineSteps[1] as ExecutionTimelineStep.ToolCallStep
        val s2 = row.timelineSteps[2] as ExecutionTimelineStep.ThinkingStep
        val s3 = row.timelineSteps[3] as ExecutionTimelineStep.ToolCallStep

        assertEquals("先分析代码结构", s0.text)
        assertTrue(s0.complete)
        assertEquals("call-a", s1.step.stepId)
        assertEquals("read_file", s1.step.toolName)
        assertEquals(NativeExecutionStatus.COMPLETED, s1.step.status)
        assertEquals("file content ok", s1.step.output)
        assertEquals("再运行单元测试", s2.text)
        assertTrue(s2.complete)
        assertEquals("call-b", s3.step.stepId)
        assertEquals("bash", s3.step.toolName)
        assertEquals(NativeExecutionStatus.COMPLETED, s3.step.status)
        assertEquals("BUILD SUCCESSFUL", s3.step.output)
        assertEquals(listOf(0, 1, 2, 3), row.timelineSteps.map { it.orderIndex })
        assertEquals(listOf("先分析代码结构", "再运行单元测试"), row.reasoning.map { it.text })
    }

    private fun startFirstAcpTool(projection: RemoteTimelineProjection) {
        projection.accept(
            acp(
                "tool_call",
                extra = listOf(
                    "toolCallId" to "call-a",
                    "title" to "read_file",
                    "rawInput" to obj("path" to "TimelineDisplay.kt"),
                ),
            ),
        )
    }

    @Test
    fun `ACP工具先于思考且带中间叙述文本时精确记录bodyOffset交错顺序`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("req-acp-offset")

        projection.accept(acp("agent_message_chunk", "开始检查。"))
        projection.accept(acp("tool_call", extra = listOf("toolCallId" to "t1", "title" to "check_env")))
        projection.accept(acp("tool_call_update", extra = listOf("toolCallId" to "t1", "status" to "completed", "output" to "ok")))
        projection.accept(acp("agent_thought_chunk", "检查结果正常"))
        projection.accept(acp("agent_message_chunk", "准备下一步。"))
        projection.accept(acp("tool_call", extra = listOf("toolCallId" to "t2", "title" to "run_task")))
        projection.accept(acp("agent_message_chunk", "全部完成。"))
        projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn")))

        val row = projection.rows.values.single()
        assertEquals("开始检查。准备下一步。全部完成。", row.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value })
        assertEquals(3, row.timelineSteps.size)
        val first = row.timelineSteps[0] as ExecutionTimelineStep.ToolCallStep
        val second = row.timelineSteps[1] as ExecutionTimelineStep.ThinkingStep
        val third = row.timelineSteps[2] as ExecutionTimelineStep.ToolCallStep
        assertEquals("t1", first.step.stepId)
        assertEquals(5, first.bodyOffset)
        assertEquals("检查结果正常", second.text)
        assertEquals(5, second.bodyOffset)
        assertEquals("t2", third.step.stepId)
        assertEquals(11, third.bodyOffset)
        assertEquals(NativeExecutionStatus.UNKNOWN, third.step.status)
    }

    @Test
    fun `ACP历史多轮session_update回放按轮次隔离并保留各自交错顺序`() = runTest {
        val historyRecords = listOf(
            acp("user_message_chunk", "第一问", listOf("messageId" to "u1")),
            acp("agent_thought_chunk", "第一轮思考"),
            acp("tool_call", extra = listOf("toolCallId" to "c1", "title" to "read_a")),
            acp("tool_call_update", extra = listOf("toolCallId" to "c1", "status" to "completed", "output" to "a")),
            acp("agent_message_chunk", "第一答"),
            acp("user_message_chunk", "第二问", listOf("messageId" to "u2")),
            acp("agent_thought_chunk", "第二轮思考"),
            acp("tool_call", extra = listOf("toolCallId" to "c2", "title" to "read_b")),
            acp("tool_call_update", extra = listOf("toolCallId" to "c2", "status" to "completed", "output" to "b")),
            acp("agent_message_chunk", "第二答"),
        )
        val repo = historyRepository("cursor", historyRecords)
        try {
            val page = repo.timeline(local, PageRequest())
            assertEquals(4, page.messages.size)
            assertEquals(listOf("user", "assistant", "user", "assistant"), page.messages.map { it.sender })

            val firstAssistant = page.messages[1]
            assertEquals("第一答", firstAssistant.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value })
            assertEquals(2, firstAssistant.timelineSteps.size)
            assertTrue(firstAssistant.timelineSteps[0] is ExecutionTimelineStep.ThinkingStep)
            assertEquals("c1", (firstAssistant.timelineSteps[1] as ExecutionTimelineStep.ToolCallStep).stepId)

            val secondAssistant = page.messages[3]
            assertEquals("第二答", secondAssistant.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value })
            assertEquals(2, secondAssistant.timelineSteps.size)
            assertTrue(secondAssistant.timelineSteps[0] is ExecutionTimelineStep.ThinkingStep)
            assertEquals("c2", (secondAssistant.timelineSteps[1] as ExecutionTimelineStep.ToolCallStep).stepId)
        } finally {
            repo.close()
        }
    }

    @Test
    fun `Codex实时流按实际到达顺序分配单调递增orderSequence且完成事件不改乱原序`() {
        val projection = RemoteTimelineProjection(local, clock = { 5_000L })
        projection.accept(codex("turn/started", "turn" to obj("id" to "T-codex")))

        projection.accept(codex("item/started", "item" to obj("id" to "r1", "type" to "reasoning")))
        projection.accept(codex("item/reasoning/textDelta", "itemId" to "r1", "delta" to "思考一"))
        projection.accept(codex("item/completed", "item" to obj("id" to "r1", "type" to "reasoning", "content" to "思考一")))

        val cmdStart = projection.accept(
            codex("item/started", "item" to obj("id" to "cmd1", "type" to "commandExecution", "command" to "ls -la")),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()

        projection.accept(codex("item/started", "item" to obj("id" to "r2", "type" to "reasoning")))
        projection.accept(codex("item/completed", "item" to obj("id" to "r2", "type" to "reasoning", "content" to "思考二")))

        // 即使 cmd1 在思考二之后才 completed，其 orderSequence 必须锁定在首次开始时的位置
        val cmdDone = projection.accept(
            codex("item/completed", "item" to obj("id" to "cmd1", "type" to "commandExecution", "output" to "total 8", "status" to "completed")),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()

        val mcpStart = projection.accept(
            codex("item/started", "item" to obj("id" to "mcp1", "type" to "mcpToolCall", "tool" to "search_docs")),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        val mcpDone = projection.accept(
            codex("item/completed", "item" to obj("id" to "mcp1", "type" to "mcpToolCall", "result" to "matched")),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()

        projection.accept(codex("item/agentMessage/delta", "itemId" to "a1", "delta" to "最终回复"))
        projection.accept(codex("item/completed", "item" to obj("id" to "a1", "type" to "agentMessage", "text" to "最终回复")))
        projection.accept(codex("turn/completed", "turn" to obj("id" to "T-codex", "status" to "completed")))

        val r1Seq = requireNotNull(projection.rows.getValue("r1").orderSequence)
        val cmdSeq = requireNotNull(cmdDone.orderSequence)
        val r2Seq = requireNotNull(projection.rows.getValue("r2").orderSequence)
        val mcpSeq = requireNotNull(mcpDone.orderSequence)
        val answerSeq = requireNotNull(projection.rows.getValue("a1").orderSequence)

        assertEquals(cmdStart.orderSequence, cmdDone.orderSequence)
        assertEquals(mcpStart.orderSequence, mcpDone.orderSequence)
        assertEquals("commandExecution", cmdDone.toolName)
        assertEquals("total 8", cmdDone.output)
        assertTrue("r1($r1Seq) < cmd1($cmdSeq)", r1Seq < cmdSeq)
        assertTrue("cmd1($cmdSeq) < r2($r2Seq)", cmdSeq < r2Seq)
        assertTrue("r2($r2Seq) < mcp1($mcpSeq)", r2Seq < mcpSeq)
        assertTrue("mcp1($mcpSeq) < answer($answerSeq)", mcpSeq < answerSeq)
    }
}
