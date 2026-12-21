package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ToolResultPairingTest : ExecutionOrderFixture() {
    @Test
    fun `AssistantContent默认块索引碰撞时不同callId与正文分片互不串写且空对象占位不拼出非法JSON`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(obj("type" to "assistant-stream", "frame" to obj("type" to "start", "attemptId" to "att-collision", "turn" to 1)))
        openDefaultToolIndex(projection)
        // 第二个调用仅携带明确 callId，与前一个索引或正文无关。
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-collision",
                    "chunk" to obj("type" to "tool-call-delta", "id" to "c-second", "name" to "bash", "delta" to "{\"cmd\":\"ls\"}"),
                ),
            ),
        )
        // 同默认 index "0" 的正文分片不得拼入工具 arguments
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-collision",
                    "chunk" to obj("type" to "text-delta", "text" to "独立正文内容"),
                ),
            ),
        )

        val row = projection.rows.values.single()
        val tools = row.timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().map { it.step }
        assertEquals(listOf("c-first", "c-second"), tools.map { it.stepId })
        assertEquals("""{"path":"a.kt"}""", tools[0].arguments)
        assertEquals("""{"cmd":"ls"}""", tools[1].arguments)
        assertEquals("独立正文内容", row.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value })
    }

    private fun openDefaultToolIndex(projection: RemoteTimelineProjection) {
        // block-start 带默认空对象 input: {}，随后分片不带 callId 连续增量
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-collision",
                    "chunk" to obj("type" to "block-start", "blockType" to "tool_use", "index" to 0, "id" to "c-first", "name" to "read_file", "input" to obj()),
                ),
            ),
        )
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-collision",
                    "chunk" to obj("type" to "tool-call-delta", "index" to 0, "delta" to "{\"path\":\""),
                ),
            ),
        )
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-collision",
                    "chunk" to obj("type" to "tool-call-delta", "index" to 0, "delta" to "a.kt\"}"),
                ),
            ),
        )
    }

    @Test
    fun `Codex流式思考在item_completed重建快照时保留原stepId不突变`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(codex("turn/started", "turn" to obj("id" to "T-key")))
        projection.accept(codex("item/started", "item" to obj("id" to "r-key", "type" to "reasoning")))
        projection.accept(codex("item/reasoning/summaryTextDelta", "itemId" to "r-key", "summaryIndex" to 0, "delta" to "流式摘要"))
        val streamingStepId = (projection.rows.getValue("r-key").timelineSteps.single() as ExecutionTimelineStep.ThinkingStep).stepId
        assertEquals("summary:0", streamingStepId)

        projection.accept(codex("item/completed", "item" to obj("id" to "r-key", "type" to "reasoning", "summary" to listOf("流式摘要完整版"))))
        val completedStep = projection.rows.getValue("r-key").timelineSteps.single() as ExecutionTimelineStep.ThinkingStep
        assertEquals("完成快照必须继承流式阶段的首个思考块 key", streamingStepId, completedStep.stepId)
        assertEquals("流式摘要完整版", completedStep.text)
        assertTrue(completedStep.complete)
    }

    @Test
    fun `历史turn_end收敛遗留RUNNING工具时同步返回TimelineUpsert事件`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(durable(1, "turn/start", obj("turn" to 9)), history = true)
        projection.accept(durable(2, "tool/call", obj("id" to "h-unsettled", "name" to "bash")), history = true)
        val endEvents = projection.accept(
            durable(3, "turn/end", obj("turn" to 9, "reason" to obj("kind" to "completed"))),
            history = true,
        )
        val upserted = endEvents.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        assertEquals("history-tool:h-unsettled", upserted.id)
        assertEquals(NativeExecutionStatus.UNKNOWN, upserted.executionSteps.single().status)
    }

    @Test
    fun `乱序裸tool_result先于tool_call到达时按callId缓冲合并且绝不产生孤立tool卡`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(durable(1, "turn/start", obj("turn" to 1)))

        // 1. 裸结果先于调用到达（且携带空字符串 callId 与真实 toolCallId）：绝不生成孤立 [tool] 卡
        val earlyResultEvents = projection.accept(
            durable(2, "tool/result", obj("callId" to "", "toolCallId" to "call-ooo-1", "output" to "early-ok")),
        )
        assertTrue("裸结果先到时不得发出孤立事件", earlyResultEvents.isEmpty())
        assertTrue("裸结果先到时不得在时间线造孤立行", projection.rows.isEmpty())

        // 2. 随后对应 tool/call 到达：自动合并先前缓冲结果，单卡即达 COMPLETED
        val callEvents = projection.accept(
            durable(3, "tool/call", obj("callId" to "call-ooo-1", "name" to "read_file", "arguments" to """{"path":"a.kt"}""")),
        )
        val mergedStep = callEvents.filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals("call-ooo-1", mergedStep.stepId)
        assertEquals("read_file", mergedStep.toolName)
        assertEquals("""{"path":"a.kt"}""", mergedStep.arguments)
        assertEquals("early-ok", mergedStep.output)
        assertEquals(NativeExecutionStatus.COMPLETED, mergedStep.status)

        // 3. 完全无主的孤立裸结果（无论带未匹配 callId 还是缺失 callId 且无工具名）：绝不生成孤立 [tool] 卡片
        assertTrue(
            projection.accept(durable(4, "tool/result", obj("callId" to "ghost-call-99", "output" to "orphan"))).isEmpty(),
        )
        assertTrue(
            projection.accept(durable(5, "tool/result", obj("toolName" to "tool", "output" to ""))).isEmpty(),
        )
        assertTrue("孤立结果绝不写入时间线行", projection.rows.isEmpty())
    }

    @Test
    fun `流式block_start无真实ID后经tool_call_delta重绑真实callId并与tool_result单卡配对`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(obj("type" to "assistant-stream", "frame" to obj("type" to "start", "attemptId" to "att-rebind", "turn" to 1)))
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-rebind",
                    "chunk" to obj("type" to "block-start", "index" to 0, "blockType" to "tool_use", "name" to "grep"),
                ),
            ),
        )
        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "att-rebind",
                    "chunk" to obj("type" to "tool-call-delta", "index" to 0, "callId" to "real-call-77", "delta" to """{"q":"TODO"}"""),
                ),
            ),
        )
        val resultEvents = projection.accept(
            durable(10, "tool/result", obj("callId" to "real-call-77", "output" to "3 matches")),
        )
        // 已更新原宿主流式行，不再补发重复 ExecutionStepsUpdated
        assertTrue(resultEvents.filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().isEmpty())
        val row = projection.rows.getValue("remote-stream:att-rebind")
        val steps = row.timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().map { it.step }
        assertEquals("重绑后必须只保留单张卡片", 1, steps.size)
        assertEquals("real-call-77", steps.single().stepId)
        assertEquals("grep", steps.single().toolName)
        assertEquals("""{"q":"TODO"}""", steps.single().arguments)
        assertEquals("3 matches", steps.single().output)
        assertEquals(NativeExecutionStatus.COMPLETED, steps.single().status)
    }

    @Test
    fun `Codex的functionCall按call_id配对且增量outputDelta与MCP格式及隐藏条目过滤均生效`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(codex("turn/started", "turn" to obj("id" to "T-pair")))

        verifyHiddenCodexTools(projection)

        // 2. functionCall + functionCallOutput 通过 call_id（而非 item.id）配对
        val fcStart = projection.accept(
            codex("item/started", "item" to obj("id" to "item-fc-1", "type" to "functionCall", "call_id" to "fc_call_9", "name" to "search", "arguments" to """{"q":"kotlin"}""")),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals("fc_call_9", fcStart.stepId)
        val fcDone = projection.accept(
            codex("item/completed", "item" to obj("id" to "item-fco-2", "type" to "functionCallOutput", "call_id" to "fc_call_9", "output" to "found 5")),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals("fc_call_9", fcDone.stepId)
        assertEquals("search", fcDone.toolName)
        assertEquals("found 5", fcDone.output)
        assertEquals(NativeExecutionStatus.COMPLETED, fcDone.status)

        // 3. commandExecution 增量 outputDelta 累计输出 + MCP server/tool 名称 + contentItems 文本提取
        projection.accept(codex("item/started", "item" to obj("id" to "cmd-delta", "type" to "commandExecution", "command" to "echo hi")))
        val deltaStep = projection.accept(
            codex("item/commandExecution/outputDelta", "itemId" to "cmd-delta", "delta" to "line1\n"),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals("line1\n", deltaStep.output)
        val deltaStep2 = projection.accept(
            codex("item/commandExecution/outputDelta", "itemId" to "cmd-delta", "delta" to "line2"),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals("line1\nline2", deltaStep2.output)

        val mcpDone = projection.accept(
            codex(
                "item/completed",
                "item" to obj(
                    "id" to "mcp-ci",
                    "type" to "mcpToolCall",
                    "server" to "github",
                    "tool" to "list_issues",
                    "contentItems" to listOf(obj("type" to "text", "text" to "Issue #250")),
                ),
            ),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals("github: list_issues", mcpDone.toolName)
        assertEquals("Issue #250", mcpDone.output)
    }

    private fun verifyHiddenCodexTools(projection: RemoteTimelineProjection) {
        // 1. hookPrompt / contextCompaction 隐藏条目不得生成消息或工具卡
        assertTrue(
            projection.accept(codex("item/completed", "item" to obj("id" to "hp-1", "type" to "hookPrompt", "text" to "internal hook"))).isEmpty(),
        )
        assertTrue(
            projection.accept(codex("item/completed", "item" to obj("id" to "cc-1", "type" to "contextCompaction", "text" to "compacted"))).isEmpty(),
        )
    }

    @Test
    fun `ACP在已有正文轮次仍通过catchUp回放tool_call_update并支持跨轮回写与去孤立卡`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("acp-req-1")

        // 1. 孤立裸 tool_call_update 无调用定义时不得创建孤立 [tool] 卡
        assertTrue(
            projection.accept(
                acp("tool_call_update", extra = listOf("toolCallId" to "ghost-acp", "status" to "completed")),
            ).isEmpty(),
        )
        assertTrue(projection.rows.isEmpty())

        // 2. 本轮先有正文 + tool_call（in_progress），导致 acpTurnHadContent = true
        projection.accept(acp("agent_message_chunk", content = "正在查询"))
        projection.accept(
            acp(
                "tool_call",
                extra = listOf("toolCallId" to "acp-tc-1", "title" to "fetch_logs", "rawInput" to obj("limit" to 20), "status" to "in_progress"),
            ),
        )
        val firstRowId = projection.rows.keys.single()

        completeAcpToolFromCatchUp(projection)
        val firstRow = projection.rows.getValue(firstRowId)
        val step1 = firstRow.executionSteps.single()
        assertEquals("acp-tc-1", step1.stepId)
        assertEquals("fetch_logs", step1.toolName)
        assertEquals("log line ok", step1.output)
        assertEquals(NativeExecutionStatus.COMPLETED, step1.status)

        // 4. 跨轮迟到 tool_call_update（命中上一轮的 acp-tc-1）：必须回写原消息行而不是在新轮创建重复卡
        projection.beginTurn("acp-req-2")
        projection.accept(acp("agent_message_chunk", content = "第二轮正文"))
        projection.accept(
            acp(
                "tool_call_update",
                extra = listOf("toolCallId" to "acp-tc-1", "status" to "completed", "rawOutput" to "late-enriched"),
            ),
        )
        assertEquals(2, projection.rows.size)
        val secondRow = projection.rows.values.last()
        assertTrue("跨轮迟到更新不得污染新轮工具列表", secondRow.executionSteps.isEmpty())
        assertEquals("late-enriched", projection.rows.getValue(firstRowId).executionSteps.single().output)
    }

    private fun completeAcpToolFromCatchUp(projection: RemoteTimelineProjection) {
        // 3. prompt_completed 携带 catchUp 中的 tool_call_update（带嵌套 ToolCallContent）：必须回放完成而非标 UNKNOWN
        projection.accept(
            acp(
                "prompt_completed",
                extra = listOf(
                    "stopReason" to "end_turn",
                    "catchUp" to listOf(
                        acp(
                            "tool_call_update",
                            extra = listOf(
                                "toolCallId" to "acp-tc-1",
                                "status" to "completed",
                                "content" to listOf(
                                    obj("type" to "content", "content" to obj("type" to "text", "text" to "log line ok")),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `OpenAI与Hermes风格tool_calls数组和role_tool消息精确配对并隐藏内部tool行`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(
            durable(
                1,
                "assistant/message",
                obj(
                    "turnId" to "turn-hermes",
                    "message" to obj(
                        "id" to "msg-hermes-asst",
                        "role" to "assistant",
                        "content" to listOf(obj("type" to "text", "text" to "先查一下目录")),
                        "tool_calls" to listOf(
                            obj(
                                "id" to "call_hermes_1",
                                "type" to "function",
                                "function" to obj("name" to "shell", "arguments" to """{"cmd":"pwd"}"""),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val toolResultEvents = projection.accept(
            durable(
                2,
                "user/message",
                obj(
                    "turnId" to "turn-hermes",
                    "message" to obj(
                        "id" to "msg-hermes-tool-res",
                        "role" to "tool",
                        "tool_call_id" to "call_hermes_1",
                        "content" to "/workspace/project",
                    ),
                ),
            ),
        )
        assertFalse("role=tool 内部结果行绝不能上屏", "msg-hermes-tool-res" in projection.rows)
        val updatedRow = projection.rows.getValue("msg-hermes-asst")
        val step = updatedRow.executionSteps.single()
        assertEquals("call_hermes_1", step.stepId)
        assertEquals("shell", step.toolName)
        assertEquals("""{"cmd":"pwd"}""", step.arguments)
        assertEquals("/workspace/project", step.output)
        assertEquals(NativeExecutionStatus.COMPLETED, step.status)
        assertEquals(1, toolResultEvents.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().size)
    }
}
