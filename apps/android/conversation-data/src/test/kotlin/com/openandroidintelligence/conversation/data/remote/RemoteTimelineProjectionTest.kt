package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import org.junit.Assert.*
import org.junit.Test

class RemoteTimelineProjectionTest : RemoteTimelineFixture() {
    @Test fun `Codex实时轮次之后补旧历史不改变当前执行身份或状态`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(obj("method" to "turn/started", "params" to obj("threadId" to native, "turn" to obj("id" to "T2"))))
        projection.accept(event(1, "turn/start", obj("turn" to 1)), history = true)
        projection.accept(event(2, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed"))), history = true)
        assertEquals("T2", projection.generationId)
        assertEquals(GenerationState.RUNNING, projection.generationState)
        assertNull(projection.terminalGeneration)
    }

    @Test fun `新一轮真实turn不能继承上一轮终态`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(obj("method" to "turn/started", "params" to obj("threadId" to native,
            "turn" to obj("id" to "T1"))))
        projection.accept(obj("method" to "turn/completed", "params" to obj("threadId" to native,
            "turn" to obj("id" to "T1", "status" to "completed"))))
        projection.accept(obj("method" to "turn/started", "params" to obj("threadId" to native,
            "turn" to obj("id" to "T2"))))
        assertEquals("T2", projection.generationId)
        assertEquals(GenerationState.RUNNING, projection.generationState)
    }

