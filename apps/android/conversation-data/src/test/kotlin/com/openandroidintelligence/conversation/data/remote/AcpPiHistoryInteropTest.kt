package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationFailureException
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationHistoryFailureException
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.completeTimeline
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpPiHistoryInteropTest {
    @Test fun `另一连接持有Pi会话时仍可独立读取历史并在释放后重开订阅`() = runTest {
        val channel = PiChannel(historyFixture(TOOL_OUTPUT))
        channel.streamError = RemoteRpcException("CURSOR_SESSION_OWNED", origin = RemoteRpcFailureOrigin.REMOTE)
        val carrier = AcpSessionCarrier(channel, "pi")
        val id = RemoteLocalIds.encode(SESSION)
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { id })
        try {
            val scope = ConversationScope("profile", "https://remote.example", "account", "install")
            val conversation = repository.listConversations(scope, PageRequest()).conversations.single()
            val result = runCatching { repository.timeline(conversation.id.value, PageRequest()) }
            assertEquals("订阅拒绝后仍应发出一次已授权的历史读取", 1, channel.historyReads)
            val page = result.getOrThrow()
            assertEquals(listOf("查看样例文件", "已查看样例文件。", "请概括结果", "结果是一行样例。"),
                page.messages.flatMap { it.parts.filterIsInstance<MessagePart.Text>() }.map { it.value })
            assertEquals(TOOL_OUTPUT, page.messages.flatMap { it.executionSteps }.single { it.toolName == "read" }.output)
            val streamFailure = requireNotNull(repository.streamFailureDetail.first()).failure
            assertEquals(ConversationFailureOrigin.REMOTE, streamFailure.origin)
            assertEquals("CURSOR_SESSION_OWNED", streamFailure.code)

            val sendFailure = assertFailsWith<ConversationFailureException> {
                repository.submitMessage(id, OutgoingMessage(ClientMessageId("attempt"), "继续"))
            }.failure
            assertEquals("CURSOR_SESSION_OWNED", sendFailure.code)

            channel.streamError = null
            val reread = repository.timeline(id, PageRequest())
            assertEquals(page.messages.map { it.id }, reread.messages.map { it.id })
            repository.timeline(id, PageRequest())
            assertEquals(3, channel.streamOpenIds.size)
            assertEquals(3, channel.streamOpenIds.distinct().size)
            assertEquals(3, channel.historyReads)
            assertEquals(null, repository.streamFailureDetail.first())
        } finally {
            repository.close()
        }
    }

    @Test fun `非Pi载体、权限拒绝与本地开流失败不读历史`() = runTest {
        val remoteOwned = RemoteRpcException("CURSOR_SESSION_OWNED", origin = RemoteRpcFailureOrigin.REMOTE)
        val localOwned = RemoteRpcException("CURSOR_SESSION_OWNED")
        val remoteDenied = RemoteRpcException("ACP_WORKSPACE_UNAVAILABLE", origin = RemoteRpcFailureOrigin.REMOTE)
        val disconnected = RemoteRpcException("TRANSPORT_CLOSED", origin = RemoteRpcFailureOrigin.LOCAL_TRANSPORT)
        val cases = listOf("pi" to localOwned, "pi" to remoteDenied, "pi" to disconnected, "opencode" to remoteOwned)
        for ((backend, rejection) in cases) {
            val channel = PiChannel(historyFixture(TOOL_OUTPUT), backend = backend).apply { streamError = rejection }
            val carrier = AcpSessionCarrier(channel, backend)
            val id = RemoteLocalIds.encode(SESSION)
            val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { id })
            try {
                val failure = assertFailsWith<ConversationFailureException> { repository.timeline(id, PageRequest()) }.failure
                assertEquals(rejection.code, failure.code)
                assertEquals(rejection.origin.name, failure.origin.name)
                assertEquals(0, channel.historyReads)
            } finally {
                repository.close()
            }
        }
    }

    @Test fun `Pi 完整历史在宿主报告游标过期后从首页重读`() = runTest {
        val expired = RemoteRpcException("CURSOR_EXPIRED", origin = RemoteRpcFailureOrigin.REMOTE)
        val channel = PiChannel(historyFixture(TOOL_OUTPUT), historyError = { attempt -> expired.takeIf { attempt == 1 } })
        val carrier = AcpSessionCarrier(channel, "pi")
        val id = RemoteLocalIds.encode(SESSION)
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { id })
        try {
            val timeline = repository.completeTimeline(id)
            assertTrue(timeline.hasCompleteHistory)
            assertEquals(2, channel.historyReads)
            assertEquals(listOf("查看样例文件", "已查看样例文件。", "请概括结果", "结果是一行样例。"),
                timeline.messages.flatMap { it.parts.filterIsInstance<MessagePart.Text>() }.map { it.value })
        } finally {
            repository.close()
        }
    }

    @Test fun `打开Pi历史直接显示多轮正文与工具结果`() = runTest {
        for (chunked in listOf(false, true)) {
            val toolOutput = if (chunked) "$TOOL_OUTPUT\n${"样".repeat(INLINE_BYTES / 3 + 1)}\n分片结束" else TOOL_OUTPUT
            val channel = PiChannel(historyFixture(toolOutput))
            val carrier = AcpSessionCarrier(channel, "pi")
            val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null })
            try {
                val scope = ConversationScope("profile", "https://remote.example", "account", "install")
                val conversation = repository.listConversations(scope, PageRequest()).conversations.single()
                val page = repository.timeline(conversation.id.value, PageRequest())
                assertTrue(page.hasCompleteHistory)
                assertEquals(listOf(
                    "user" to "查看样例文件",
                    "assistant" to "已查看样例文件。",
                    "user" to "请概括结果",
                    "assistant" to "结果是一行样例。",
                ), page.messages.flatMap { message ->
                    message.parts.filterIsInstance<MessagePart.Text>().map { message.sender to it.value }
                })
                val tool = page.messages.flatMap { it.executionSteps }.single { it.toolName == "read" }
                assertTrue("应保留完整工具结果", tool.output == toolOutput)
                assertEquals(if (chunked) 5 else 0, channel.historyChunksRead)
            } finally {
                repository.close()
            }
        }
    }

    @Test fun `Pi历史仅补未标记的正文并保留已有可见性规则`() = runTest {
        fun text(value: String, vararg fields: Pair<String, Any?>) = obj("type" to "text", "text" to value, *fields)
        val history = obj("events" to listOf(
            messageRecord(0, "user", listOf(
                text("<environment_context><cwd>/fixture</cwd></environment_context>\n有效输入", "source" to null),
                text("仅供模型", "visibility" to "model_only"),
                text("矛盾来源", "source" to obj("kind" to "model")),
                text("有明确来源", "source" to obj("kind" to "user")),
            )),
            messageRecord(1, "assistant", listOf(
                obj("type" to "reasoning", "text" to "整理步骤"),
                text("正常回复", "optionalExtension" to null),
                text("不应显示的助手正文", "_meta" to obj("isMeta" to true)),
                text("矛盾角色", "role" to "user"),
            )),
            messageRecord(2, "assistant", listOf(text("其他后端回复")), provider = "other"),
            messageRecord(3, "user", listOf(text("块内有来源", "source" to obj("kind" to "user"))), hasSource = false),
            messageRecord(4, "assistant", listOf(text("整条事件隐藏")), hasSource = false, eventVisibility = "model_only"),
            obj("method" to "session/update", "params" to obj("sessionId" to SESSION,
                "update" to obj("sessionUpdate" to "user_message_chunk", "content" to text("未授权的原始帧")))),
        ))
        val carrier = AcpSessionCarrier(PiChannel(history), "pi")
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null })
        try {
            val page = repository.timeline(RemoteLocalIds.encode(SESSION), PageRequest())
            val text = page.messages.flatMap { it.parts.filterIsInstance<MessagePart.Text>() }.map { it.value }
            assertEquals(listOf("有效输入有明确来源", "正常回复", "块内有来源"), text)
            assertEquals(listOf("整理步骤"), page.messages.flatMap { it.reasoning }.map { it.text })
        } finally {
            repository.close()
        }
    }

    @Test fun `Pi历史可由助手开场并保留工具的最终结果`() = runTest {
        // 固定 Host eef232d2c 将合成通知转成历史，含额外通知和覆盖临时完成状态的工具更新。
        val reply = RemoteWireJson.parse(readFixture("pi-history-assistant-first.json"))
        val carrier = AcpSessionCarrier(PiChannel(reply), "pi")
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null })
        try {
            val page = repository.timeline(RemoteLocalIds.encode(SESSION), PageRequest())
            val text = page.messages.flatMap { it.parts.filterIsInstance<MessagePart.Text>() }.map { it.value }
            assertEquals(listOf("已恢复之前的状态。", "再检查设置", "我来检查。", "无法读取设置。", "知道了", "好的。"), text)
            assertEquals(listOf("先整理已保存的状态"), page.messages.flatMap { it.reasoning }.map { it.text })
            val tool = page.messages.flatMap { it.executionSteps }.single { it.toolName == "read" }
            assertEquals("设置文件不存在", tool.output)
            assertEquals(NativeExecutionStatus.FAILED, tool.status)
        } finally {
            repository.close()
        }
    }

    @Test fun `Pi历史把不匹配的身份和无法解析的正文报告为错误`() = runTest {
        for (result in listOf(
            obj("events" to null),
            obj("events" to listOf(messageRecord(0, "user", listOf(obj("type" to "text", "text" to 42))))),
            obj("events" to listOf(messageRecord(0, "user", listOf(JsonValue.JNumber("42"))))),
            obj("events" to listOf(messageRecord(0, "assistant", listOf(obj("type" to "text", "text" to 42,
                "source" to obj("kind" to "model")))))),
            obj("events" to listOf(messageRecord(0, "user", listOf(obj("type" to "text", "text" to "来源缺失")), hasSource = false))),
            obj("events" to listOf(messageRecord(0, "user", listOf(obj("type" to "text", "text" to "正文")), id = "pi-history:other:0"))),
            obj("events" to listOf(messageRecord(0, "assistant", listOf(obj("type" to "text", "text" to "回复")), id = "pi-history:$SESSION:1"))),
        )) {
            val carrier = AcpSessionCarrier(PiChannel(result), "pi")
            assertEquals("REMOTE_INVALID_RESPONSE", assertFailsWith<RemoteSessionException> {
                carrier.history(SESSION, PageRequest())
            }.code)
        }
        val channel = PiChannel(obj(), historyError = { RemoteRpcException("ACP_WORKSPACE_UNAVAILABLE") })
        assertEquals("ACP_WORKSPACE_UNAVAILABLE", assertFailsWith<RemoteRpcException> {
            AcpSessionCarrier(channel, "pi").history(SESSION, PageRequest())
        }.code)
        assertTrue(AcpSessionCarrier(PiChannel(obj("events" to emptyList<JsonValue>())), "pi")
            .history(SESSION, PageRequest()).records.isEmpty())
    }

    @Test fun `Pi已识别持久消息严格校验归档身份序号和时间`() = runTest {
        val malformed = listOf(
            messageRecord(2, "user", listOf(obj("type" to "text", "text" to "正文")),
                id = "other-history:$SESSION:2"),
            messageRecord(2, "user", listOf(obj("type" to "text", "text" to "正文")),
                id = "pi-history:other:2"),
            messageRecord(2, "user", listOf(obj("type" to "text", "text" to "正文")), id = null),
            messageRecord(2, "user", listOf(obj("type" to "text", "text" to "正文")),
                id = "pi-history:$SESSION:3"),
            messageRecord(JsonValue.JNumber("2.5"), "user", listOf(obj("type" to "text", "text" to "正文")),
                id = "pi-history:$SESSION:2"),
            messageRecord(2, "user", listOf(obj("type" to "text", "text" to "正文")),
                time = JsonValue.JNumber("0.5")),
            messageRecord(2, "assistant", listOf(obj("type" to "text", "text" to "回复")),
                time = JsonValue.JNumber("9223372036854775808")),
        )
        for (record in malformed) {
            assertHistoryFailure(PiChannel(obj("events" to listOf(record))),
                ConversationFailureOrigin.LOCAL, "REMOTE_INVALID_RESPONSE")
        }
    }

    @Test fun `Pi未知持久类型和旧ACP通知保持兼容`() = runTest {
        val unknown = obj("type" to "event", "event" to obj(
            "type" to "future/message", "seq" to "unknown", "time" to "unknown", "data" to obj(),
        ))
        val legacy = obj("method" to "session/update", "params" to obj(
            "sessionId" to SESSION, "update" to obj("sessionUpdate" to "user_message_chunk"),
        ))
        val records = AcpSessionCarrier(PiChannel(obj("events" to listOf(unknown, legacy))), "pi")
            .history(SESSION, PageRequest()).records
        assertEquals(listOf(unknown, legacy), records)
    }

    @Test fun `Pi工具事件的畸形回放数字也报告格式错误`() = runTest {
        val fraction = JsonValue.JNumber("0.5")
        for ((time, turn) in listOf(fraction to JsonValue.JNumber("1"), JsonValue.JNumber("0") to fraction)) {
            val tool = obj("type" to "event", "event" to obj(
                "type" to "tool/call", "seq" to 2, "time" to time,
                "data" to obj("turn" to turn, "step" to 1, "callId" to "read", "name" to "read", "arguments" to "{}"),
            ))
            assertHistoryFailure(PiChannel(obj("events" to listOf(tool))),
                ConversationFailureOrigin.LOCAL, "REMOTE_INVALID_RESPONSE")
        }
    }

    @Test fun `Pi 历史中的畸形事件报告格式错误`() = runTest {
        val malformed = listOf(
            JsonValue.JNumber("42"),
            obj(),
            obj("type" to "event", "event" to 42),
            obj("type" to "event", "event" to obj("type" to "assistant/message", "data" to obj())),
        )
        for (record in malformed) {
            assertHistoryFailure(PiChannel(obj("events" to listOf(record))),
                ConversationFailureOrigin.LOCAL, "REMOTE_INVALID_RESPONSE")
        }
    }

    @Test fun `Pi历史正文格式错误和Host拒绝保留各自来源`() = runTest {
        val badRecord = messageRecord(0, "user", listOf(obj("type" to "text", "text" to 42)))
        assertHistoryFailure(PiChannel(obj("events" to listOf(badRecord))),
            ConversationFailureOrigin.LOCAL, "REMOTE_INVALID_RESPONSE")
        val rejected = RemoteRpcException("ACP_WORKSPACE_UNAVAILABLE", origin = RemoteRpcFailureOrigin.REMOTE)
        val unauthorized = PiChannel(obj(), historyError = { rejected }).apply {
            streamError = RemoteRpcException("CURSOR_SESSION_OWNED", origin = RemoteRpcFailureOrigin.REMOTE)
        }
        assertHistoryFailure(unauthorized, ConversationFailureOrigin.REMOTE, "ACP_WORKSPACE_UNAVAILABLE",
            streamFailureCode = "CURSOR_SESSION_OWNED")
    }

    @Test fun `Pi历史分片读取区分连接中断、非法分片和无法解码的JSON`() = runTest {
        val reply = historyFixture(TOOL_OUTPUT)
        val wireBytes = Json.canonical(reply).encodeToByteArray()
        val disconnected = PiChannel(reply, wireResponse = wireBytes).apply {
            transformChunk = { throw RemoteRpcException("TRANSPORT_CLOSED", origin = RemoteRpcFailureOrigin.LOCAL_TRANSPORT) }
        }
        assertHistoryFailure(disconnected, ConversationFailureOrigin.LOCAL_TRANSPORT, "TRANSPORT_CLOSED")

        val invalidChunk = PiChannel(reply, wireResponse = wireBytes).apply {
            transformChunk = { obj("transferId" to it.requiredText("transferId"), "index" to 1, "data" to it.requiredText("data")) }
        }
        assertHistoryFailure(invalidChunk, ConversationFailureOrigin.LOCAL, "REMOTE_INVALID_TRANSFER")

        val invalidJson = PiChannel(reply, wireResponse = "{".encodeToByteArray())
        assertHistoryFailure(invalidJson, ConversationFailureOrigin.LOCAL, "INVALID_WIRE_JSON")
    }

    @Test fun `Pi历史分片索引为小数时报告分片格式错误`() = runTest {
        assertTransferNumberFailure("index", "0.5", chunksRead = 1)
    }

    @Test fun `Pi历史分片索引超出整数范围时报告分片格式错误`() = runTest {
        assertTransferNumberFailure("index", "9223372036854775808", chunksRead = 1)
        assertTransferNumberFailure("index", "4294967296", chunksRead = 1)
    }

    @Test fun `Pi历史分片总字节数和分片数无效时拒绝读取分片`() = runTest {
        val malformed = listOf("0.5", "9223372036854775808", "0")
        for (raw in malformed) {
            assertTransferNumberFailure("totalBytes", raw, chunksRead = 0)
            assertTransferNumberFailure("totalChunks", raw, chunksRead = 0)
        }
    }

    @Test fun `Pi历史分片字节数和实际长度不符时报告分片格式错误`() = runTest {
        // 夹具回包只有 13 字节，多声明一个字节仍会进入同一分片的读取。
        assertTransferNumberFailure("totalBytes", "14", chunksRead = 1)
    }

    private suspend fun TestScope.assertTransferNumberFailure(field: String, raw: String, chunksRead: Int) {
        val reply = obj("events" to emptyList<JsonValue>())
        val channel = PiChannel(reply, wireResponse = Json.canonical(reply).encodeToByteArray())
        val replaceNumber: (JsonValue.JObject) -> JsonValue = { frame ->
            frame.copy(fields = frame.fields.map { (name, value) ->
                name to if (name == field) JsonValue.JNumber(raw) else value
            })
        }
        if (field == "index") channel.transformChunk = replaceNumber else channel.transformDescriptor = replaceNumber
        assertHistoryFailure(channel, ConversationFailureOrigin.LOCAL, "REMOTE_INVALID_TRANSFER")
        assertEquals(chunksRead, channel.historyChunksRead)
    }

    private suspend fun TestScope.assertHistoryFailure(
        channel: PiChannel,
        origin: ConversationFailureOrigin,
        code: String,
        streamFailureCode: String? = null,
    ) {
        val carrier = AcpSessionCarrier(channel, "pi")
        val id = RemoteLocalIds.encode(SESSION)
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { id })
        try {
            val failure = assertFailsWith<ConversationHistoryFailureException> {
                repository.timeline(id, PageRequest())
            }.failure
            assertEquals(origin, failure.origin)
            assertEquals(code, failure.code)
            assertEquals(1, channel.historyReads)
            assertEquals(streamFailureCode, repository.streamFailureDetail.first()?.failure?.code)
        } finally {
            repository.close()
        }
    }

    private fun messageRecord(
        seq: Any,
        role: String,
        blocks: List<JsonValue>,
        provider: String = "pi",
        id: String? = "pi-history:$SESSION:$seq",
        hasSource: Boolean = true,
        eventVisibility: String? = null,
        time: Any? = 0,
    ): JsonValue {
        val user = role == "user"
        val message = obj("id" to id, "role" to role, "content" to blocks, "source" to
            when {
                !hasSource -> null
                user -> obj("kind" to "user")
                else -> obj("kind" to "model", "provider" to provider)
            })
        return obj("type" to "event", "event" to obj("type" to "$role/message", "seq" to seq, "time" to time,
            "visibility" to eventVisibility, "data" to if (user) message else obj("message" to message)))
    }

    /** 固定 Host eef232d2c 和 pi-acp 0.0.34 对隔离样例会话的实际历史回包。 */
    private fun historyFixture(toolOutput: String): JsonValue {
        val json = readFixture("pi-history.json")
        // 在分片用例中扩大真实回包的工具结果，达到 Host 的分片阈值。
        return RemoteWireJson.parse(json.replace(Json.canonical(JsonValue.JString(TOOL_OUTPUT)),
            Json.canonical(JsonValue.JString(toolOutput))))
    }

    private fun readFixture(name: String): String =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("remote-acp-wire/$name"))
            .bufferedReader().use { it.readText() }

    private class PiChannel(
        private val response: JsonValue,
        private val historyError: (Int) -> RemoteRpcException? = { null },
        private val wireResponse: ByteArray? = null,
        private val backend: String = "pi",
    ) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.$backend.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        var streamError: RemoteRpcException? = null
        var transformDescriptor: (JsonValue.JObject) -> JsonValue = { it }
        var transformChunk: (JsonValue.JObject) -> JsonValue = { it }
        val streamOpenIds = mutableListOf<String>()
        var historyReads = 0
            private set
        var historyChunksRead = 0
            private set
        private val bytes = wireResponse ?: Json.canonical(response).encodeToByteArray()
        private val transferRequests = mutableMapOf<String, JsonValue>()

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "agent.acp.call" -> call(params)
                "agent.acp.transfer.chunk" -> upload(params)
                "agent.acp.transfer.commit" -> commit(params.requiredText("transferId"))
                "agent.acp.transfer.read" -> read(params)
                "agent.acp.stream.open" -> openStream(params)
                "agent.acp.transfer.close" -> obj().also { transferRequests.remove(params.requiredText("transferId")) }
                "agent.acp.transfer.open", "agent.acp.stream.close" -> obj()
                else -> error("意外的 Remote 调用 $method")
            }

        private fun call(params: JsonValue): JsonValue {
            val args = requireNotNull(params.at("params"))
            assertEquals(backend, args.text("backend"))
            return when (params.text("method")) {
                "dsh/workspaceList" -> JsonValue.JArray(listOf(obj("path" to WORKSPACE)))
                "dsh/sessionList" -> {
                    assertEquals(WORKSPACE, args.text("path"))
                    obj("items" to listOf(obj("conversationId" to SESSION, "cwd" to WORKSPACE)))
                }
                else -> error("意外的 Pi 调用")
            }
        }

        private fun upload(params: JsonValue): JsonValue {
            val id = params.requiredText("transferId")
            transferRequests[id] = RemoteWireJson.decode(Base64.getDecoder().decode(params.requiredText("data")))
            return obj()
        }

        private fun commit(id: String): JsonValue {
            val request = transferRequests.getValue(id)
            assertEquals("dsh/sessionHistory", request.text("method"))
            val args = requireNotNull(request.at("params"))
            assertEquals(SESSION, args.text("sessionId"))
            assertEquals(backend, args.text("backend"))
            historyReads++
            historyError(historyReads)?.let { throw it }
            if (wireResponse == null && bytes.size <= INLINE_BYTES) return obj("kind" to "inline", "response" to response)
            return transformDescriptor(obj("kind" to "chunked", "transferId" to id, "totalBytes" to bytes.size,
                "totalChunks" to (bytes.size + CHUNK_BYTES - 1) / CHUNK_BYTES))
        }

        private fun read(params: JsonValue): JsonValue {
            historyChunksRead++
            val index = requireNotNull(params.number("index")).toInt()
            val part = bytes.copyOfRange(index * CHUNK_BYTES, minOf(bytes.size, (index + 1) * CHUNK_BYTES))
            return transformChunk(obj("transferId" to params.requiredText("transferId"), "index" to index,
                "data" to Base64.getEncoder().encodeToString(part)))
        }

        private fun openStream(params: JsonValue): JsonValue {
            assertEquals(SESSION, params.text("sessionId"))
            streamOpenIds += params.requiredText("streamId")
            streamError?.let { throw it }
            return obj()
        }

        override suspend fun close() = Unit
    }

    companion object {
        private const val SESSION = "11111111-2222-4333-8444-555555555555"
        private const val WORKSPACE = "/fixture"
        private const val TOOL_OUTPUT = "文件中有一行样例。"
        private const val INLINE_BYTES = 2 * 1024 * 1024
        private const val CHUNK_BYTES = 512 * 1024
    }
}
