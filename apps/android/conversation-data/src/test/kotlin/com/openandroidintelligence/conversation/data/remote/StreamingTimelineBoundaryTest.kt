package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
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
        assertTrue(target.accept(user(3, obj("kind" to "runtime-context")), history = true).isEmpty())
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
}