    @Test fun `ACP第二轮仅终态追赶内容仍显示且不带入上一轮正文`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("request:first")
        projection.accept(acp("agent_message_chunk", "第一轮"))
        projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn")))
        projection.beginTurn("request:second")
        val completed = projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn", "catchUp" to listOf(acp("agent_message_chunk", "第二轮")))))
        assertEquals(listOf("第二轮"), completed.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().map { it.message.parts.filterIsInstance<MessagePart.Text>().joinToString("") { part -> part.value } }.distinct())
        assertEquals("第一轮\n第二轮", text(projection))
    }

    @Test fun `ACP完成补帧的每次更新均为展示快照且下一轮增量仍实时`() {
        val projection = RemoteTimelineProjection(local, backend = "claude")
        projection.beginTurn("request:catch-up")
        val recovered = projection.accept(acp("prompt_completed", extra = listOf(
            "stopReason" to "end_turn",
            "catchUp" to listOf(
                acp("agent_thought_chunk", "补回思考"),
                acp("tool_call", extra = listOf("toolCallId" to "read-1", "title" to "read_file", "status" to "in_progress")),
                acp("tool_call_update", extra = listOf("toolCallId" to "read-1", "status" to "completed", "rawOutput" to "文件结果")),
                acp("agent_message_chunk", "补回答案"),
            ),
        ))).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()

        val final = recovered.last().message
        assertEquals(listOf("STREAMING", "STREAMING", "STREAMING", "STREAMING", "CONFIRMED"), recovered.map { it.message.state })
        assertEquals("request:catch-up", final.generationId)
        assertTrue(recovered.all { it.message.id == final.id && it.message.generationId == final.generationId && it.message.orderSequence == final.orderSequence })
        assertTrue(recovered.zipWithNext().all { (first, next) -> first.revision < next.revision })
        assertEquals("补回思考", final.reasoning.single().text)
        assertEquals(listOf(MessagePart.Text("补回答案")), final.parts)
        assertEquals("read-1", final.executionSteps.single().stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, final.executionSteps.single().status)
        assertEquals("文件结果", final.executionSteps.single().output)

        projection.beginTurn("request:next")
        val live = projection.accept(acp("agent_message_chunk", "下一轮答案"))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()
        assertEquals("request:next", live.message.generationId)
        assertNotEquals(final.id, live.message.id)
        assertEquals(StreamPresentationOrigin.LIVE, live.presentationOrigin)
        assertEquals(List(recovered.size) { StreamPresentationOrigin.SNAPSHOT }, recovered.map { it.presentationOrigin })
    }

    @Test fun `ACP同轮已有实时正文时终态追赶副本不能重复追加`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("request:first")
        projection.accept(acp("agent_message_chunk", "正文"))
        projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn", "catchUp" to listOf(acp("agent_message_chunk", "正文")))))
        assertEquals("正文", text(projection))
    }

    @Test fun `ACP同一用户消息的分片更新同一气泡并保留完整正文`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("request")
        val first = projection.accept(acp("user_message_chunk", "问题前半", listOf("messageId" to "user-message")))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()
        val second = projection.accept(acp("user_message_chunk", "问题后半", listOf("messageId" to "user-message")))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()

        assertEquals(first.message.id, second.message.id)
        assertEquals(1, projection.rows.size)
        assertEquals("问题前半问题后半", text(projection))
        assertEquals("user", second.message.sender)
        assertTrue(second.revision > first.revision)
    }

    @Test fun `ACP不同用户消息标识保持独立且后续分片回到原消息`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(acp("user_message_chunk", "甲前", listOf("messageId" to "user-a")))
        projection.accept(acp("user_message_chunk", "乙", listOf("messageId" to "user-b")))
        projection.accept(acp("user_message_chunk", "甲后", listOf("messageId" to "user-a")))

        assertEquals(2, projection.rows.size)
        assertEquals(listOf("user", "user"), projection.rows.values.map { it.sender })
        assertEquals("甲前甲后\n乙", text(projection))
    }

    @Test fun `ACP交错的用户和助手分片分别累加到各自消息`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("request")
        projection.accept(acp("user_message_chunk", "用户前", listOf("messageId" to "user-message")))
        projection.accept(acp("agent_message_chunk", "助手前", listOf("messageId" to "assistant-message")))
        projection.accept(acp("user_message_chunk", "用户后", listOf("messageId" to "user-message")))
        projection.accept(acp("agent_message_chunk", "助手后", listOf("messageId" to "assistant-message")))

        assertEquals(2, projection.rows.size)
        assertEquals(listOf("user", "assistant"), projection.rows.values.map { it.sender })
        assertEquals("用户前用户后\n助手前助手后", text(projection))
    }

    @Test fun `ACP 的来源被切成极短首片和多段用户分片时始终只显示原文`() {
        val header = """<device_context>{"deviceId":"phone-id","deviceName":"手机","source":"oai-android"}</device_context>"""
        for (identity in listOf(emptyList(), listOf("messageId" to "user-1"))) {
            for (offset in 1 until header.length) {
                val projection = RemoteTimelineProjection(local, backend = "hermes")
                projection.beginTurn("request")
                val chunks = listOf(header.take(offset), header.substring(offset, header.lastIndex), ">\n\n原文")
                val visible = chunks.flatMap { projection.accept(acp("user_message_chunk", it, identity)) }
                    .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
                assertEquals("分片位置 $offset", listOf(listOf(MessagePart.Text("原文"))), visible.map { it.message.parts })
            }
        }
    }

    @Test fun `ACP 区分独立小于号和被截断的设备信息，下一轮不接续旧前缀`() {
        for (identity in listOf(emptyList(), listOf("messageId" to "comparison"))) {
            val projection = RemoteTimelineProjection(local, backend = "hermes")
            projection.beginTurn("compare")
            projection.accept(acp("user_message_chunk", "<", identity))
            projection.accept(acp("prompt_completed"))
            assertEquals("<", text(projection))
            projection.beginTurn("truncated")
            projection.accept(acp("user_message_chunk", "<device_context>"))
            projection.accept(acp("user_message_chunk", """{"deviceId":"phone-id","deviceName":"手机"""))
            projection.accept(acp("prompt_completed"))
            projection.beginTurn("other")
            projection.accept(acp("user_message_chunk", "下一条消息"))
            assertEquals("<\n下一条消息", text(projection))
        }
    }

    @Test fun `ACP 终态补帧仅带半截设备来源时不发布用户行`() {
        val projection = RemoteTimelineProjection(local, backend = "hermes")
        projection.beginTurn("truncated")
        val partial = acp("user_message_chunk", """<device_context>{"deviceId":"phone-id","deviceName":"手机""",
            listOf("messageId" to "u"))
        val messages = projection.accept(partial) +
            projection.accept(acp("prompt_completed", extra = listOf("catchUp" to listOf(partial))))
        assertTrue(messages.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().none { it.message.sender == "user" })
        assertEquals("", text(projection))
    }

    @Test fun `ACP 无编号的来源片段不被目录更新和上轮迟到终态打断`() {
        val projection = RemoteTimelineProjection(local, backend = "cursor")
        projection.beginTurn("old")
        projection.accept(acp("prompt_completed", extra = listOf("turnId" to "old")))
        projection.beginTurn("active")
        projection.accept(acp("user_message_chunk", """<device_context>{"deviceId":"phone-id","""))
        projection.accept(acp("session_info_update", extra = listOf("title" to "测试标题")))
        projection.accept(acp("prompt_completed", extra = listOf("turnId" to "old")))
        projection.accept(acp("user_message_chunk", """"deviceName":"手机","source":"oai-android"}</device_context>原文"""))
        assertEquals("原文", text(projection))
        assertEquals("active", projection.generationId)
    }

    @Test fun `ACP 用户讨论字段的示例缺少完整来源结构时保留各条消息`() {
        val projection = RemoteTimelineProjection(local, backend = "hermes")
        val messages = listOf(
            """<device_context>{"deviceId":"demo"} 这个字段是什么意思？""",
            """<device_context>{"deviceId":"demo","source":"other"}""",
            "新消息",
        )
        messages.forEach { projection.accept(acp("user_message_chunk", it)) }
        projection.accept(acp("prompt_completed"))
        assertEquals(messages.joinToString("\n"), text(projection))
    }

    @Test fun `ACP 失败时还原暂存的小于号不会误开新轮次`() {
        for (identity in listOf(emptyList(), listOf("messageId" to "comparison"))) {
            val projection = RemoteTimelineProjection(local, backend = "hermes")
            projection.beginTurn("request")
            projection.accept(acp("user_message_chunk", "<", identity))
            projection.accept(acp("prompt_failed"))
            assertEquals("request", projection.generationId)
            assertEquals(GenerationState.FAILED, projection.generationState)
            assertEquals(listOf(MessagePart.Text("<")), projection.rows.values.single { it.sender == "user" }.parts)
        }
    }

    @Test fun `ACP 接收来源期间确认原生轮次后仍能识别同一条消息`() {
        val projection = RemoteTimelineProjection(local, backend = "cursor")
        projection.beginTurn("request:client")
        projection.accept(acp("user_message_chunk", """<device_context>{"deviceId":"phone-id","""))
        projection.acceptPromptGeneration("request:client", "native-turn")
        projection.accept(acp("user_message_chunk", """"deviceName":"手机","source":"oai-android"}</device_context>原文"""))
        assertEquals("原文", text(projection))
        assertEquals("native-turn", projection.rows.values.single().generationId)
    }

    @Test fun `ACP缺少或空消息标识时保持独立用户消息`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(acp("user_message_chunk", "无标识"))
        projection.accept(acp("user_message_chunk", "空标识", listOf("messageId" to null)))
        projection.accept(acp("user_message_chunk", "空串甲", listOf("messageId" to "")))
        projection.accept(acp("user_message_chunk", "空串乙", listOf("messageId" to "")))
        projection.accept(acp("user_message_chunk", "空白甲", listOf("messageId" to " \t ")))
        projection.accept(acp("user_message_chunk", "空白乙", listOf("messageId" to " \t ")))

        assertEquals(6, projection.rows.size)
        assertEquals("无标识\n空标识\n空串甲\n空串乙\n空白甲\n空白乙", text(projection))
    }

    @Test fun `ACP交错用户分片保留消息首次出现时间与显示顺序`() {
        var time = 1_000L
        val projection = RemoteTimelineProjection(local, clock = { time })
        projection.accept(acp("user_message_chunk", "甲前", listOf("messageId" to "user-a")))
        time = 2_000L
        projection.accept(acp("user_message_chunk", "乙", listOf("messageId" to "user-b")))
        time = 3_000L
        val updated = projection.accept(acp("user_message_chunk", "甲后", listOf("messageId" to "user-a")))
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()

        assertEquals(listOf(1_000L, 2_000L), projection.rows.values.map { it.timestamp })
        assertEquals("更新事件仍保留本次接收时间", 3_000L, updated.occurredAt)
        assertEquals(listOf("甲前甲后", "乙"), projection.rows.values.sortedBy { it.timestamp }.map {
            it.parts.filterIsInstance<MessagePart.Text>().joinToString("") { part -> part.value }
        })
    }

    @Test fun `ACP终态补帧不将已有用户消息移动到助手回复之后`() {
        var time = 1_000L
        val projection = RemoteTimelineProjection(local, clock = { time })
        projection.beginTurn("request")
        val user = acp("user_message_chunk", "问题", listOf("messageId" to "user-message"))
        val answer = acp("agent_message_chunk", "回答")
        projection.accept(user)
        time = 2_000L
        projection.accept(answer)
        time = 3_000L
        projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn", "catchUp" to listOf(user, answer))))

        assertEquals(listOf("user", "assistant"), projection.rows.values.sortedBy { it.timestamp }.map { it.sender })
        assertEquals(1_000L, projection.rows.values.single { it.sender == "user" }.timestamp)
    }

    @Test fun `ACP终态追赶不重复同标识用户正文且保留助手补帧`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("request")
        val user = acp("user_message_chunk", "问题", listOf("messageId" to "user-message"))
        projection.accept(user)
        projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn", "catchUp" to listOf(
            user, acp("agent_message_chunk", "回答"),
        ))))

        assertEquals(2, projection.rows.size)
        assertEquals("问题\n回答", text(projection))
        assertEquals(listOf("user", "assistant"), projection.rows.values.map { it.sender })
    }

    @Test fun `ACP已有助手实时正文时仍补齐同标识用户缺失分片`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("request")
        val userStart = acp("user_message_chunk", "问题前半", listOf("messageId" to "user-message"))
        val answer = acp("agent_message_chunk", "回答")
        projection.accept(userStart)
        projection.accept(answer)
        projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn", "catchUp" to listOf(
            userStart, acp("user_message_chunk", "问题后半", listOf("messageId" to "user-message")), answer,
        ))))

        assertEquals(2, projection.rows.size)
        assertEquals("问题前半问题后半\n回答", text(projection))
    }

    @Test fun `ACP追赶补齐同标识用户先前漏收的前后分片`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("request")
        val middle = acp("user_message_chunk", "中段", listOf("messageId" to "user-message"))
        val answer = acp("agent_message_chunk", "回答")
        projection.accept(middle)
        projection.accept(answer)
        projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn", "catchUp" to listOf(
            acp("user_message_chunk", "前缀", listOf("messageId" to "user-message")),
            middle,
            acp("user_message_chunk", "后缀", listOf("messageId" to "user-message")), answer,
        ))))

        assertEquals(2, projection.rows.size)
        assertEquals("前缀中段后缀\n回答", text(projection))
    }

    @Test fun `ACP追赶中交错的不同用户消息分别恢复完整正文`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("request")
        val userStart = acp("user_message_chunk", "甲前", listOf("messageId" to "user-a"))
        projection.accept(userStart)
        projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn", "catchUp" to listOf(
            userStart,
            acp("user_message_chunk", "乙", listOf("messageId" to "user-b")),
            acp("user_message_chunk", "甲后", listOf("messageId" to "user-a")),
            acp("agent_message_chunk", "回答"),
        ))))

        assertEquals(3, projection.rows.size)
        assertEquals("甲前甲后\n乙\n回答", text(projection))
    }

    @Test fun `ACP追赶中无标识用户消息不凭相同正文合并`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("request")
        val user = acp("user_message_chunk", "相同正文")
        projection.accept(user)
        projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn", "catchUp" to listOf(
            user, acp("agent_message_chunk", "回答"),
        ))))

        assertEquals(3, projection.rows.size)
        assertEquals("相同正文\n相同正文\n回答", text(projection))
    }

    @Test fun `ACP追赶被截断时保留已收到的同标识用户前缀`() {
        val projection = RemoteTimelineProjection(local)
        projection.beginTurn("request")
        projection.accept(acp("user_message_chunk", "已知前缀", listOf("messageId" to "user-message")))
        val middle = acp("user_message_chunk", "已知中段", listOf("messageId" to "user-message"))
        projection.accept(middle)
        projection.accept(acp("prompt_completed", extra = listOf("stopReason" to "end_turn", "catchUp" to listOf(
            middle,
            acp("user_message_chunk", "晚到尾段", listOf("messageId" to "user-message")),
            acp("agent_message_chunk", "回答"),
        ))))

        assertEquals(2, projection.rows.size)
        assertEquals("已知前缀已知中段\n回答", text(projection))
    }

    @Test fun `Harness思考流与历史思考块使用既有思考卡片结构`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(obj("type" to "assistant-stream", "frame" to obj("type" to "start", "attemptId" to "attempt", "turn" to 1)))
        projection.accept(obj("type" to "assistant-stream", "frame" to obj("type" to "chunk", "attemptId" to "attempt",
            "chunk" to obj("type" to "reasoning-delta", "index" to 0, "text" to "正在推理"))))
        assertEquals("正在推理", projection.rows.values.single().reasoning.single().text)
        assertFalse(projection.rows.values.single().reasoning.single().complete)
        assertEquals("", text(projection))
        projection.accept(event(1, "assistant/message", obj("message" to obj("id" to "history", "content" to listOf(
            obj("type" to "reasoning", "text" to "历史推理"), obj("type" to "text", "text" to "答案"))))), history = true)
        assertEquals("历史推理", projection.rows.getValue("history").reasoning.single().text)
        assertTrue(projection.rows.getValue("history").reasoning.single().complete)
        assertEquals("答案", projection.rows.getValue("history").parts.filterIsInstance<MessagePart.Text>().single().value)
    }

    @Test fun `ACP和Codex原生思考增量保留在现有思考卡片`() {
        val acpProjection = RemoteTimelineProjection(local)
        acpProjection.beginTurn("request")
        acpProjection.accept(acp("agent_thought_chunk", "先想"))
        acpProjection.accept(acp("agent_message_chunk", "回答"))
        assertEquals("先想", acpProjection.rows.values.single().reasoning.single().text)
        assertTrue(acpProjection.rows.values.single().reasoning.single().complete)
        assertEquals("回答", text(acpProjection))
        val codex = RemoteTimelineProjection(local)
        codex.accept(obj("method" to "turn/started", "params" to obj("threadId" to native, "turn" to obj("id" to "T"))))
        codex.accept(obj("method" to "item/reasoning/summaryTextDelta", "params" to obj("threadId" to native, "itemId" to "reasoning", "summaryIndex" to 0, "delta" to "摘要")))
        codex.accept(obj("method" to "item/reasoning/textDelta", "params" to obj("threadId" to native, "itemId" to "reasoning", "contentIndex" to 0, "delta" to "细节")))
        assertEquals(listOf("摘要", "细节"), codex.rows.values.single().reasoning.map { it.text })
        assertEquals("", text(codex))
    }

    @Test fun `历史正文保留原发生时间并明确排除实时提醒`() {
        val projection = RemoteTimelineProjection(local)
        val historical = projection.accept(event(1, "assistant/message", obj("message" to obj("id" to "old", "content" to listOf(obj("type" to "text", "text" to "旧回答"))))), history = true)
            .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()
        assertEquals(100L, historical.occurredAt)
        assertTrue(historical.eventId.startsWith("history:"))
    }

    @Test fun `失败诊断保留当前事件的实时或历史来源`() {
        val failed = event(1, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "error", "message" to "远端失败")))
        for (historical in listOf(false, true)) {
            val diagnostic = RemoteTimelineProjection(local).accept(failed, history = historical)
                .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single { it.message.failure != null }
            assertEquals(if (historical) StreamPresentationOrigin.SNAPSHOT else StreamPresentationOrigin.LIVE,
                diagnostic.presentationOrigin)
            assertEquals("远端失败", diagnostic.message.failure?.message)
        }
    }

    @Test fun `取消或失败的思考保持未闭合而成功终态明确闭合`() {
        listOf("cancelled" to false, "failed" to false, "completed" to true).forEach { (status, complete) ->
            val projection = RemoteTimelineProjection(local)
            projection.accept(obj("method" to "turn/started", "params" to obj("threadId" to native, "turn" to obj("id" to "T"))))
            projection.accept(obj("method" to "item/reasoning/textDelta", "params" to obj("threadId" to native, "itemId" to "reasoning", "delta" to "尚在推理")))
            projection.accept(obj("method" to "turn/completed", "params" to obj("threadId" to native, "turn" to obj("id" to "T", "status" to status))))
            val reasoning = projection.rows.values.single { it.reasoning.isNotEmpty() }
            assertEquals(status, complete, reasoning.reasoning.single().complete)
            assertEquals("CONFIRMED", reasoning.state)
            assertEquals(if (status == "failed") 1 else 0, projection.rows.values.count { it.failure != null })
        }
    }
}
