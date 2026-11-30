package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpPiHistoryInteropTest {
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
        val channel = PiChannel(obj(), historyError = RemoteRpcException("ACP_WORKSPACE_UNAVAILABLE"))
        assertEquals("ACP_WORKSPACE_UNAVAILABLE", assertFailsWith<RemoteRpcException> {
            AcpSessionCarrier(channel, "pi").history(SESSION, PageRequest())
        }.code)
        assertTrue(AcpSessionCarrier(PiChannel(obj("events" to emptyList<JsonValue>())), "pi")
            .history(SESSION, PageRequest()).records.isEmpty())
    }

    private fun messageRecord(
        seq: Int,
        role: String,
        blocks: List<JsonValue>,
        provider: String = "pi",
        id: String = "pi-history:$SESSION:$seq",
        hasSource: Boolean = true,
        eventVisibility: String? = null,
    ): JsonValue {
        val user = role == "user"
        val message = obj("id" to id, "role" to role, "content" to blocks, "source" to
            when {
                !hasSource -> null
                user -> obj("kind" to "user")
                else -> obj("kind" to "model", "provider" to provider)
            })
        return obj("type" to "event", "event" to obj("type" to "$role/message", "seq" to seq, "time" to 0,
            "visibility" to eventVisibility, "data" to if (user) message else obj("message" to message)))
    }

    /** 固定 Host eef232d2c 和 pi-acp 0.0.34 对隔离样例会话的实际历史回包。 */
    private fun historyFixture(toolOutput: String) =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("remote-acp-wire/pi-history.json"))
            .bufferedReader().use {
                val json = it.readText()
                // 在分片用例中扩大真实回包的工具结果，达到 Host 的分片阈值。
                RemoteWireJson.parse(json.replace(Json.canonical(JsonValue.JString(TOOL_OUTPUT)),
                    Json.canonical(JsonValue.JString(toolOutput))))
            }

    private class PiChannel(
        private val response: JsonValue,
        private val historyError: RemoteRpcException? = null,
    ) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        var historyChunksRead = 0
            private set
        private val bytes = Json.canonical(response).encodeToByteArray()
        private var transferRequest: JsonValue? = null

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "agent.acp.call" -> {
                    val args = requireNotNull(params.at("params"))
                    assertEquals("pi", args.text("backend"))
                    when (params.text("method")) {
                        "dsh/workspaceList" -> JsonValue.JArray(listOf(obj("path" to WORKSPACE)))
                        "dsh/sessionList" -> {
                            assertEquals(WORKSPACE, args.text("path"))
                            obj("items" to listOf(obj("conversationId" to SESSION, "cwd" to WORKSPACE)))
                        }
                        else -> error("意外的 Pi 调用")
                    }
                }
                "agent.acp.transfer.chunk" -> {
                    transferRequest = RemoteWireJson.decode(Base64.getDecoder().decode(params.requiredText("data")))
                    obj()
                }
                "agent.acp.transfer.commit" -> {
                    val request = requireNotNull(transferRequest)
                    assertEquals("dsh/sessionHistory", request.text("method"))
                    val args = requireNotNull(request.at("params"))
                    assertEquals(SESSION, args.text("sessionId"))
                    assertEquals("pi", args.text("backend"))
                    historyError?.let { throw it }
                    if (bytes.size > INLINE_BYTES) obj("kind" to "chunked", "transferId" to params.requiredText("transferId"),
                        "totalBytes" to bytes.size, "totalChunks" to (bytes.size + CHUNK_BYTES - 1) / CHUNK_BYTES)
                    else obj("kind" to "inline", "response" to response)
                }
                "agent.acp.transfer.read" -> {
                    historyChunksRead++
                    val index = requireNotNull(params.number("index")).toInt()
                    val part = bytes.copyOfRange(index * CHUNK_BYTES, minOf(bytes.size, (index + 1) * CHUNK_BYTES))
                    obj("transferId" to params.requiredText("transferId"), "index" to index,
                        "data" to Base64.getEncoder().encodeToString(part))
                }
                "agent.acp.transfer.open", "agent.acp.transfer.close", "agent.acp.stream.open", "agent.acp.stream.close" -> obj()
                else -> error("意外的 Remote 调用 $method")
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
