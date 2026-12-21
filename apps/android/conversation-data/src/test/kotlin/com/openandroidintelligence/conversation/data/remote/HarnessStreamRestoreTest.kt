package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessStreamRestoreTest : ExecutionOrderFixture() {
    @Test
    fun `DSH开场snapshot从activeAttempt恢复活跃流与工具调用后同attemptId后续chunk正常续接不抛GAP`() {
        verifyResumedText()

        verifyResumedEmptyStream()

        // 3. 含 tool-call-chunks、nextIndex 与历史运行中工具的 activeAttempt：保留活跃工具、忽略重复旧 index、正常续接并回写工具结果
        val toolStreamProjection = RemoteTimelineProjection(local, clock = { 4_000L })
        verifyRestoredTool(toolStreamProjection)
        // 已在 snapshot 中覆盖的旧序号 index=1 忽略不重复追加
        assertTrue(
            toolStreamProjection.accept(
                obj(
                    "type" to "assistant-stream",
                    "frame" to obj("type" to "chunk", "attemptId" to "attempt-tool", "index" to 1, "chunk" to obj("type" to "text-delta", "index" to 1, "text" to "正在读取")),
                ),
            ).isEmpty(),
        )
        // 预期序号 index=2 正常续接正文，随后 tool/result 回写原工具卡
        toolStreamProjection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj("type" to "chunk", "attemptId" to "attempt-tool", "index" to 2, "chunk" to obj("type" to "text-delta", "index" to 1, "text" to "并分析")),
            ),
        )
        toolStreamProjection.accept(
            durable(6, "tool/result", obj("turn" to 2, "callId" to "tc-snap-1", "output" to "package demo"), time = 4_100L),
        )
        val liveRow = toolStreamProjection.rows.getValue("remote-stream:attempt-tool")
        assertEquals("正在读取并分析", liveRow.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value })
        val liveTool = liveRow.executionSteps.single()
        assertEquals("tc-snap-1", liveTool.stepId)
        assertEquals("read_file", liveTool.toolName)
        assertEquals("""{"path":"Main.kt"}""", liveTool.arguments)
        assertEquals("package demo", liveTool.output)
        assertEquals(NativeExecutionStatus.COMPLETED, liveTool.status)
    }

    private fun verifyResumedText() {
        // 1. 仓库样例形态 A（builtin-review-round2-fixed-probe）：activeAttempt.stream 含 text-chunks，后续 chunk 续接正文
        val projection = RemoteTimelineProjection(local, clock = { 2_000L })
        projection.accept(
            obj(
                "type" to "snapshot",
                "cursor" to 2,
                "records" to emptyList<Any>(),
                "assistantStream" to obj(
                    "revision" to 2,
                    "activeAttempt" to obj(
                        "turn" to 1,
                        "attemptId" to "attempt-one",
                        "stream" to listOf(
                            obj("type" to "text-chunks", "texts" to listOf("已有前缀")),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(com.openandroidintelligence.conversation.model.GenerationState.RUNNING, projection.generationState)
        assertEquals("1", projection.generationId)
        val afterSnap = projection.rows.getValue("remote-stream:attempt-one")
        assertEquals("已有前缀", afterSnap.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value })

        projection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "attempt-one",
                    "chunk" to obj("type" to "text-delta", "text" to "后续分片"),
                ),
            ),
        )
        val afterChunk = projection.rows.getValue("remote-stream:attempt-one")
        assertEquals("已有前缀后续分片", afterChunk.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value })
    }

    private fun verifyResumedEmptyStream() {
        // 2. 仓库样例形态 B（builtin-review-fixed-probe）：省略 records 且 stream 为空数组，后续 chunk 不抛 REMOTE_ASSISTANT_STREAM_GAP
        val emptyStreamProjection = RemoteTimelineProjection(local, clock = { 3_000L })
        emptyStreamProjection.accept(
            obj(
                "type" to "snapshot",
                "assistantStream" to obj(
                    "revision" to 1,
                    "activeAttempt" to obj(
                        "attemptId" to "already-started",
                        "turn" to 1,
                        "stream" to emptyList<Any>(),
                    ),
                ),
            ),
        )
        emptyStreamProjection.accept(
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk",
                    "attemptId" to "already-started",
                    "chunk" to obj("type" to "text-delta", "text" to "空流后首片"),
                ),
            ),
        )
        assertEquals(
            "空流后首片",
            emptyStreamProjection.rows.getValue("remote-stream:already-started").parts
                .filterIsInstance<MessagePart.Text>().joinToString("") { it.value },
        )
    }

    private fun verifyRestoredTool(toolStreamProjection: RemoteTimelineProjection) {
        toolStreamProjection.accept(
            obj(
                "type" to "snapshot",
                "cursor" to 5,
                "records" to listOf(
                    durable(4, "turn/start", obj("turn" to 2), time = 3_900L),
                    durable(5, "tool/call", obj("turn" to 2, "callId" to "hist-running", "name" to "grep"), time = 3_950L),
                ),
                "assistantStream" to obj(
                    "revision" to 4,
                    "activeAttempt" to obj(
                        "attemptId" to "attempt-tool",
                        "startedAfterSeq" to 5,
                        "turn" to 2,
                        "step" to 1,
                        "nextIndex" to 2,
                        "stream" to listOf(
                            obj("type" to "chunkrow/tool-call-chunks", "index" to 0, "id" to "tc-snap-1", "name" to "read_file", "args" to listOf("{\"path\":", "\"Main.kt\"}")),
                            obj("type" to "chunkrow/text-chunks", "index" to 1, "texts" to listOf("正在读取")),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(
            "activeAttempt 声明 turn=2 活跃时，历史运行中工具不得误标 UNKNOWN",
            NativeExecutionStatus.RUNNING,
            toolStreamProjection.rows.getValue("history-tool:hist-running").executionSteps.single().status,
        )
    }

    @Test
    fun `DSH重连快照补回工具标为SNAPSHOT且后续分片和新工具标为LIVE`() {
        val projection = RemoteTimelineProjection(local, clock = { 4_000L })
        beginReconnectTurn(projection)
        val attemptId = "reconnected-attempt"
        val restoredCallId = "restored-tool"
        val firstArguments = """{"path":"""
        val recovered = projection.accept(
            obj(
                "type" to "snapshot",
                "cursor" to 2,
                "records" to listOf(durable(2, "turn/start", obj("turn" to 2))),
                "assistantStream" to obj(
                    "activeAttempt" to obj(
                        "turn" to 2,
                        "attemptId" to attemptId,
                        "nextIndex" to 1,
                        "stream" to listOf(
                            obj(
                                "type" to "chunkrow/tool-call-chunks", "index" to 0,
                                "id" to restoredCallId, "name" to "read_file", "args" to listOf(firstArguments),
                            ),
                        ),
                    ),
                ),
            ),
        ).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()
        assertEquals(StreamPresentationOrigin.SNAPSHOT, recovered.presentationOrigin)
        assertEquals("STREAMING", recovered.message.state)
        assertEquals(GenerationState.RUNNING, projection.generationState)
        assertEquals("2", projection.generationId)
        assertEquals(restoredCallId, recovered.message.executionSteps.single().stepId)
        assertEquals(firstArguments, recovered.message.executionSteps.single().arguments)
        assertEquals(NativeExecutionStatus.RUNNING, recovered.message.executionSteps.single().status)

        assertTrue(projection.accept(toolChunk(attemptId, 0, 0, restoredCallId, firstArguments)).isEmpty())
        val continued = projection.accept(toolChunk(attemptId, 1, 0, restoredCallId, "\"Main.kt\"}"))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()
        assertEquals(StreamPresentationOrigin.LIVE, continued.presentationOrigin)
        assertEquals(recovered.message.id, continued.message.id)
        assertEquals(restoredCallId, continued.message.executionSteps.single().stepId)
        assertEquals("""{"path":"Main.kt"}""", continued.message.executionSteps.single().arguments)

        val fresh = projection.accept(toolChunk(attemptId, 2, 1, "new-live-tool", """{"path":"Other.kt"}"""))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()
        assertEquals(StreamPresentationOrigin.LIVE, fresh.presentationOrigin)
        assertEquals(listOf(restoredCallId, "new-live-tool"), fresh.message.executionSteps.map { it.stepId })
    }

    private fun beginReconnectTurn(projection: RemoteTimelineProjection) {
        projection.accept(
            obj(
                "type" to "snapshot",
                "cursor" to 1,
                "records" to listOf(
                    durable(1, "user/message", obj("id" to "before-reconnect", "source" to obj("kind" to "user"), "text" to "读取文件")),
                ),
            ),
        )
    }

    private fun toolChunk(attemptId: String, frameIndex: Int, blockIndex: Int, callId: String, argumentsDelta: String) =
            obj(
                "type" to "assistant-stream",
                "frame" to obj(
                    "type" to "chunk", "attemptId" to attemptId, "index" to frameIndex,
                    "chunk" to obj(
                        "type" to "tool-call-delta", "index" to blockIndex,
                        "id" to callId, "name" to "read_file", "argumentsDelta" to argumentsDelta,
                    ),
                ),
            )
}
