package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.data.remote.HarnessSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionOption
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.conversation.state.toWorkbenchEntry
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 只替换远端通道，用会话历史的真实调用和结果恢复工作台原生问答卡。 */
class HarnessQuestionHistoryTest {
    private val id = RemoteLocalIds.encode("thread")

    private fun TestScope.repository(host: Host): RemoteConversationRepository {
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), "account", "host", BackendId("harness"), "space")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "工作区"), "workspace")
        return RemoteConversationRepository(HarnessSessionCarrier(host), workspace, backgroundScope, { id })
    }

    @Test fun `冷重开时按原生调用编号恢复工具确认的问答且不提供提交入口`() = runTest {
        val host = Host()
        val repo = repository(host)
        try {
            val entries = repo.timeline(id, PageRequest()).messages.map {
                it.toWorkbenchEntry(false, it.generationId, null, emptyList())
            }
            val items = TimelineDisplayModel().build(entries, threadId = id)
            val answered = items.filterIsInstance<TimelineDisplayItem.Question>().single().card
            assertEquals(AgentQuestionState.ANSWERED, answered.state)
            assertEquals("选择模块", answered.form.questions.single().prompt)
            assertEquals(listOf(AgentQuestionAnswer("modules", listOf("界面", "网络"), "自定义")), answered.answers)
            assertFalse(answered.canSubmit || answered.canCancel)
        } finally {
            repo.close()
        }
    }

    @Test fun `后到的工具确认只补全原调用位置上已关闭的提问卡`() {
        val arguments = """{"questions":[{"id":"language","question":"选择语言","options":[{"label":"中文"}]}]}"""
        val result = """{"answers":[{"id":"language","selected":["中文"]}]}"""
        val step = NativeExecutionStep("call", "event", "ask_user_question", arguments, result, NativeExecutionStatus.COMPLETED)
        val entry = TimelineEntry("工具位置", "assistant", "", false, 5, false, null,
            generationId = "turn", executionSteps = listOf(step))
        val form = AgentQuestionForm(questions = listOf(AgentQuestionItem("language", "选择语言",
            options = listOf(AgentQuestionOption("中文", "中文")))))
        val previous = AgentQuestionCard(AgentQuestionId("原邀请"), "会话", form, 7, AgentQuestionState.CLOSED, anchorMessageId = entry.key)
        val other = previous.copy(id = AgentQuestionId("前一轮"), requestedAt = 1, anchorMessageId = "更早的位置")
        val items = TimelineDisplayModel().build(listOf(entry), threadId = "会话", agentQuestions = listOf(other, previous))
        val cards = items.filterIsInstance<TimelineDisplayItem.Question>().map { it.card }
        assertEquals(listOf(other.id, previous.id), cards.map { it.id })
        assertEquals(other, cards.first())
        val settled = cards.last()
        assertEquals(previous.anchorMessageId, settled.anchorMessageId)
        assertEquals(AgentQuestionState.ANSWERED, settled.state)
        assertEquals(listOf(AgentQuestionAnswer("language", listOf("中文"))), settled.answers)
        assertFalse(settled.canSubmit || settled.canCancel)
    }

    @Test fun `计时提问重连先收到待答邀请再读到同一调用的答案时只保留已回答原卡`() = runTest {
        val host = Host()
        val repo = repository(host)
        try {
            val entries = repo.timeline(id, PageRequest()).messages.map {
                it.toWorkbenchEntry(false, it.generationId, null, emptyList())
            }
            host.pending()
            val original = repo.observeAgentQuestions(id).first { it.isNotEmpty() }
            val items = TimelineDisplayModel().build(entries, threadId = id, agentQuestions = original)
            val answered = items.filterIsInstance<TimelineDisplayItem.Question>().single().card
            assertEquals(original.single().id, answered.id)
            assertEquals(AgentQuestionState.ANSWERED, answered.state)
            assertEquals(listOf(AgentQuestionAnswer("modules", listOf("界面", "网络"), "自定义")), answered.answers)
            assertFalse(answered.canSubmit || answered.canCancel)
        } finally {
            repo.close()
        }
    }

    @Test fun `敏感回答不进入历史工具输出且同批普通答案仍可恢复`() = runTest {
        val host = Host(includeSecret = true)
        val repo = repository(host)
        try {
            val page = repo.timeline(id, PageRequest())
            assertFalse(page.messages.any { row -> row.executionSteps.any { "私密答案" in it.output.orEmpty() } })
            val entries = page.messages.map { it.toWorkbenchEntry(false, it.generationId, null, emptyList()) }
            val questions = TimelineDisplayModel().build(entries, threadId = id).filterIsInstance<TimelineDisplayItem.Question>()
            assertEquals(listOf(AgentQuestionAnswer("modules", listOf("界面", "网络"), "自定义")), questions.single().card.answers)
        } finally {
            repo.close()
        }
    }

    @Test fun `迟答随会话存档重开只回填原始工具并忽略同文普通消息`() = runTest {
        val host = Host(late = true)
        val repo = repository(host)
        try {
            repeat(2) {
                val entries = repo.timeline(id, PageRequest()).messages.map { it.toWorkbenchEntry(false, it.generationId, null, emptyList()) }
                val questions = TimelineDisplayModel().build(entries, threadId = id).filterIsInstance<TimelineDisplayItem.Question>()
                assertEquals(listOf(AgentQuestionAnswer("modules", listOf("界面", "网络"), "自定义")), questions.single().card.answers)
                assertEquals(1, entries.count { it.isUser })
            }
        } finally {
            repo.close()
        }
    }

    @Test fun `跨页迟答向前加载后只回填普通题的已确认答案`() = runTest {
        val host = Host(includeSecret = true, late = true, paged = true)
        val repo = repository(host)
        try {
            val recent = repo.readRecentHistory(id)
            assertFalse(recent.messages.any { it.executionSteps.isNotEmpty() })
            val page = repo.readOlderHistory(id, requireNotNull(recent.nextCursor))
            val entries = page.messages.map { it.toWorkbenchEntry(false, it.generationId, null, emptyList()) }
            val questions = TimelineDisplayModel().build(entries, threadId = id).filterIsInstance<TimelineDisplayItem.Question>()
            assertEquals(listOf(AgentQuestionAnswer("modules", listOf("界面", "网络"), "自定义")), questions.single().card.answers)
            assertFalse(page.messages.any { row -> row.executionSteps.any { "私密答案" in it.output.orEmpty() } })
        } finally {
            repo.close()
        }
    }

    @Test fun 全部为敏感题时即时和迟到的确认都只恢复已回答状态() = runTest {
        for (late in listOf(false, true)) {
            val repo = repository(Host(onlySecret = true, late = late))
            try {
                val page = repo.timeline(id, PageRequest())
                assertFalse(page.messages.any { row -> row.executionSteps.any { "私密答案" in it.output.orEmpty() } })
                val entries = page.messages.map { it.toWorkbenchEntry(false, it.generationId, null, emptyList()) }
                val items = TimelineDisplayModel().build(entries, threadId = id)
                val cards = items.filterIsInstance<TimelineDisplayItem.Question>().map { it.card }
                assertEquals(listOf(AgentQuestionState.ANSWERED), cards.map { it.state })
                assertEquals(emptyList<AgentQuestionAnswer>(), cards.single().answers)
                assertFalse(cards.single().canSubmit)
            } finally {
                repo.close()
            }
        }
    }

    @Test fun 全敏感问卷的空回执不能当作已确认回答() = runTest {
        val repo = repository(Host(onlySecret = true, emptyReceipt = true))
        try {
            val page = repo.timeline(id, PageRequest())
            val entries = page.messages.map { it.toWorkbenchEntry(false, it.generationId, null, emptyList()) }
            val items = TimelineDisplayModel().build(entries, threadId = id)
            assertFalse(items.filterIsInstance<TimelineDisplayItem.Question>().any { it.card.state == AgentQuestionState.ANSWERED })
        } finally {
            repo.close()
        }
    }

    private class Host(
        private val onlySecret: Boolean = false, private val includeSecret: Boolean = onlySecret,
        private val late: Boolean = false, private val paged: Boolean = false,
        private val emptyReceipt: Boolean = false,
    ) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "conn", 1)
        override val capabilities = setOf("harness.remote.v3")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        override suspend fun close() = Unit
        private lateinit var stream: String

        suspend fun pending() {
            val question = obj("id" to "modules", "question" to "选择模块", "multiSelect" to true,
                "options" to listOf(obj("label" to "界面"), obj("label" to "网络")))
            val active = obj("callId" to "call", "state" to "open", "questions" to listOf(question))
            val view = obj("active" to listOf(active), "settled" to emptyList<Any>())
            val frame = obj("type" to "projection", "sessionId" to "thread", "key" to "userQuestions", "value" to view, "seq" to 2)
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to stream, "hasValue" to true, "value" to frame)))
        }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (JsonFields.string(params, "endpoint") == "session/follow") stream = requireNotNull(JsonFields.string(params, "streamId"))
            if (JsonFields.string(params, "endpoint") != "session/page") return obj("ok" to true)
            val arguments = items("questions",
                """{"id":"token","question":"密钥","isSecret":true}""",
                """{"id":"modules","question":"选择模块","multi_select":true,"options":[{"label":"界面"},{"label":"网络"}]}""",
            )
            val result = if (emptyReceipt) """{"answers":[]}""" else items("answers",
                """{"id":"token","selected":[],"custom":"私密答案"}""",
                """{"id":"modules","selected":["界面","网络"],"custom":"自定义"}""",
            )
            val output = if (late) """{"pending":true,"callId":"call"}""" else result
            val records = listOf(
                event(1, "turn/start", obj("turn" to 1)),
                event(2, "tool/call", obj("callId" to "call", "name" to "ask_user_question", "arguments" to arguments)),
                event(3, "tool/result", obj("message" to obj(
                    "id" to "tool-message", "role" to "tool", "toolCallId" to "call", "source" to obj("kind" to "tool", "callId" to "call"),
                    "content" to listOf(obj("type" to "text", "text" to output)),
                ))),
                event(4, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed"))),
            )
            val replies = if (late) lateReplies(arguments, result) else emptyList()
            return historyPage(params, records, replies)
        }

        private fun items(key: String, secret: String, plain: String): String {
            val rows = when {
                onlySecret -> secret
                includeSecret -> "$secret,$plain"
                else -> plain
            }
            return """{"$key":[$rows]}"""
        }

        private fun historyPage(params: JsonValue.JObject, records: List<JsonValue>, replies: List<JsonValue>): JsonValue {
            val request = JsonFields.obj(JsonFields.field(params, "payload"))?.let { JsonFields.obj(JsonFields.field(it, "args")) }
                ?.let { JsonFields.obj(JsonFields.field(it, "request")) }
            val first = paged && JsonFields.long(request, "beforeSeq") == null
            val visible = if (!paged) records + replies else if (first) replies else records + replies.first()
            return obj("ok" to true, "value" to obj("cursor" to records.size + replies.size, "records" to visible, "hasMore" to first))
        }

        private fun lateReplies(arguments: String, result: String): List<JsonValue> {
            val body = """{"kind":"answer_to_pending_question","tool":"ask_user_question","callId":"call",${arguments.drop(1).dropLast(1)},${result.drop(1)}"""
            val text = listOf(obj("type" to "text", "text" to body))
            val source = obj("kind" to "user-question-reply", "callId" to "call", "outcome" to "answered")
            return listOf(
                event(5, "turn/start", obj("turn" to 2)),
                event(6, "user/message", obj("id" to "human", "source" to obj("kind" to "user"),
                    "content" to if (includeSecret) listOf(obj("type" to "text", "text" to "普通消息")) else text)),
                event(7, "user/message", obj("id" to "late", "source" to source, "content" to text)),
                event(8, "assistant/message", obj("id" to "reply", "content" to listOf(obj("type" to "text", "text" to "已收到")))),
                event(9, "turn/end", obj("turn" to 2, "reason" to obj("kind" to "completed"))),
            )
        }

        private fun event(seq: Int, type: String, data: JsonValue) =
            obj("type" to "event", "event" to obj("seq" to seq, "type" to type, "time" to 1000, "data" to data))

        private fun obj(vararg fields: Pair<String, Any>) = Json.of(mapOf(*fields)) as JsonValue.JObject
    }
}
