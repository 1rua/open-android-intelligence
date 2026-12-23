package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpHistoryRepositoryTest {
    private val native = "fixture-session"
    private val local = RemoteLocalIds.encode(native)
    private val firstTool = "工具 read-1 read_file COMPLETED 第一行"
    private val secondTool = "工具 read-2 read_file COMPLETED 第二行"
    private val fullTranscript = listOf(
        "user 打开示例文件。", "assistant 我先查看文件。", firstTool, "assistant 读取完成。",
        "user 再查第二个文件。", "assistant 继续查看。", secondTool, "assistant 第二次读取完成。",
    )

    @Test fun `OpenCode 归档加载显示两轮正文和配对的工具结果且重读不重复`() = runTest {
        assertArchiveReplay("opencode")
    }

    @Test fun `读取上次临时回复证据失败时仍能打开 Hermes 会话`() = runTest {
        val carrier = AcpSessionCarrier(HistoryChannel("hermes", hostHistory("hermes")), "hermes")
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local },
            readPriorStreams = { throw java.io.IOException("模拟读取证据失败") })
        try {
            assertEquals(fullTranscript, repository.timeline(local, PageRequest()).messages.transcript())
        } finally { repository.close() }
    }

    @Test fun `Hermes 归档加载显示两轮正文和配对的工具结果且重读不重复`() = runTest {
        assertArchiveReplay("hermes")
    }

    @Test fun `可信归档仍过滤明确隐藏或来源冲突的正文并清洗上下文`() = runTest {
        val response = hostHistory("opencode").mapArchiveMessages { message ->
            if (message.text("id")?.endsWith(":19") == true) {
                message.replacing("metadata", obj("visibility" to "model_only"))
            } else {
                val wrongSource = if (message.text("role") == "user") "model" else "user"
                val clean = message.requiredArray("content").single().requiredText("text")
                message.replacing("content", JsonValue.JArray(listOf(
                    obj("type" to "text", "text" to "<system-reminder>内部消息</system-reminder>\n$clean"),
                    obj("type" to "text", "text" to "隐藏块", "_meta" to obj("visibility" to "model_only")),
                    obj("type" to "text", "text" to "冲突块", "source" to obj("kind" to wrongSource)),
                )))
            }
        }
        withRepository("opencode", response) { repo ->
            assertEquals(fullTranscript.dropLast(1), repo.timeline(local, PageRequest()).messages.transcript())
        }
    }

    @Test fun `历史接口返回的记录缺少归档形态或外层身份时不继承正文来源`() = runTest {
        val archive = hostHistory("opencode")
        val noSurface = archive.replacing("events", JsonValue.JArray(archive.requiredArray("events").map { record ->
            val event = requireNotNull(record.at("event"))
            record.replacing("event", event.replacing("surfaceOp", null))
        }))
        val noRole = archive.mapArchiveMessages { it.replacing("role", null) }
        val wrongSource = archive.mapArchiveMessages { message ->
            val wrongKind = if (message.text("role") == "user") "model" else "assistant"
            message.replacing("source", obj("kind" to wrongKind))
        }
        for ((case, response) in listOf("缺少追加标记" to noSurface, "缺少明确角色" to noRole, "外层来源不匹配" to wrongSource)) {
            withRepository("opencode", response) { repo ->
                assertEquals(case, listOf(firstTool, secondTool), repo.timeline(local, PageRequest()).messages.transcript())
            }
        }
    }

    @Test fun `归档消息只继承同一会话和后端的正文来源`() = runTest {
        val response = hostHistory("opencode").mapArchiveMessages { message ->
            if (message.text("role") == "user") {
                val foreignId = message.requiredText("id").replace(native, "another-session")
                message.replacing("id", JsonValue.JString(foreignId))
            } else {
                message.replacing("source", obj("kind" to "model", "provider" to "another-backend"))
            }
        }
        withRepository("opencode", response) { repo ->
            assertEquals(listOf(firstTool, secondTool), repo.timeline(local, PageRequest()).messages.transcript())
        }
    }

    @Test fun `相同归档记录从普通历史入口进入时不继承正文来源`() = runTest {
        withRepository("opencode", hostHistory("opencode"), useArchiveCarrier = false) { repo ->
            assertEquals(listOf(firstTool, secondTool), repo.timeline(local, PageRequest()).messages.transcript())
        }
    }

    @Test fun `较早轮次在下拉时从同一次 ACP 回放展开`() = runTest {
        val response = hostHistory("opencode")
        val records = response.requiredArray("events")
        val separated = records.take(11) + List(50) { obj("type" to "header") } + records.drop(11)
        withRepository("opencode", response.replacing("events", JsonValue.JArray(separated))) { repo ->
            val page = repo.readRecentHistory(local)
            assertEquals(fullTranscript.takeLast(4), page.messages.transcript())
            val older = repo.readOlderHistory(local, requireNotNull(page.nextCursor))
            assertEquals(fullTranscript.take(4), older.messages.transcript())
        }
    }

    @Test fun `活动状态缺失或正在生成时保留上一轮而不相信历史合成的结束事件`() = runTest {
        val response = hostHistory("opencode")
        for (running in listOf(null, JsonValue.JBool(true))) {
            withRepository("opencode", response.replacing("running", running)) { repo ->
                val page = repo.readRecentHistory(local)
                assertEquals("opencode-history:$native:2", page.recentTurnStartId)
                assertEquals(fullTranscript, page.messages.transcript())
                assertEquals(emptyList<String>(), page.earlierTurnStartIds)
            }
        }
    }

    private suspend fun TestScope.assertArchiveReplay(backend: String) =
        withRepository(backend, hostHistory(backend)) { repo ->
            val first = repo.timeline(local, PageRequest()).messages
            assertEquals(backend, fullTranscript, first.transcript())
            val again = repo.timeline(local, PageRequest()).messages
            assertEquals(fullTranscript, again.transcript())
            assertEquals(first.map { it.id }.toSet(), again.map { it.id }.toSet())
        }

    private fun List<TimelineMessage>.transcript(): List<String> = sortedBy { it.orderSequence }.flatMap { row ->
        val text = row.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
        listOfNotNull(text.takeIf { it.isNotEmpty() }?.let { "${row.sender} $it" }) + row.executionSteps.map {
            "工具 ${it.stepId} ${it.toolName} ${it.status} ${it.output}"
        }
    }

    private fun hostHistory(backend: String): JsonValue {
        // 用 Host 的 ACP 历史聚合器回放合成分片产生两轮记录。另一后端复用回包结构和消息内容。
        val resource = requireNotNull(javaClass.classLoader?.getResourceAsStream("remote-acp-history/two-turns.json"))
        return Json.parse(resource.bufferedReader().use { it.readText() }.replace("opencode", backend))
    }

    private fun JsonValue.mapArchiveMessages(update: (JsonValue) -> JsonValue): JsonValue {
        val changed = requiredArray("events").map { record ->
            val event = requireNotNull(record.at("event"))
            val data = requireNotNull(event.at("data"))
            val updated = when (event.text("type")) {
                "user/message" -> update(data)
                "assistant/message" -> data.replacing("message", update(requireNotNull(data.at("message"))))
                else -> return@map record
            }
            record.replacing("event", event.replacing("data", updated))
        }
        return replacing("events", JsonValue.JArray(changed))
    }

    private fun JsonValue.replacing(key: String, value: JsonValue?): JsonValue.JObject =
        JsonValue.JObject(objectValue().fields.filterNot { it.first == key } + listOfNotNull(value?.let { key to it }))

    private suspend fun TestScope.withRepository(
        backend: String,
        response: JsonValue,
        useArchiveCarrier: Boolean = true,
        verify: suspend (RemoteConversationRepository) -> Unit,
    ) {
        val acp = AcpSessionCarrier(HistoryChannel(backend, response), backend)
        val carrier = if (useArchiveCarrier) acp else object : RemoteSessionCarrier by acp {
            override suspend fun history(sessionId: String, page: PageRequest): RemoteHistoryPage =
                RemoteHistoryPage(acp.history(sessionId, page).records, activityKnown = false)
        }
        val repo = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local })
        try {
            verify(repo)
        } finally {
            repo.close()
        }
    }

    private inner class HistoryChannel(private val backend: String, private val response: JsonValue) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.$backend.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private lateinit var request: JsonValue

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue = when (method) {
            "agent.acp.call" -> {
                assertEquals("dsh/workspaceList", params.text("method"))
                JsonValue.JArray(listOf(obj("path" to "/workspace")))
            }
            "agent.acp.transfer.chunk" -> {
                request = Json.parse(Base64.getDecoder().decode(params.requiredText("data")).decodeToString())
                obj()
            }
            "agent.acp.transfer.commit" -> {
                assertEquals("dsh/sessionHistory", request.text("method"))
                assertEquals(native, request.at("params")?.text("sessionId"))
                assertEquals(backend, request.at("params")?.text("backend"))
                obj("kind" to "inline", "response" to response)
            }
            "agent.acp.stream.open", "agent.acp.stream.close", "agent.acp.transfer.open", "agent.acp.transfer.close" -> obj()
            else -> error("未预期的测试 RPC 方法 $method")
        }

        override suspend fun close() = Unit
    }
}
