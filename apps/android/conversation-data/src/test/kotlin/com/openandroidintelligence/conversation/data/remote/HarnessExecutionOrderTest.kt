package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessExecutionOrderTest : ExecutionOrderFixture() {
    @Test
    fun `Harness单次assistant-stream内思考与工具块流式交错保持原始块序`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(obj("type" to "assistant-stream", "frame" to obj("type" to "start", "attemptId" to "att-mix", "turn" to 1)))
        emitFirstThoughtAndCall(projection)
        emitNextThoughtAndCall(projection)
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-mix",
                    "chunk" to obj("type" to "text-delta", "index" to 4, "text" to "综合结论"),
                ),
            ),
        )
        val row = projection.rows.values.single()
        assertEquals(4, row.timelineSteps.size)
        assertEquals("第一步思考", (row.timelineSteps[0] as ExecutionTimelineStep.ThinkingStep).text)
        assertEquals("tc-1", (row.timelineSteps[1] as ExecutionTimelineStep.ToolCallStep).stepId)
        assertEquals("第二步思考", (row.timelineSteps[2] as ExecutionTimelineStep.ThinkingStep).text)
        assertEquals("tc-2", (row.timelineSteps[3] as ExecutionTimelineStep.ToolCallStep).stepId)
        assertEquals(listOf(0, 1, 2, 3), row.timelineSteps.map { it.orderIndex })
        assertEquals("综合结论", row.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value })

        val endEvents = projection.accept(obj("type" to "assistant-stream", "frame" to obj("type" to "end", "attemptId" to "att-mix", "turn" to 1)))
        assertTrue(endEvents.any { it is VerifiedConversationEvent.TimelineTombstoned })
        assertTrue(projection.rows.isEmpty())
    }

    private fun emitFirstThoughtAndCall(projection: RemoteTimelineProjection) {
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-mix",
                    "chunk" to obj("type" to "reasoning-delta", "index" to 0, "text" to "第一步思考"),
                ),
            ),
        )
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-mix",
                    "chunk" to obj(
                        "type" to "tool-call-delta",
                        "index" to 1,
                        "id" to "tc-1",
                        "name" to "grep",
                        "delta" to "{\"pattern\":\"foo\"}",
                    ),
                ),
            ),
        )
    }

    private fun emitNextThoughtAndCall(projection: RemoteTimelineProjection) {
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-mix",
                    "chunk" to obj("type" to "reasoning-delta", "index" to 2, "text" to "第二步思考"),
                ),
            ),
        )
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-mix",
                    "chunk" to obj(
                        "type" to "tool-call-delta",
                        "index" to 3,
                        "id" to "tc-2",
                        "name" to "read_file",
                        "delta" to "{\"path\":\"a.kt\"}",
                    ),
                ),
            ),
        )
    }

    @Test
    fun `Harness历史消息内嵌thinking与tool_use块由独立tool_result回填且无重复行`() = runTest {
        val historyRecords = harnessEmbeddedHistory()
        val repo = historyRepository("harness", historyRecords)
        try {
            val page = repo.timeline(local, PageRequest())
            assertEquals("内嵌工具回填不应额外生成独立工具行", 2, page.messages.size)
            val assistant = page.messages[1]
            assertEquals("a-1", assistant.id)
            assertEquals(4, assistant.timelineSteps.size)

            val step0 = assistant.timelineSteps[0] as ExecutionTimelineStep.ThinkingStep
            val step1 = assistant.timelineSteps[1] as ExecutionTimelineStep.ToolCallStep
            val step2 = assistant.timelineSteps[2] as ExecutionTimelineStep.ThinkingStep
            val step3 = assistant.timelineSteps[3] as ExecutionTimelineStep.ToolCallStep
            assertEquals("先查日志文件", step0.text)
            assertEquals("tu-1", step1.step.stepId)
            assertEquals(NativeExecutionStatus.COMPLETED, step1.step.status)
            assertEquals("log ok", step1.step.output)
            assertEquals("再检查进程", step2.text)
            assertEquals("tu-2", step3.step.stepId)
            assertEquals(NativeExecutionStatus.COMPLETED, step3.step.status)
            assertEquals("ps ok", step3.step.output)
        } finally {
            repo.close()
        }
    }

    private fun harnessEmbeddedHistory() = listOf(
            durable(1, "turn/start", obj("turn" to 1), time = 1_000L),
            durable(
                2,
                "user/message",
                obj("message" to obj("id" to "u-1", "source" to obj("kind" to "user"), "content" to listOf(obj("type" to "text", "text" to "查一下日志")))),
                time = 1_000L,
            ),
            durable(
                3,
                "assistant/message",
                obj(
                    "message" to obj(
                        "id" to "a-1",
                        "content" to listOf(
                            obj("type" to "thinking", "thinking" to "先查日志文件"),
                            obj("type" to "tool_use", "id" to "tu-1", "name" to "read_file", "input" to obj("path" to "app.log")),
                            obj("type" to "thinking", "thinking" to "再检查进程"),
                            obj("type" to "tool_use", "id" to "tu-2", "name" to "bash", "input" to obj("command" to "ps")),
                            obj("type" to "text", "text" to "日志与进程均正常。"),
                        ),
                    ),
                ),
                time = 1_000L,
            ),
            durable(4, "tool/result", obj("callId" to "tu-1", "output" to "log ok"), time = 1_000L),
            durable(5, "tool/result", obj("callId" to "tu-2", "output" to "ps ok"), time = 1_000L),
            durable(6, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed")), time = 1_000L),
        )

    @Test
    fun `Harness历史独立事件即使时间戳相同也按seq顺序完整恢复思考与工具交错`() = runTest {
        val historyRecords = listOf(
            durable(1, "turn/start", obj("turn" to 1), time = 2_000L),
            durable(2, "user/message", obj("message" to obj("id" to "u-1", "source" to obj("kind" to "user"), "content" to listOf(obj("type" to "text", "text" to "排查问题")))), time = 2_000L),
            durable(3, "assistant/message", obj("message" to obj("id" to "a-t1", "content" to listOf(obj("type" to "thinking", "thinking" to "思考一")))), time = 2_000L),
            durable(4, "tool/call", obj("id" to "h-1", "name" to "read_file", "input" to obj("path" to "a.kt")), time = 2_000L),
            durable(5, "tool/result", obj("callId" to "h-1", "output" to "content-a"), time = 2_000L),
            durable(6, "assistant/message", obj("message" to obj("id" to "a-t2", "content" to listOf(obj("type" to "thinking", "thinking" to "思考二")))), time = 2_000L),
            durable(7, "tool/call", obj("id" to "h-2", "name" to "bash", "input" to obj("command" to "git status")), time = 2_000L),
            durable(8, "tool/result", obj("callId" to "h-2", "output" to "clean"), time = 2_000L),
            durable(9, "assistant/message", obj("message" to obj("id" to "a-final", "content" to listOf(obj("type" to "text", "text" to "排查完成")))), time = 2_000L),
            durable(10, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed")), time = 2_000L),
        )
        val repo = historyRepository("harness", historyRecords)
        try {
            val page = repo.timeline(local, PageRequest())
            assertEquals(
                listOf("u-1", "a-t1", "history-tool:h-1", "a-t2", "history-tool:h-2", "a-final"),
                page.messages.map { it.id },
            )
            val seqs = page.messages.mapNotNull { it.orderSequence }
            assertEquals(page.messages.size, seqs.size)
            assertTrue("历史消息 orderSequence 必须严格单调递增: $seqs", seqs.zipWithNext().all { (a, b) -> a < b })

            val tool1 = page.messages[2].timelineSteps.single() as ExecutionTimelineStep.ToolCallStep
            assertEquals("h-1", tool1.step.stepId)
            assertEquals(NativeExecutionStatus.COMPLETED, tool1.step.status)
            assertEquals("content-a", tool1.step.output)

            val tool2 = page.messages[4].timelineSteps.single() as ExecutionTimelineStep.ToolCallStep
            assertEquals("h-2", tool2.step.stepId)
            assertEquals(NativeExecutionStatus.COMPLETED, tool2.step.status)
            assertEquals("clean", tool2.step.output)
        } finally {
            repo.close()
        }
    }

    @Test
    fun `系统提示词脱敏后同步重算ThinkingStep与ToolCallStep的bodyOffset`() {
        val raw = "<system-reminder>内部上下文</system-reminder>前缀文本后缀文本"
        val offsetBeforeStrip = "<system-reminder>内部上下文</system-reminder>前缀文本".length
        val tool = NativeExecutionStep("t1", "ev1", "read_file", "{}", "ok", NativeExecutionStatus.COMPLETED)
        val message = TimelineMessage(
            id = "m-rebase",
            sender = "assistant",
            parts = listOf(MessagePart.Text(raw)),
            timestamp = 1_000L,
            conversationId = ConversationId(local),
            generationId = "g-1",
            reasoning = listOf(MessageReasoning("r1", "中间思考", offsetBeforeStrip, true)),
            executionSteps = listOf(tool),
            timelineSteps = listOf(
                ExecutionTimelineStep.ThinkingStep("r1", "中间思考", offsetBeforeStrip, true, 0),
                ExecutionTimelineStep.ToolCallStep(tool, offsetBeforeStrip, 1),
            ),
        )

        val projected = ContextInjectionFilter.projectMessage(message)
        assertNotNull(projected)
        val text = projected!!.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
        assertEquals("前缀文本后缀文本", text)
        assertFalse(text.contains("system-reminder"))
        assertEquals(4, projected.reasoning.single().bodyOffset)
        assertEquals(listOf(4, 4), projected.timelineSteps.map { it.bodyOffset })
    }

    @Test
    fun `Harness block-start与tool-call-delta共用块索引且tool_result后流式续传不覆盖已完成结果`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(obj("type" to "assistant-stream", "frame" to obj("type" to "start", "attemptId" to "att-dedup", "turn" to 1)))
        openToolWithArguments(projection)
        // 工具结果返回完成后，同一流继续推送第二段思考与最终正文
        projection.accept(durable(1, "tool/result", obj("callId" to "tc-dedup", "output" to "read ok")))
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-dedup",
                    "chunk" to obj("type" to "reasoning-delta", "index" to 1, "text" to "结合文件继续推理"),
                ),
            ),
        )
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-dedup",
                    "chunk" to obj("type" to "text-delta", "index" to 2, "text" to "结论已确认"),
                ),
            ),
        )

        val row = projection.rows.values.single()
        assertEquals("同一 index 与 id 绝不能生成重复工具块", 2, row.timelineSteps.size)
        val tool = row.timelineSteps[0] as ExecutionTimelineStep.ToolCallStep
        val thought = row.timelineSteps[1] as ExecutionTimelineStep.ThinkingStep
        assertEquals("tc-dedup", tool.step.stepId)
        assertEquals("read_file", tool.step.toolName)
        assertEquals("""{"path":"Main.kt"}""", tool.step.arguments)
        assertEquals("后续流式分片不得把已完成工具覆盖回 RUNNING", NativeExecutionStatus.COMPLETED, tool.step.status)
        assertEquals("read ok", tool.step.output)
        assertEquals("结合文件继续推理", thought.text)
    }

    private fun openToolWithArguments(projection: RemoteTimelineProjection) {
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-dedup",
                    "chunk" to obj("type" to "block-start", "index" to 0, "blockType" to "tool_use", "id" to "tc-dedup", "name" to "read_file"),
                ),
            ),
        )
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-dedup",
                    "chunk" to obj("type" to "tool-call-delta", "index" to 0, "id" to "tc-dedup", "delta" to "{\"path\":\"Main.kt\"}"),
                ),
            ),
        )
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-dedup",
                    "chunk" to obj("type" to "block-end", "index" to 0),
                ),
            ),
        )
    }

    @Test
    fun `Codex历史回放绑定同一turnId不拆段并严格保持思考与工具顺序`() = runTest {
        val historyRecords = listOf(
            codex("turn/started", "turn" to obj("id" to "T-hist-1")),
            codex("item/completed", "item" to obj("id" to "r1", "type" to "reasoning", "content" to "历史思考1")),
            codex("item/completed", "item" to obj("id" to "cmd1", "type" to "commandExecution", "command" to "ls", "output" to "ok", "status" to "completed")),
            codex("item/completed", "item" to obj("id" to "r2", "type" to "reasoning", "content" to "历史思考2")),
            codex("item/completed", "item" to obj("id" to "a1", "type" to "agentMessage", "text" to "历史回复")),
            codex("turn/completed", "turn" to obj("id" to "T-hist-1", "status" to "completed")),
        )
        val repo = historyRepository("codex", historyRecords)
        try {
            val page = repo.timeline(local, PageRequest())
            assertEquals(listOf("r1", "history-tool:cmd1", "r2", "a1"), page.messages.map { it.id })
            assertEquals(
                "同回合全部历史条目必须绑定相同 generationId",
                listOf("T-hist-1", "T-hist-1", "T-hist-1", "T-hist-1"),
                page.messages.map { it.generationId },
            )
            val seqs = page.messages.mapNotNull { it.orderSequence }
            assertTrue("Codex 历史顺序号必须严格单调递增: $seqs", seqs.zipWithNext().all { (a, b) -> a < b })
        } finally {
            repo.close()
        }
    }

    @Test
    fun `ACP历史回放结束后收口未完工具且不污染后续实时流与catchUp补帧`() = runTest {
        val historyRecords = listOf(
            acp("user_message_chunk", "旧问题", listOf("messageId" to "u-old")),
            acp("agent_thought_chunk", "旧思考"),
            acp("tool_call", extra = listOf("toolCallId" to "old-call", "title" to "stale_tool")),
        )
        val projection = RemoteTimelineProjection(local)
        historyRecords.forEach { projection.accept(it, history = true) }
        projection.finishHistoricalReplay()

        val histAssistant = projection.rows.values.single { it.sender == "assistant" }
        val histTool = histAssistant.timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().single()
        assertEquals("历史回放结束后末轮未完成工具应收敛为 UNKNOWN", NativeExecutionStatus.UNKNOWN, histTool.step.status)

        // 历史后新来一轮仅靠 catchUp 补帧的实时结束事件：绝不能被旧历史标记跳过，也不能拼入历史行
        projection.accept(
            acp(
                "prompt_completed",
                extra = listOf(
                    "stopReason" to "end_turn",
                    "catchUp" to listOf(
                        acp("agent_thought_chunk", "实时补帧思考"),
                        acp("tool_call", extra = listOf("toolCallId" to "live-c1", "title" to "live_tool")),
                        acp("tool_call_update", extra = listOf("toolCallId" to "live-c1", "status" to "completed", "rawOutput" to "live-ok")),
                        acp("agent_message_chunk", "实时补帧答复"),
                    ),
                ),
            ),
        )

        val assistants = projection.rows.values.filter { it.sender == "assistant" }
        assertEquals("历史助手消息与实时补帧助手消息必须隔离为两行", 2, assistants.size)
        val liveAssistant = assistants.last()
        assertEquals("实时补帧答复", liveAssistant.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value })
        assertEquals(2, liveAssistant.timelineSteps.size)
        assertEquals("实时补帧思考", (liveAssistant.timelineSteps[0] as ExecutionTimelineStep.ThinkingStep).text)
        assertEquals("live-c1", (liveAssistant.timelineSteps[1] as ExecutionTimelineStep.ToolCallStep).stepId)
    }

    @Test
    fun `实时流工具与后续持久化assistant_message单调顺序号不倒挂`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(obj("type" to "assistant-stream", "frame" to obj("type" to "start", "attemptId" to "att-ord", "turn" to 1)))
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-ord",
                    "chunk" to obj("type" to "reasoning-delta", "index" to 0, "text" to "思考一"),
                ),
            ),
        )
        val toolCall = projection.accept(durable(1, "tool/call", obj("id" to "c-ord", "name" to "bash")))
            .filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        projection.accept(durable(2, "tool/result", obj("callId" to "c-ord", "output" to "ok")))
        projection.accept(
            durable(
                3,
                "assistant/message",
                obj("message" to obj("id" to "a-after-tool", "content" to listOf(obj("type" to "text", "text" to "最终回复")))),
            ),
        )
        val toolSeq = requireNotNull(toolCall.orderSequence)
        val answerSeq = requireNotNull(projection.rows.getValue("a-after-tool").orderSequence)
        assertTrue("后续持久化助手回复的顺序号($answerSeq)必须严格大于先前实时工具($toolSeq)", answerSeq > toolSeq)
    }

    @Test
    fun `独立历史tool_call先于含内嵌tool_use的assistant_message到达时回收临时history_tool行并升级真实sourceMessageId`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(durable(1, "turn/start", obj("turn" to 1)), history = true)
        projection.accept(durable(2, "tool/call", obj("id" to "tu-claim", "name" to "read_file", "input" to obj("path" to "a.kt"))), history = true)
        projection.accept(durable(3, "tool/result", obj("callId" to "tu-claim", "output" to "ok-claim")), history = true)
        assertTrue("先到的独立历史工具应暂存临时行", "history-tool:tu-claim" in projection.rows)

        val claimEvents = projection.accept(
            durable(
                4,
                "assistant/message",
                obj(
                    "message" to obj(
                        "id" to "a-real",
                        "content" to listOf(
                            obj("type" to "thinking", "thinking" to "先看文件"),
                            obj("type" to "tool_use", "id" to "tu-claim", "name" to "read_file", "input" to obj("path" to "a.kt")),
                            obj("type" to "text", "text" to "已核对完毕"),
                        ),
                    ),
                ),
            ),
            history = true,
        )

        assertFalse("正式消息认领内嵌工具后必须移除临时 history-tool 行", "history-tool:tu-claim" in projection.rows)
        assertTrue(
            "认领时应发出临时行 Tombstone 事件",
            claimEvents.any { it is VerifiedConversationEvent.TimelineTombstoned && it.messageId == "history-tool:tu-claim" },
        )
        val realRow = projection.rows.getValue("a-real")
        val claimedTool = realRow.timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().single().step
        assertEquals("a-real", claimedTool.sourceMessageId)
        assertEquals(NativeExecutionStatus.COMPLETED, claimedTool.status)
        assertEquals("ok-claim", claimedTool.output)
    }
}
