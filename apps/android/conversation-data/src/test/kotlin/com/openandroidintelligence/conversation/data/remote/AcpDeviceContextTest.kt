package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.protocol.RemoteProtocolException
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AcpDeviceContextTest : RemoteTimelineFixture() {
    private val user = listOf("messageId" to "question")
    private val image = acp("user_message_chunk", extra = user + ("content" to obj(
        "type" to "image", "id" to "photo", "name" to "图片", "mimeType" to "image/png",
        "source" to obj("kind" to "user"),
    )))
    private val attachment = MessagePart.Attachment(AttachmentDraftId(RemoteLocalIds.encode("photo")), "图片", "image/png")
    private val question = """<device_context>{"deviceId":"client","deviceName":"手机","source":"oai-android"}</device_context>原文"""

    private fun RemoteTimelineProjection.replayHistory(vararg records: JsonValue) = replayTimelinePage(
        RemoteHistoryPage(records.toList(), origin = RemoteHistoryOrigin.ACP_SESSION_HISTORY),
        mediaRead = 23L, requestCursor = null, inferTrailingActiveTurnAlias = false,
    ).page.messages

    @Test fun `同一页历史终态补帧不重复已显示的无编号用户消息`() {
        val projection = RemoteTimelineProjection(local, backend = "hermes")
        val first = acp("user_message_chunk", question)
        val terminal = acp("prompt_completed", extra = listOf("catchUp" to listOf(first)))
        val page = projection.replayHistory(first, terminal)
        assertEquals(listOf(listOf(MessagePart.Text("原文"))), page.map { it.parts })
    }

    @Test fun `历史补帧补齐无编号设备来源后不单独显示先前的半截标签`() {
        val projection = RemoteTimelineProjection(local, backend = "hermes")
        val first = acp("user_message_chunk", "<dev")
        val complete = acp("user_message_chunk", question)
        val terminal = acp("prompt_completed", extra = listOf("catchUp" to listOf(complete)))
        val page = projection.replayHistory(first, terminal)
        assertEquals(listOf(listOf(MessagePart.Text("原文"))), page.map { it.parts })
    }

    @Test fun `带读取标识的历史补帧能修正同编号实时消息`() {
        fun record(seq: Int, text: String) = event(seq, "user/message", obj(
            "id" to "question", "content" to listOf(obj("type" to "text", "text" to text, "source" to obj("kind" to "user"))),
        ))
        val projection = RemoteTimelineProjection(local, backend = "hermes")
        projection.accept(record(1, "前半"))
        assertEquals("前半", text(projection))
        val correction = record(2, "前半和后半")
        val page = projection.replayHistory(acp("prompt_completed", extra = listOf("catchUp" to listOf(correction))))
        assertEquals("前半和后半", text(projection))
        assertEquals("question", page.single().id)
    }

    @Test fun `空白文本块之后的来源分片从首个字符开始都不闪现`() {
        for (space in listOf("", " \n")) {
            val projection = RemoteTimelineProjection(local, backend = "hermes")
            projection.beginTurn("request")
            val chunks = listOf(space, "<dev", """ice_context>{"source":"oai-android"""",
                ""","deviceId":"client","deviceName":"手机"}</device_context>原文""")
            val events = chunks.flatMap { projection.accept(acp("user_message_chunk", it, user)) }
            val visible = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
            assertEquals(listOf(listOf(MessagePart.Text("原文"))), visible.map { it.message.parts })
        }
    }

    @Test fun `无编号的普通标签示例识别失败时保留每条原文`() {
        val examples = listOf(
            listOf("<device_context>{", """"foo":1}</device_context>"""),
            listOf("""<device_context>{"deviceId":""", "42}</device_context>"),
            listOf("""<device_context>{"deviceId":""", """"demo"} 这个字段是什么意思？"""),
            listOf("""<device_context>{"source":""", """"desktop"}</device_context> 这是示例"""),
        )
        for (chunks in examples) {
            val projection = RemoteTimelineProjection(local, backend = "hermes")
            projection.beginTurn("request")
            chunks.forEach { projection.accept(acp("user_message_chunk", it)) }
            projection.accept(acp("prompt_completed"))
            assertEquals(chunks, projection.rows.values.map { (it.parts.single() as MessagePart.Text).value })
        }
    }

    @Test fun `普通字段提问中的非标准对象不会触发协议告警而损坏的远端消息仍会告警`() {
        val warnings = mutableListOf<String>()
        val logger = Logger.getLogger("Remote")
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                if (record.message.startsWith("INVALID_WIRE_JSON")) warnings.add(record.message)
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        logger.addHandler(handler)
        try {
            val projection = RemoteTimelineProjection(local, backend = "hermes")
            projection.accept(acp("user_message_chunk", """<device_context>{"deviceId":"demo""""))
            projection.accept(acp("user_message_chunk", ", ...}</device_context> 这个字段是什么意思？"))
            projection.accept(acp("prompt_completed"))
            assertEquals(emptyList<String>(), warnings)
            assertThrows(RemoteProtocolException::class.java) { RemoteWireJson.parse("{") }
            assertEquals(1, warnings.size)
        } finally {
            logger.removeHandler(handler)
        }
    }

    @Test fun `无编号的字段示例在值中间切分后仍能完整阅读`() {
        val questions = listOf(
            """<device_context>{"deviceId":"demo"} 这个字段是什么意思？""",
            """<device_context>{"deviceId":"demo"} 以 {"a":1} 为例""",
            """<device_context>{"deviceId":"demo","deviceName":"desk","source":"other"} 这些字段是什么意思？""",
            """<device_context>{"deviceId":"demo","source":"oai-android"} 缺了哪个字段？""",
        )
        for (question in questions) {
            for (offset in question.indexOf("demo")..question.indexOf("demo") + 5) {
                val projection = RemoteTimelineProjection(local, backend = "hermes")
                projection.beginTurn("request")
                projection.accept(acp("user_message_chunk", question.take(offset)))
                projection.accept(acp("user_message_chunk", question.drop(offset)))
                projection.accept(acp("prompt_completed"))
                assertEquals(question, text(projection))
            }
        }
    }

    @Test fun `已含设备字段的截断来源遇到独立正文时不泄露后半段`() {
        val projection = RemoteTimelineProjection(local, backend = "hermes")
        projection.beginTurn("request")
        val chunks = listOf("<device_context>", """{"deviceId":"手机标识"""", """解释 {"a":1}""")
        chunks.forEach { projection.accept(acp("user_message_chunk", it)) }
        projection.accept(acp("prompt_completed"))
        assertEquals("""解释 {"a":1}""", text(projection))
    }

    @Test fun `异轮终态的用户补帧立即归还原轮且不冲掉当前来源`() {
        for (identity in listOf(emptyList(), user)) {
            val projection = RemoteTimelineProjection(local, backend = "hermes")
            projection.beginTurn("current")
            projection.accept(acp("user_message_chunk", """<device_context>{"deviceId":"client","""))
            val other = acp("user_message_chunk", "<", identity)
            val ended = projection.accept(acp("prompt_completed", extra = listOf(
                "turnId" to "earlier", "catchUp" to listOf(other),
            )))
            val users = ended.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
            assertEquals(listOf("earlier"), users.map { it.message.generationId })
            assertEquals(listOf(MessagePart.Text("<")), users.single().message.parts)
            projection.accept(acp("user_message_chunk", """"deviceName":"手机","source":"oai-android"}</device_context>原文"""))
            projection.accept(acp("prompt_completed"))
            assertEquals("<\n原文", text(projection))
            assertEquals(listOf("earlier", "current"), projection.rows.values.map { it.generationId })
        }
    }

    @Test fun `同轮补帧补齐无编号设备来源时不再显示实时前缀`() {
        val header = """<device_context>{"deviceId":"client","deviceName":"手机","source":"oai-android"}</device_context>"""
        for (offset in listOf(1, 13, 17, 27)) {
            val projection = RemoteTimelineProjection(local, backend = "hermes")
            projection.beginTurn("current")
            val first = acp("user_message_chunk", header.take(offset))
            val last = acp("user_message_chunk", header.drop(offset) + "原文")
            projection.accept(first)
            val events = projection.accept(acp("prompt_completed", extra = listOf("catchUp" to listOf(first, last))))
            val users = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
            assertEquals(listOf(listOf(MessagePart.Text("原文"))), users.map { it.message.parts })
            assertEquals("原文", text(projection))
        }
    }

    @Test fun `后续证明确为其他来源或自定义字段时保留无编号的普通原文`() {
        val cases = listOf(
            listOf("""<device_context>{"deviceId":"demo",""", """"tag":"reference"}</device_context>示例"""),
            listOf("""<device_context>{"deviceId":"demo",""", """"details":{"tag":"reference"}}</device_context>示例"""),
            listOf("""<device_context>{"deviceId":"demo",""", """"source":"oai-android","deviceName":"样机","tag":"reference"}</device_context>示例"""),
            listOf("""<device_context>{"deviceId":"de""", """mo","deviceName":"desk","source":"other"}</device_context>"""),
        )
        for (chunks in cases) {
            val projection = RemoteTimelineProjection(local, backend = "hermes")
            projection.beginTurn("request")
            chunks.forEach { projection.accept(acp("user_message_chunk", it)) }
            projection.accept(acp("prompt_completed"))
            assertEquals(chunks, projection.rows.values.map { (it.parts.single() as MessagePart.Text).value })
        }
    }

    @Test fun `已收到助手正文时补齐同轮来源且不重放其他消息`() {
        val header = """<device_context>{"source":"oai-android","deviceId":"client","deviceName":"手机"}</device_context>"""
        val first = acp("user_message_chunk", header.take(13))
        val last = acp("user_message_chunk", header.drop(13) + "原文")
        val merged = acp("user_message_chunk", header + "原文")
        for (chunks in listOf(listOf(first, last), listOf(merged))) {
            val projection = RemoteTimelineProjection(local, backend = "hermes")
            projection.beginTurn("current")
            projection.accept(first)
            val answer = acp("agent_message_chunk", "回答")
            projection.accept(answer)
            val replay = listOf(acp("user_message_chunk", "其他消息")) + chunks + answer
            projection.accept(acp("prompt_completed", extra = listOf("catchUp" to replay)))
            val rows = projection.rows.values
            assertEquals(listOf(MessagePart.Text("原文")), rows.single { it.sender == "user" }.parts)
            assertEquals(listOf(MessagePart.Text("回答")), rows.single { it.sender == "assistant" }.parts)
        }
    }

    @Test fun `同轮已显示的来源补帧不能认领后来的小于号`() {
        val projection = RemoteTimelineProjection(local, backend = "hermes")
        projection.beginTurn("current")
        val question = acp("user_message_chunk",
            """<device_context>{"source":"oai-android","deviceId":"client","deviceName":"手机"}</device_context>原文""")
        val answer = acp("agent_message_chunk", "回答")
        projection.accept(question)
        projection.accept(acp("user_message_chunk", "<"))
        projection.accept(answer)
        projection.accept(acp("prompt_completed", extra = listOf("catchUp" to listOf(question, answer))))
        val users = projection.rows.values.filter { it.sender == "user" }
        assertEquals(listOf("原文", "<"), users.map { (it.parts.single() as MessagePart.Text).value })
    }

    @Test fun `设备来源截断时保留同条用户消息里的图片和后续说明`() {
        val projection = RemoteTimelineProjection(local, backend = "hermes")
        projection.beginTurn("request")
        val partial = acp("user_message_chunk", """<device_context>{"deviceId":"a"""", user)
        val events = projection.accept(partial) + projection.accept(image) +
            projection.accept(acp("user_message_chunk", "图中是什么", user)) +
            projection.accept(acp("prompt_completed"))
        val visible = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().map { it.message }
        assertEquals(listOf(attachment, MessagePart.Text("图中是什么")), visible.lastOrNull()?.parts)
        assertEquals(1, projection.rows.size)
    }
}
