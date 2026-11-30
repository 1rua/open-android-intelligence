package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingTimelineBoundaryTest {
    private fun projection() = RemoteTimelineProjection("s", nativeSessionId = "s", clock = { 100L })

    private fun durable(seq: Int, type: String, data: JsonValue) = obj(
        "type" to "event", "event" to obj("seq" to seq, "type" to type, "time" to 100L, "data" to data),
    )

    private fun part(text: String) = obj("type" to "text", "text" to text)

    private fun acp(kind: String, vararg fields: Pair<String, Any?>) = obj(
        "method" to "session/update", "params" to obj("sessionId" to "s", "update" to
            obj("sessionUpdate" to kind, *fields)),
    )

    @Test
    fun `有用户角色的内部事件和无来源事件均不进入时间线`() {
        val target = projection()
        fun user(seq: Int, source: JsonValue?) = durable(seq, "user/message", obj("message" to obj(
            "id" to "message-$seq", "role" to "user", "source" to source, "content" to listOf(part("示例正文")),
        )))
        assertTrue(target.accept(user(1, obj("kind" to "goal"))).isEmpty())
        assertTrue(target.accept(user(2, null)).isEmpty())
        assertTrue(target.accept(user(3, obj("kind" to "runtime-context")), history = true)
            .filterIsInstance<VerifiedConversationEvent.TimelineTombstoned>().single().projectionOnly)
        assertEquals(listOf(MessagePart.Text("示例正文")), target.accept(user(3, obj("kind" to "user")))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message.parts)
    }

    @Test
    fun `块级内部来源与ACP未闭合首帧和元数据在拼接前隔离`() {
        val target = projection()
        val initial = durable(1, "user/message", obj("id" to "h", "source" to obj("kind" to "user"),
            "content" to listOf(obj("type" to "text", "text" to "内部块", "source" to obj("kind" to "tool")), part("用户正文"))))
        assertEquals(listOf(MessagePart.Text("用户正文")), target.accept(initial)
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message.parts)
        assertTrue(target.accept(acp("user_message_chunk", "messageId" to "u", "content" to part("<system-reminder>内部提醒"))).isEmpty())
        assertTrue(target.accept(acp("user_message_chunk", "messageId" to "u", "content" to part("</system-reminder>原文"))).isEmpty())
        assertTrue(target.accept(acp("agent_message_chunk", "isMeta" to true, "content" to part("内部提示"))).isEmpty())
        assertEquals(listOf(MessagePart.Text("助手回答")), target.accept(acp("agent_message_chunk", "content" to part("助手回答")))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message.parts)
    }

    @Test
    fun `匿名工具不发卡且换键与结果更新后只有一个调用`() {
        val target = projection()
        fun stream(frame: JsonValue) = obj("type" to "assistant-stream", "frame" to frame)
        fun chunk(index: Int, raw: JsonValue) = stream(obj("type" to "chunk", "index" to index, "attemptId" to "a", "turn" to 1, "chunk" to raw))
        target.accept(stream(obj("type" to "start", "attemptId" to "a", "turn" to 1, "nextIndex" to 0)))
        val anonymous = chunk(0, obj("type" to "tool-call-delta", "index" to 0, "argumentsDelta" to "{"))
        assertTrue(target.accept(anonymous).none { it is VerifiedConversationEvent.TimelineUpsert })
        val named = chunk(1, obj("type" to "tool-call-delta", "index" to 0, "callId" to "call-1", "name" to "read_file", "argumentsDelta" to "}"))
        val message = target.accept(named).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        val call = message.executionSteps.single()
        assertEquals("call-1", call.stepId)
        assertEquals("read_file", call.toolName)
        assertEquals("{}", call.arguments)
        assertTrue(target.accept(named).isEmpty())
        val result = durable(1, "tool/result", obj("turn" to 1, "callId" to "call-1", "output" to "结果"))
        val confirmed = target.accept(result).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message.executionSteps.single()
        assertEquals("call-1", confirmed.stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, confirmed.status)
    }

    @Test
    fun `先到的匿名工具有身份后在原位置显示并且此前不计数`() {
        val target = projection()
        fun stream(frame: JsonValue) = obj("type" to "assistant-stream", "frame" to frame)
        fun chunk(seq: Int, index: Int, vararg fields: Pair<String, Any?>) = stream(obj(
            "type" to "chunk", "index" to seq, "attemptId" to "a", "turn" to 1,
            "chunk" to obj("type" to "tool-call-delta", "index" to index, *fields),
        ))
        target.accept(stream(obj("type" to "start", "attemptId" to "a", "turn" to 1, "nextIndex" to 0)))
        val anonymous = target.accept(chunk(0, 0, "argumentsDelta" to "{"))
        assertTrue(anonymous.none { it is VerifiedConversationEvent.TimelineUpsert })
        val second = target.accept(chunk(1, 1, "callId" to "second", "name" to "read_file"))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        assertEquals(listOf("second"), second.executionSteps.map { it.stepId })
        val resolved = target.accept(chunk(2, 0, "callId" to "first", "name" to "list_files", "argumentsDelta" to "}"))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        val steps = resolved.timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().map { it.step }
        assertEquals(listOf("first", "second"), steps.map { it.stepId })
        assertEquals("{}", steps.first().arguments)
        assertTrue(steps.first().orderSequence!! < steps.last().orderSequence!!)
        assertEquals(second.executionSteps.single().orderSequence, steps.last().orderSequence)
    }

    @Test
    fun `无块号的同一调用先入场时后续按块号认领最早位置和参数`() {
        val target = projection()
        fun stream(frame: JsonValue) = obj("type" to "assistant-stream", "frame" to frame)
        fun chunk(seq: Int, vararg fields: Pair<String, Any?>) = stream(obj(
            "type" to "chunk", "index" to seq, "attemptId" to "a", "turn" to 1,
            "chunk" to obj("type" to "tool-call-delta", *fields),
        ))
        target.accept(stream(obj("type" to "start", "attemptId" to "a", "turn" to 1, "nextIndex" to 0)))
        target.accept(chunk(0, "index" to 0, "argumentsDelta" to "{"))
        target.accept(chunk(1, "index" to 1, "callId" to "second", "name" to "read_file"))
        val beforeAlias = target.accept(chunk(2, "callId" to "first", "name" to "list_files", "argumentsDelta" to "\"count\":"))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        assertEquals(setOf("first", "second"), beforeAlias.executionSteps.map { it.stepId }.toSet())
        val resolved = target.accept(chunk(3, "index" to 0, "callId" to "first", "argumentsDelta" to "1}"))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        val steps = resolved.timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().map { it.step }
        assertEquals(listOf("first", "second"), steps.map { it.stepId })
        assertEquals("{\"count\":1}", steps.first().arguments)
        assertTrue(steps.first().orderSequence!! < steps.last().orderSequence!!)
    }

    @Test
    fun `重复调用号在不同轮保留各自的名称与结果`() {
        val target = projection()
        fun call(seq: Int, turn: Int, name: String) = durable(seq, "tool/call", obj(
            "turn" to turn, "callId" to "reused", "name" to name,
        ))
        target.accept(call(1, 1, "read_file"), history = true)
        target.accept(call(2, 2, "list_files"), history = true)
        target.accept(durable(3, "tool/result", obj("turn" to 1, "callId" to "reused", "output" to "旧结果")))
        val (first, second) = target.rows.values.toList()
        assertEquals("1", first.generationId)
        assertEquals("旧结果", first.executionSteps.single().output)
        assertEquals("2", second.generationId)
        assertEquals("list_files", second.executionSteps.single().toolName)
        assertEquals(NativeExecutionStatus.RUNNING, second.executionSteps.single().status)
    }

    @Test
    fun `合成用户来源不能授权Codex与ACP历史的无标记正文`() {
        for (backend in listOf("codex", "claude", "hermes", "opencode")) {
            val target = RemoteTimelineProjection("s", nativeSessionId = "s", backend = backend)
            fun transcript(seq: Int, id: String, content: JsonValue) = durable(seq, "user/message", obj(
                "id" to id, "role" to "user", "source" to obj("kind" to "user"), "content" to listOf(content),
            ))
            assertTrue(backend, target.accept(transcript(1, "unknown", part("输入及无标记宿主内容")), history = true).isEmpty())
            val visible = obj("type" to "text", "source" to obj("kind" to "user"), "text" to "独立用户输入")
            assertEquals(backend, listOf(MessagePart.Text("独立用户输入")),
                target.accept(transcript(2, "visible", visible), history = true)
                    .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message.parts)
        }
    }

    @Test
    fun `Harness快照和实时框架的外层标记在累计前生效`() {
        val target = projection()
        val hidden = obj("type" to "chunkrow/text-chunks", "data" to obj(
            "index" to 0, "isMeta" to true, "texts" to listOf("快照中的内部正文")))
        val snapshot = obj("type" to "snapshot", "records" to emptyList<JsonValue>(), "assistantStream" to obj(
            "activeAttempt" to obj("turn" to 1, "attemptId" to "a", "nextIndex" to 0, "stream" to listOf(hidden))))
        assertTrue(target.accept(snapshot).none { it is VerifiedConversationEvent.TimelineUpsert })
        fun frame(seq: Int, block: Int, text: String, hidden: Boolean = false) = obj(
            "type" to "assistant-stream", "frame" to obj("type" to "chunk", "index" to seq,
                "attemptId" to "a", "isMeta" to hidden,
                "chunk" to obj("type" to "text-delta", "index" to block, "text" to text)))
        assertTrue(target.accept(frame(0, 0, "同一个隐藏块的尾部")).isEmpty())
        assertTrue(target.accept(frame(1, 1, "标记在框架外层", hidden = true)).isEmpty())
        assertEquals(listOf(MessagePart.Text("可见正文")), target.accept(frame(2, 2, "可见正文"))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message.parts)
    }

    @Test
    fun `Harness恢复快照只接受助手流和尝试的来源`() {
        for (which in listOf("stream", "attempt", "entries")) {
            val target = projection()
            val foreign = "source" to obj("kind" to "user")
            val attempt = obj("attemptId" to "a", "turn" to 1,
                "stream" to listOf(obj("type" to "text-chunks", "texts" to listOf("未获授权的正文"))),
                "source" to foreign.second.takeIf { which == "attempt" })
            val stream = if (which == "entries") {
                obj("entries" to listOf(obj("attemptId" to "a", "text" to "未获授权的正文", foreign)))
            } else {
                obj("activeAttempt" to attempt, "source" to foreign.second.takeIf { which == "stream" })
            }
            val snapshot = obj("type" to "snapshot", "assistantStream" to stream)
            assertTrue(which, target.accept(snapshot).none { it is VerifiedConversationEvent.TimelineUpsert })
            assertTrue(which, target.accept(obj("type" to "assistant-stream", "frame" to obj("type" to "chunk",
                "attemptId" to "a", "chunk" to obj("type" to "text-delta", "text" to "后续片段")))).isEmpty())
        }
    }

    @Test
    fun `Harness助手正文只拼接属于助手的分片与历史块`() {
        val target = projection()
        fun frame(raw: JsonValue) = obj("type" to "assistant-stream", "frame" to raw)
        fun text(index: Int, value: String, kind: String?) = frame(obj("type" to "chunk", "attemptId" to "a",
            "index" to index, "chunk" to obj("type" to "text-delta", "index" to 0, "text" to value,
                "source" to kind?.let { obj("kind" to it) })))
        target.accept(frame(obj("type" to "start", "attemptId" to "a", "turn" to 1, "nextIndex" to 0)))
        target.accept(text(0, "已验证", "model"))
        assertTrue(target.accept(text(1, "其他用户", "user")).isEmpty())
        assertTrue(target.accept(text(2, "来源未知", "adapter-internal")).isEmpty())
        assertTrue(target.accept(text(3, "来源未知的续段", null)).isEmpty())
        assertEquals(listOf(MessagePart.Text("已验证正文")), target.accept(text(4, "正文", "model"))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message.parts)
        assertTrue(target.accept(obj("type" to "assistant-stream", "source" to obj("kind" to "user"), "frame" to obj(
            "type" to "chunk", "attemptId" to "a", "index" to 5,
            "chunk" to obj("type" to "text-delta", "index" to 0, "text" to "外层异源内容")))).isEmpty())
        val history = durable(1, "assistant/message", obj("id" to "assistant", "source" to obj("kind" to "model"),
            "content" to listOf(part("历史正文"), obj("type" to "text", "text" to "异源", "source" to obj("kind" to "user")))))
        assertEquals(listOf(MessagePart.Text("历史正文")), target.accept(history, history = true)
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message.parts)
    }

    @Test
    fun `Harness实时独立工具调用与配对结果标记为实时而快照记录直接投影`() {
        val call = durable(1, "tool/call", obj("callId" to "read-1", "name" to "read_file"))
        val result = durable(2, "tool/result", obj("callId" to "read-1", "output" to "文件结果"))
        val target = projection()
        val started = target.accept(call).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single()
        val completed = target.accept(result).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single()
        assertEquals(started.steps.single().stepId, completed.steps.single().stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, completed.steps.single().status)

        val snapshot = projection().accept(obj("type" to "snapshot", "records" to listOf(call, result)))
        assertTrue(snapshot.filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().isEmpty())
        val rows = snapshot.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
        assertEquals("文件结果", rows.last().message.executionSteps.single().output)
        assertTrue(rows.all { it.presentationOrigin == StreamPresentationOrigin.SNAPSHOT })
        assertEquals(listOf(StreamPresentationOrigin.LIVE, StreamPresentationOrigin.LIVE), listOf(started.presentationOrigin, completed.presentationOrigin))
    }

    @Test
    fun `Codex同一工具的条目和调用标识可以交替更新`() {
        val target = RemoteTimelineProjection("s", nativeSessionId = "s", backend = "codex")
        fun frame(method: String, vararg fields: Pair<String, Any?>) = obj(
            "method" to method, "params" to obj("threadId" to "s", "turnId" to "t", *fields),
        )
        target.accept(frame("turn/started", "turn" to obj("id" to "t")))
        assertTrue(target.accept(frame("item/commandExecution/outputDelta", "itemId" to "item", "delta" to "先到")).isEmpty())
        val start = target.accept(frame("item/started", "item" to obj("type" to "commandExecution",
            "id" to "item", "callId" to "call", "command" to "pwd")))
            .filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals("先到", start.output)
        val updatedEvent = target.accept(frame("item/commandExecution/outputDelta", "itemId" to "item", "delta" to "后到"))
            .filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single()
        val updated = updatedEvent.steps.single()
        assertEquals(start.stepId, updated.stepId)
        assertEquals("先到后到", updated.output)

        val firstByItem = target.accept(frame("item/started", "item" to obj("type" to "commandExecution",
            "id" to "another-item", "command" to "pwd")))
            .filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        val completedByCall = target.accept(frame("item/completed", "item" to obj("type" to "commandExecution",
            "id" to "another-item", "callId" to "another-call", "command" to "pwd", "output" to "完成")))
            .filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals(firstByItem.stepId, completedByCall.stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, completedByCall.status)
        assertEquals(StreamPresentationOrigin.LIVE, updatedEvent.presentationOrigin)
    }

    @Test
    fun `ACP从工具首帧开始的外部回合立即配对完成结果`() {
        val target = RemoteTimelineProjection("s", nativeSessionId = "s", backend = "claude")
        val call = target.accept(acp("tool_call", "toolCallId" to "cold", "title" to "read_file"))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        val result = target.accept(acp("tool_call_update", "toolCallId" to "cold", "status" to "completed", "rawOutput" to "结果"))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        assertEquals(call.id, result.id)
        assertEquals(call.generationId, result.generationId)
        assertEquals(NativeExecutionStatus.COMPLETED, result.executionSteps.single().status)
        assertEquals("结果", result.executionSteps.single().output)
    }

    @Test
    fun `ACP上一轮结束后的先到结果由新调用认领`() {
        val target = RemoteTimelineProjection("s", nativeSessionId = "s", backend = "claude")
        target.beginTurn("old")
        target.accept(acp("agent_message_chunk", "content" to part("旧轮正文")))
        target.accept(acp("prompt_completed", "stopReason" to "end_turn"))
        assertTrue(target.accept(acp("tool_call_update", "toolCallId" to "future", "status" to "completed", "rawOutput" to "先到结果")).isEmpty())
        assertEquals("old", target.generationId)
        val started = target.accept(acp("tool_call", "toolCallId" to "future", "title" to "read_file"))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        assertTrue(started.generationId != "old")
        assertEquals(NativeExecutionStatus.COMPLETED, started.executionSteps.single().status)
        assertEquals("先到结果", started.executionSteps.single().output)
    }

    @Test
    fun `ACP两次连接中的合成行和轮次身份不会冲突`() {
        fun reply(text: String) = RemoteTimelineProjection("s", nativeSessionId = "s", backend = "claude")
            .accept(acp("agent_message_chunk", "content" to part(text)))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        val first = reply("第一次连接的回答")
        val second = reply("重连后的回答")
        assertTrue(first.id != second.id)
        assertTrue(first.generationId != second.generationId)
        assertEquals(listOf(MessagePart.Text("第一次连接的回答")), first.parts)
    }

    @Test
    fun `Codex重连首帧声明隐藏时撤下未载入的原生消息`() {
        val target = RemoteTimelineProjection("s", nativeSessionId = "s", backend = "codex")
        val events = target.accept(obj("method" to "item/completed", "params" to obj(
            "threadId" to "s", "turnId" to "t", "item" to obj(
                "id" to "archived-answer", "type" to "agentMessage", "visibility" to "model_only",
                "text" to "宿主上下文",
            ),
        )))
        val hidden = events.single() as VerifiedConversationEvent.TimelineTombstoned
        assertEquals("archived-answer", hidden.messageId)
        assertEquals("s", hidden.conversationId?.value)
        assertTrue(hidden.projectionOnly)
        assertTrue(target.rows.isEmpty())
    }

    @Test
    fun `Codex历史图片进入媒体校验且相邻来源不明正文仍不可见`() {
        val attachment = MessagePart.Attachment(AttachmentDraftId("image-1"), "图.png", "image/png")
        val image = obj("type" to "image", "attachment" to obj("attachmentId" to "image-1", "mediaType" to "image/png"))
        val hidden = obj("type" to "image", "visibility" to "model_only", "attachment" to obj("attachmentId" to "internal"))
        val checkedMedia = mutableListOf<JsonValue>()
        val target = RemoteTimelineProjection("s", nativeSessionId = "s", backend = "codex",
            mediaReference = { _, block, _ -> checkedMedia += block; attachment })
        val history = durable(1, "user/message", obj(
            "id" to "remote-user", "role" to "user", "source" to obj("kind" to "user"),
            "content" to listOf(part("缺少块来源的文字"), image, hidden),
        ))
        val row = target.accept(history, history = true).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        assertEquals(listOf(image), checkedMedia)
        assertEquals(listOf(attachment), row.parts)
    }

    @Test
    fun `Codex刷新时可信附件不覆盖已验证的同条回答`() {
        val target = RemoteTimelineProjection("s", nativeSessionId = "s", backend = "codex")
        val verified = target.accept(obj("method" to "item/agentMessage/delta", "params" to obj(
            "threadId" to "s", "turnId" to "t", "itemId" to "answer", "delta" to "可信回答")))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        val history = durable(1, "assistant/message", obj("turnId" to "t", "message" to obj(
            "id" to "answer", "source" to obj("kind" to "model"), "content" to listOf(
                part("缺少可信来源的正文"), obj("type" to "image", "id" to "image-1", "name" to "图.png"),
                obj("type" to "reasoning", "id" to "thought", "source" to obj("kind" to "model"), "text" to "有来源的思考"),
            ),
        )))
        val row = target.accept(history, history = true, historyRead = 1L)
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        assertEquals(listOf(MessagePart.Text("可信回答")), row.parts.filterIsInstance<MessagePart.Text>())
        assertEquals(1, row.parts.filterIsInstance<MessagePart.Attachment>().size)
        assertEquals("有来源的思考", row.reasoning.single().text)
        assertEquals(verified.contentRevision, row.verifiedBodyRevision)
    }

    @Test
    fun `历史仅验证部分正文时沿用同条回答的完整已验证正文`() {
        val target = RemoteTimelineProjection("s", nativeSessionId = "s", backend = "codex")
        val verified = target.accept(obj("method" to "item/agentMessage/delta", "params" to obj(
            "threadId" to "s", "turnId" to "t", "itemId" to "answer", "delta" to "第一段\n第二段",
        ))).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        val history = durable(1, "assistant/message", obj("turnId" to "t", "message" to obj(
            "id" to "answer", "source" to obj("kind" to "model"), "content" to listOf(
                obj("type" to "text", "source" to obj("kind" to "model"), "text" to "第一段"),
                part("缺少来源的后半段"),
                obj("type" to "image", "id" to "image-1", "name" to "图.png"),
            ),
        )))
        val row = target.accept(history, history = true, historyRead = 1L)
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        assertEquals(verified.parts, row.parts.filterIsInstance<MessagePart.Text>())
        assertEquals(verified.bodyVisibilityRevision, row.bodyVisibilityRevision)
        assertEquals(1, row.parts.filterIsInstance<MessagePart.Attachment>().size)
    }

    @Test
    fun `部分正文明确隐藏时不回填含隐藏内容的旧回答`() {
        val target = RemoteTimelineProjection("s", nativeSessionId = "s", backend = "codex")
        target.accept(obj("method" to "item/agentMessage/delta", "params" to obj(
            "threadId" to "s", "turnId" to "t", "itemId" to "answer", "delta" to "可见段落\n稍后被隐藏的段落",
        )))
        val hidden = obj("type" to "text", "visibility" to "model_only", "text" to "稍后被隐藏的段落")
        val visible = obj("type" to "text", "source" to obj("kind" to "model"), "text" to "可见段落")
        fun snapshot(seq: Int, id: String, vararg content: JsonValue) = durable(seq, "assistant/message", obj(
            "turnId" to "t", "message" to obj("id" to id, "source" to obj("kind" to "model"), "content" to content.toList()),
        ))
        val visibleEvents = target.accept(snapshot(1, "answer", visible, hidden, part("来源不明的段落")), history = true, historyRead = 1L)
        val row = visibleEvents.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        assertEquals(listOf(MessagePart.Text("可见段落")), row.parts)
        assertTrue(!row.hasUnverifiedBody)
        val hiddenEvents = target.accept(snapshot(2, "未载入的存档", hidden, part("来源不明的段落")), history = true, historyRead = 2L)
        val retraction = hiddenEvents.filterIsInstance<VerifiedConversationEvent.TimelineTombstoned>().single()
        assertTrue(retraction.projectionOnly)
        assertEquals("未载入的存档", retraction.messageId)

        target.accept(obj("method" to "item/completed", "params" to obj(
            "threadId" to "s", "turnId" to "t", "item" to obj(
                "id" to "answer", "type" to "agentMessage", "text" to "稍后被隐藏的段落",
            ),
        )))
        val liveRetraction = target.accept(snapshot(3, "answer", hidden, part("来源不明的段落")), history = true, historyRead = 3L)
            .filterIsInstance<VerifiedConversationEvent.TimelineTombstoned>().single()
        assertTrue(liveRetraction.projectionOnly)
        assertEquals("answer", liveRetraction.messageId)
        assertTrue("answer" !in target.rows)
    }

    @Test
    fun `历史合成助手角色不能恢复未标记的正文`() {
        for (backend in listOf("codex", "claude", "hermes", "opencode")) {
            val target = RemoteTimelineProjection("s", nativeSessionId = "s", backend = backend)
            fun record(seq: Int, content: JsonValue) = durable(seq, "assistant/message", obj(
                "message" to obj("id" to "assistant-$seq", "source" to obj("kind" to "model"), "content" to listOf(content))))
            assertTrue(backend, target.accept(record(1, part("被宿主历史转换扁平化的提示")), history = true).isEmpty())
            val verified = obj("type" to "text", "source" to obj("kind" to "model"), "text" to "可见回答")
            assertEquals(listOf(MessagePart.Text("可见回答")), target.accept(record(2, verified), history = true)
                .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message.parts)
        }
    }
}
