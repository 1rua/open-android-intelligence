package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ToolOutputProjectionTest : ExecutionOrderFixture() {
    @Test
    fun `ACP进行中预览内容不误判完成且Codex拒绝态判失败及MCP结果与stdout_data提取准确`() {
        val projection = RemoteTimelineProjection(local)

        verifyAcpToolPreview(projection)

        verifyRejectedCodexTools(projection)

        projection.accept(durable(20, "tool/call", obj("callId" to "call-data-1", "name" to "fetch")))
        val dataResult = projection.accept(
            durable(21, "tool/result", obj("callId" to "call-data-1", "data" to "payload-from-data")),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals("payload-from-data", dataResult.output)
        assertEquals(NativeExecutionStatus.COMPLETED, dataResult.status)

        projection.accept(durable(22, "tool/call", obj("callId" to "call-std-1", "name" to "run")))
        val stdResult = projection.accept(
            durable(23, "tool/result", obj("callId" to "call-std-1", "stdout" to "out-1", "stderr" to "err-1")),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals("out-1\nerr-1", stdResult.output)
        assertEquals(NativeExecutionStatus.COMPLETED, stdResult.status)

        // 3. 已终态工具收到迟到 outputDelta 必须跳过，不能重复追加污染最终输出
        val duplicateDeltaEvents = projection.accept(
            codex("item/commandExecution/outputDelta", "itemId" to "cmd-declined", "delta" to "late-noise"),
        )
        assertTrue("终态步骤不得追加迟到增量输出", duplicateDeltaEvents.isEmpty())
    }

    private fun verifyAcpToolPreview(projection: RemoteTimelineProjection) {
        // 1. ACP tool_call 显式 status=in_progress 且携带预览 content：必须保持 RUNNING，待 completed 才转终态
        projection.beginTurn("acp-inprogress-req")
        projection.accept(
            acp(
                "tool_call",
                extra = listOf(
                    "toolCallId" to "acp-preview-1",
                    "title" to "apply_patch",
                    "status" to "in_progress",
                    "content" to listOf(obj("type" to "content", "content" to obj("type" to "text", "text" to "preview diff"))),
                ),
            ),
        )
        val rowId = projection.rows.keys.single()
        val runningStep = projection.rows.getValue(rowId).executionSteps.single()
        assertEquals(NativeExecutionStatus.RUNNING, runningStep.status)
        assertEquals("preview diff", runningStep.output)

        projection.accept(
            acp(
                "tool_call_update",
                extra = listOf(
                    "toolCallId" to "acp-preview-1",
                    "status" to "completed",
                    "rawOutput" to "patched 1 file",
                ),
            ),
        )
        val doneStep = projection.rows.getValue(rowId).executionSteps.single()
        assertEquals(NativeExecutionStatus.COMPLETED, doneStep.status)
        assertEquals("patched 1 file", doneStep.output)
    }

    private fun verifyRejectedCodexTools(projection: RemoteTimelineProjection) {
        // 2. Codex declined 判 FAILED；MCP result:{content:[{type:text}]} 提取纯文本；tool/result 支持 data 与 stdout+stderr
        val declinedStep = projection.accept(
            codex(
                "item/completed",
                "item" to obj(
                    "id" to "cmd-declined",
                    "type" to "commandExecution",
                    "command" to "rm -rf /",
                    "status" to "declined",
                    "stderr" to "user declined",
                ),
            ),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals(NativeExecutionStatus.FAILED, declinedStep.status)
        assertEquals("user declined", declinedStep.output)

        val mcpEnvelopeStep = projection.accept(
            codex(
                "item/completed",
                "item" to obj(
                    "id" to "mcp-env-1",
                    "type" to "mcpToolCall",
                    "server" to "docs",
                    "tool" to "search",
                    "result" to obj("content" to listOf(obj("type" to "text", "text" to "Found spec"))),
                ),
            ),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals("docs: search", mcpEnvelopeStep.toolName)
        assertEquals("Found spec", mcpEnvelopeStep.output)
    }

    @Test
    fun `Codex的item_completed_functionCall保持运行态待functionCallOutput配对且无结果回合收敛为UNKNOWN`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(codex("turn/started", "turn" to obj("id" to "T-fc")), history = true)

        verifyOpenFunctionCall(projection)

        // 2. 随后同 call_id 的 functionCallOutput 到达 -> 才转为 COMPLETED 并写入输出
        projection.accept(
            codex(
                "item/completed",
                "turnId" to "T-fc",
                "item" to obj(
                    "id" to "item-fco-1",
                    "type" to "functionCallOutput",
                    "call_id" to "call_fc_pair_1",
                    "output" to "plugins { id(\"android\") }",
                ),
            ),
            history = true,
        )
        val pairedRow = projection.rows.getValue("history-tool:call_fc_pair_1")
        assertEquals(NativeExecutionStatus.COMPLETED, pairedRow.executionSteps.single().status)
        assertEquals("plugins { id(\"android\") }", pairedRow.executionSteps.single().output)

        // 3. 另一条 functionCall 同样以 item/completed 到达但直到回合结束都无 functionCallOutput -> 收敛为 UNKNOWN（未返回结果）
        projection.accept(
            codex(
                "item/completed",
                "turnId" to "T-fc",
                "item" to obj(
                    "id" to "item-fc-call-2",
                    "type" to "functionCall",
                    "call_id" to "call_fc_missing_2",
                    "name" to "search_docs",
                    "arguments" to """{"q":"compose"}""",
                ),
            ),
            history = true,
        )
        assertEquals(NativeExecutionStatus.RUNNING, projection.rows.getValue("history-tool:call_fc_missing_2").executionSteps.single().status)
        projection.accept(codex("turn/completed", "turn" to obj("id" to "T-fc", "status" to "completed")), history = true)
        val missingRow = projection.rows.getValue("history-tool:call_fc_missing_2")
        assertEquals(NativeExecutionStatus.UNKNOWN, missingRow.executionSteps.single().status)
    }

    private fun verifyOpenFunctionCall(projection: RemoteTimelineProjection) {
        // 1. item/completed(functionCall) 仅表示参数生成完成，未含输出时必须保持 RUNNING 而非 COMPLETED
        projection.accept(
            codex(
                "item/completed",
                "turnId" to "T-fc",
                "item" to obj(
                    "id" to "item-fc-call-1",
                    "type" to "functionCall",
                    "call_id" to "call_fc_pair_1",
                    "name" to "read_file",
                    "arguments" to """{"path":"build.gradle.kts"}""",
                ),
            ),
            history = true,
        )
        val runningRow = projection.rows.getValue("history-tool:call_fc_pair_1")
        assertEquals(NativeExecutionStatus.RUNNING, runningRow.executionSteps.single().status)
    }

    @Test
    fun `活跃运行中回合刷新历史或接收含流式snapshot时不得误将工具标为UNKNOWN`() = runTest {
        // 1. snapshot 帧包含进行中回合与活跃 assistantStream：已结束的旧回合标 UNKNOWN，活跃回合保持 RUNNING
        val projection = RemoteTimelineProjection(local)
        projection.accept(
            obj(
                "type" to "snapshot",
                "records" to listOf(
                    durable(1, "turn/start", obj("turn" to 1)),
                    durable(2, "tool/call", obj("callId" to "old-unfinished", "name" to "bash")),
                    durable(3, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed"))),
                    durable(4, "turn/start", obj("turn" to 2)),
                    durable(5, "tool/call", obj("callId" to "live-active-call", "name" to "read_file")),
                ),
                "assistantStream" to obj(
                    "entries" to listOf(
                        obj("attemptId" to "att-live", "turn" to 2, "content" to listOf(obj("type" to "text", "text" to "执行中"))),
                    ),
                ),
            ),
            history = true,
        )
        assertEquals(
            "已结束历史回合缺失结果应收敛为 UNKNOWN",
            NativeExecutionStatus.UNKNOWN,
            projection.rows.getValue("history-tool:old-unfinished").executionSteps.single().status,
        )
        assertEquals(
            "活跃运行中回合的工具不得在刷新快照时误标 UNKNOWN",
            NativeExecutionStatus.RUNNING,
            projection.rows.getValue("history-tool:live-active-call").executionSteps.single().status,
        )

        // 2. RemoteConversationRepository.loadTimeline 透传 result.activeGenerationId 跳过活跃回合收尾
        val activeTurnRecords = listOf(
            durable(10, "turn/start", obj("turn" to 7)),
            durable(11, "tool/call", obj("callId" to "repo-active-call", "name" to "grep")),
        )
        val repo = historyRepository("harness", activeTurnRecords, activeGenerationId = "7", activityKnown = true)
        val page = repo.timeline(local, PageRequest())
        val step = page.messages.single { it.id == "history-tool:repo-active-call" }.executionSteps.single()
        assertEquals("loadTimeline 活跃回合工具必须保持 RUNNING", NativeExecutionStatus.RUNNING, step.status)
    }

    @Test
    fun `function_response顶层消息回写工具且隐藏气泡且assistantSnapshot跨消息tool_result不重复插卡且实时tool_calls标LIVE`() {
        val projection = RemoteTimelineProjection(local)

        verifyLiveToolCall(projection)

        // 2. sender="user" 且 messageType="function_response" 的顶层工具结果：必须回写原工具卡且隐藏自身气泡
        val frEvents = projection.accept(
            durable(
                2,
                "user/message",
                obj(
                    "turnId" to "turn-fr",
                    "message" to obj(
                        "id" to "msg-fr-hidden",
                        "role" to "user",
                        "messageType" to "function_response",
                        "tool_call_id" to "call-fr-1",
                        "content" to "lookup-ok",
                    ),
                ),
            ),
        )
        assertFalse("function_response 消息绝不能上屏", "msg-fr-hidden" in projection.rows)
        val updatedFrStep = projection.rows.getValue("msg-asst-fr").executionSteps.single()
        assertEquals("lookup-ok", updatedFrStep.output)
        assertEquals(NativeExecutionStatus.COMPLETED, updatedFrStep.status)
        assertEquals(1, frEvents.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().count { it.message.id == "msg-asst-fr" })

        verifySnapshotToolResult(projection)
    }

    private fun verifyLiveToolCall(projection: RemoteTimelineProjection) {
        // 1. 实时非流式 assistant/message 携带 tool_calls -> presentationOrigin 必须为 LIVE（不抑制工具卡入场动效）
        val callEvents = projection.accept(
            durable(
                1,
                "assistant/message",
                obj(
                    "turnId" to "turn-fr",
                    "message" to obj(
                        "id" to "msg-asst-fr",
                        "role" to "assistant",
                        "content" to listOf(obj("type" to "text", "text" to "调用工具")),
                        "tool_calls" to listOf(
                            obj(
                                "id" to "call-fr-1",
                                "type" to "function",
                                "function" to obj("name" to "lookup", "arguments" to """{"k":"v"}"""),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val liveCallUpsert = callEvents.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()
        assertEquals(
            "实时非流式带工具调用消息必须标记 LIVE",
            com.openandroidintelligence.conversation.model.StreamPresentationOrigin.LIVE,
            liveCallUpsert.presentationOrigin,
        )
    }

    private fun verifySnapshotToolResult(projection: RemoteTimelineProjection) {
        // 3. assistantSnapshot 中出现归属前一条消息（msg-prev-tool）的 tool_result：回写原宿主行，不得在当前快照行重复造卡
        projection.accept(
            obj(
                "type" to "snapshot",
                "records" to listOf(
                    durable(
                        10,
                        "assistant/message",
                        obj(
                            "turnId" to "turn-snap",
                            "message" to obj(
                                "id" to "msg-prev-tool",
                                "role" to "assistant",
                                "content" to listOf(
                                    obj("type" to "tool_use", "id" to "call-prev-1", "name" to "read_file", "input" to obj("path" to "a.kt")),
                                ),
                            ),
                        ),
                    ),
                ),
                "assistantStream" to obj(
                    "entries" to listOf(
                        obj(
                            "attemptId" to "att-cross",
                            "turn" to "turn-snap",
                            "content" to listOf(
                                obj("type" to "tool_result", "tool_use_id" to "call-prev-1", "output" to "prev-file-data"),
                                obj("type" to "text", "text" to "根据读取结果继续"),
                            ),
                        ),
                    ),
                ),
            ),
            history = true,
        )
        val prevRow = projection.rows.getValue("msg-prev-tool")
        assertEquals("prev-file-data", prevRow.executionSteps.single().output)
        assertEquals(NativeExecutionStatus.COMPLETED, prevRow.executionSteps.single().status)
        val snapStreamRow = projection.rows.getValue("remote-stream:att-cross")
        assertTrue("跨消息 tool_result 不得在当前 assistantSnapshot 行重复插卡", snapStreamRow.executionSteps.isEmpty())
    }

    @Test
    fun `Codex持久化tool_result从message_content的tool-result块提取配对ID与输出覆盖无外层和带外层callId形态`() = runTest {
        val historyRecords = nestedResults() + outerResults() + multipleResults()

        val repo = historyRepository("codex", historyRecords, activityKnown = true)
        try {
            val firstPage = repo.timeline(local, PageRequest())
            val refreshedPage = repo.timeline(local, PageRequest())
            for (page in listOf(firstPage, refreshedPage)) {
                val byId = page.messages.associateBy { it.id }
                val step1 = byId.getValue("history-tool:codex-cmd-1").executionSteps.single()
                assertEquals(NativeExecutionStatus.COMPLETED, step1.status)
                assertEquals("total 12\nREADME.md", step1.output)

                val step2 = byId.getValue("history-tool:codex-cmd-2").executionSteps.single()
                assertEquals(NativeExecutionStatus.COMPLETED, step2.status)
                assertEquals("nothing to commit", step2.output)

                val step3 = byId.getValue("history-tool:codex-cmd-3").executionSteps.single()
                assertEquals(NativeExecutionStatus.COMPLETED, step3.status)
                assertEquals("file-a", step3.output)

                val step4 = byId.getValue("history-tool:codex-cmd-4").executionSteps.single()
                assertEquals(NativeExecutionStatus.FAILED, step4.status)
                assertEquals("not found", step4.output)
            }
        } finally {
            repo.close()
        }
    }

    private fun nestedResults() = listOf(
            durable(1, "turn/start", obj("turn" to 1), time = 1_000L),
            durable(
                2,
                "tool/call",
                obj("turn" to 1, "callId" to "codex-cmd-1", "name" to "commandExecution", "command" to "ls -la"),
                time = 1_000L,
            ),
            // 形态 A：外层 data 不带 callId，toolCallId 与输出均在 data.message.content 的 tool-result 块内
            durable(
                3,
                "tool/result",
                obj(
                    "turn" to 1,
                    "message" to obj(
                        "role" to "tool",
                        "content" to listOf(
                            obj(
                                "type" to "tool-result",
                                "toolCallId" to "codex-cmd-1",
                                "toolName" to "commandExecution",
                                "output" to "total 12\nREADME.md",
                            ),
                        ),
                    ),
                ),
                time = 1_010L,
            ),
    )

    private fun outerResults() = listOf(
            durable(
                4,
                "tool/call",
                obj("turn" to 1, "callId" to "codex-cmd-2", "name" to "commandExecution", "command" to "git status"),
                time = 1_020L,
            ),
            // 形态 B：外层 data 额外带 callId，但实际输出在 data.message.content 的 tool-result 块内
            durable(
                5,
                "tool/result",
                obj(
                    "turn" to 1,
                    "callId" to "codex-cmd-2",
                    "message" to obj(
                        "role" to "tool",
                        "content" to listOf(
                            obj(
                                "type" to "tool-result",
                                "toolCallId" to "codex-cmd-2",
                                "output" to obj("type" to "text", "value" to "nothing to commit"),
                            ),
                        ),
                    ),
                ),
                time = 1_030L,
            ),
    )

    private fun multipleResults() = listOf(
            durable(
                6,
                "tool/call",
                obj("turn" to 1, "callId" to "codex-cmd-3", "name" to "read_file", "arguments" to """{"path":"a.kt"}"""),
                time = 1_040L,
            ),
            durable(
                7,
                "tool/call",
                obj("turn" to 1, "callId" to "codex-cmd-4", "name" to "read_file", "arguments" to """{"path":"b.kt"}"""),
                time = 1_045L,
            ),
            // 形态 C：单条持久化消息携带多个 tool_result / tool-result 块
            durable(
                8,
                "tool/result",
                obj(
                    "turn" to 1,
                    "message" to obj(
                        "role" to "tool",
                        "content" to listOf(
                            obj("type" to "tool-result", "toolCallId" to "codex-cmd-3", "content" to listOf(obj("type" to "text", "text" to "file-a"))),
                            obj("type" to "tool_result", "tool_use_id" to "codex-cmd-4", "isError" to true, "output" to "not found"),
                        ),
                    ),
                ),
                time = 1_050L,
            ),
            durable(9, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed")), time = 1_060L),
    )
}
