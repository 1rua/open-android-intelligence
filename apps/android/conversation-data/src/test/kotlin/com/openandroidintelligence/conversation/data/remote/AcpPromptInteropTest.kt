package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.ports.queryMessage
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcDiagnostic
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpPromptInteropTest {
    private val scope = ConversationScope("profile", "host", "account", "install")
    private val resumed = RemoteLocalIds.encode("history")
    @Test fun `合并后的 ACP 正文达到协议上限时仍完整提交且只有一个设备来源`() = runTest {
        val host = Host("opencode")
        val repository = repository(host, deviceNameProvider = { "手机" })
        // 原版 ACP 允许单个文本块 262144 字符，批次的分隔换行也计入长度。
        val first = OutgoingMessage(ClientMessageId("first"), "甲".repeat(131_071))
        val second = OutgoingMessage(ClientMessageId("second"), "乙".repeat(131_072))
        val body = "${first.text}\n${second.text}"
        try {
            val receipt = repository.submitBatch(resumed, MessageBatch("batch", listOf(first, second)))
            runCurrent()
            val textBlocks = host.prompts.single().requiredArray("prompt").map { it.requiredText("text") }
            assertEquals(2, textBlocks.size)
            assertEquals("<device_context>{\"deviceId\":\"client\",\"deviceName\":\"手机\",\"source\":\"oai-android\"}</device_context>", textBlocks.first())
            assertTrue(body == textBlocks.last())
            assertTrue(textBlocks.all { it.length <= 262_144 })
            assertEquals(setOf("first", "second"), receipt.memberIds.keys)
        } finally {
            repository.close()
        }
    }
    @Test fun `ACP 文本和块数都已达上限时优先完整派发用户内容`() = runTest {
        val host = Host("opencode")
        val paths = (1..15).map { "./附件-$it.md" }
        val repository = repository(host, deviceNameProvider = { "手机" }, attachmentContent = { _, path ->
            listOf(obj("type" to "text", "text" to path))
        })
        val body = "甲".repeat(262_144)
        try {
            repository.submitMessage(resumed, OutgoingMessage(ClientMessageId("source"), body, paths))
            runCurrent()
            val blocks = host.prompts.single().requiredArray("prompt").map { it.requiredText("text") }
            assertEquals(16, blocks.size)
            assertTrue(body == blocks.first())
            assertEquals(paths, blocks.drop(1))
        } finally {
            repository.close()
        }
    }
    @Test fun `ACP 手机来源拆成实时分片也不显示，回读历史仍只显示一条原稿`() = runTest {
        val host = Host("hermes")
        val updates = mutableListOf<List<MessagePart>>()
        val repository = repository(host, deviceNameProvider = { "手机" }, onEvent = { event ->
            if (event is VerifiedConversationEvent.TimelineUpsert && event.message.sender == "user") {
                updates += event.message.parts
            }
        })
        val request = ClientMessageId("from-phone")
        val id = "remote-acp-user:message:phone"
        val context = "<device_context>{\"deviceId\":\"client\",\"deviceName\":\"手机\",\"source\":\"oai-android\"}</device_context>"
        val text = "$context\n\n请检查"
        host.promptEchoes = listOf(text.take(11), text.substring(11, 41), text.substring(41))
            .map { messageChunk("user_message_chunk", "user", it, "phone") }
        try {
            repository.submitMessage(resumed, OutgoingMessage(request, "请检查"))
            runCurrent()
            val expected = listOf(MessagePart.Text("请检查"))
            assertEquals(listOf(expected), updates.distinct())
            assertEquals(id, repository.queryMessage(resumed, request)?.id)

            host.historyRecords = listOf(archiveMessage(0, "user", id, text, turnId = "request:from-phone"))
            val user = repository.fetchReconciliationSnapshot(resumed).messages.single { it.sender == "user" }
            assertEquals(id, user.id)
            assertEquals(request, user.clientMessageId)
            assertEquals(expected, user.parts)
        } finally {
            repository.close()
        }
    }
    @Test fun `ACP 归档的两段正文接管同轮聚合流并保留独立的用户回显`() = runTest {
        val host = Host("hermes").apply {
            promptEchoes = listOf(
                messageChunk("user_message_chunk", "user", "先检查", "u"),
                messageChunk("agent_message_chunk", "model", "正在检查。"),
                messageChunk("agent_message_chunk", "model", "已检查。"),
            )
        }
        val repository = repository(host)
        val request = ClientMessageId("acp-local")
        try {
            repository.submitMessage(resumed, OutgoingMessage(request, "先检查"))
            runCurrent()
            assertEquals("remote-acp-user:message:u", repository.queryMessage(resumed, request)?.id)

            host.historyRecords = listOf(
                archiveMessage(0, "user", "remote-acp-user:message:u", "先检查"),
                archiveMessage(1, "assistant", "archive-progress", "正在检查。"),
                archiveMessage(2, "assistant", "archive-final", "已检查。"),
            )
            val rows = repository.fetchReconciliationSnapshot(resumed).messages
            assertEquals(listOf("remote-acp-user:message:u", "archive-progress", "archive-final"), rows.map { it.id })
        } finally {
            repository.close()
        }
    }
    @Test fun `更换连接后只撤下已由完整归档覆盖的同轮临时聚合行`() = runTest {
        val host = Host("hermes").apply {
            promptEchoes = listOf(messageChunk("user_message_chunk", "user", "先检查", "u"),
                messageChunk("agent_message_chunk", "model", "正在检查。已检查。"))
        }
        val prior = linkedMapOf<String, TimelineMessage>()
        val live = repository(host, onEvent = { event ->
            if (event is VerifiedConversationEvent.TimelineUpsert) prior[event.message.id] = event.message
        })
        live.submitMessage(resumed, OutgoingMessage(ClientMessageId("acp-local"), "先检查"))
        runCurrent()
        live.close()
        val aggregate = prior.values.single { it.localPlaceholder && it.sender == "assistant" }
        val delivered = mutableListOf<VerifiedConversationEvent>()
        val saved = prior.values.toList() + aggregate.copy(id = "other", localPlaceholder = false)
        val reopened = repository(host, prior = saved, onEvent = { delivered.add(it) })
        try {
            host.historyRecords = listOf(archiveMessage(0, "user", "remote-acp-user:message:u", "先检查"),
                archiveMessage(1, "assistant", "archive-progress", "正在检查。"))
            assertTrue(reopened.timeline(resumed, PageRequest()).projectionRetractions.isEmpty())
            host.historyRecords += archiveMessage(2, "assistant", "archive-final", "已检查。")
            reopened.fetchReconciliationSnapshot(resumed)
            assertTrue(delivered.none { it is VerifiedConversationEvent.TimelineTombstoned && it.messageId == aggregate.id })
            repeat(2) { assertEquals(setOf(aggregate.id), reopened.timeline(resumed, PageRequest()).projectionRetractions.keys) }
        } finally { reopened.close() }
        val interrupted = saved.map { if (it.id == aggregate.id) it.copy(state = "STREAMING") else it }
        val retry = repository(host, prior = interrupted)
        try {
            assertTrue(retry.timeline(resumed, PageRequest()).projectionRetractions.isEmpty())
            host.running = false
            assertEquals(setOf(aggregate.id), retry.timeline(resumed, PageRequest()).projectionRetractions.keys)
        } finally { retry.close() }
        val ambiguous = repository(host, prior = saved + aggregate.copy(id = "remote-acp-stream:other"))
        try { assertTrue(ambiguous.timeline(resumed, PageRequest()).projectionRetractions.isEmpty()) }
        finally { ambiguous.close() }
    }
    private fun messageChunk(kind: String, source: String, text: String, id: String? = null) = obj(
        "sessionUpdate" to kind, "messageId" to id,
        "content" to obj("type" to "text", "text" to text, "source" to obj("kind" to source)),
    )
    private fun archiveMessage(seq: Int, role: String, id: String, text: String, turnId: String = "request:acp-local"): JsonValue {
        val source = if (role == "user") "user" else "model"
        return obj("type" to "event", "event" to obj("seq" to seq, "type" to "$role/message", "data" to obj(
            "turnId" to turnId,
            "message" to obj("id" to id, "role" to role, "source" to obj("kind" to source),
                "content" to listOf(obj("type" to "text", "text" to text, "source" to obj("kind" to source)))),
        )))
    }
    @Test fun `新建 ACP 会话通过严格 Host 校验且先到的终态只结算一次`() = runTest {
        for (backend in listOf("opencode", "hermes")) {
            val receiptReady = CompletableDeferred<Unit>()
            val host = Host(backend).apply { promptReceiptReady = receiptReady }
            val observed = mutableListOf<VerifiedConversationEvent>()
            val repository = repository(host, active = { RemoteLocalIds.encode("new") }, onEvent = { observed += it })
            try {
                val id = repository.createConversation(scope, "new-local").id.value
                repository.submitMessage(id, OutgoingMessage(ClientMessageId("first"), "新会话正文"))
                runCurrent()

                assertEquals(listOf("session/new", "session/prompt"), host.sessionRequests)
                assertEquals(GenerationState.COMPLETED, repository.generationState.value)
                receiptReady.complete(Unit)
                runCurrent()
                assertEquals(GenerationState.COMPLETED, repository.generationState.value)
                assertEquals(listOf(ClientMessageId("first")), observed.filterIsInstance<VerifiedConversationEvent.MessageStatus>()
                    .filter { it.status == AgentMessageStatus.COMPLETED }.map { it.clientMessageId })
            } finally {
                repository.close()
            }
        }
    }
    @Test fun `冷历史 ACP 会话按能力在发送进程加载一次且附件仍走分块`() = runTest {
        for (backend in listOf("kimi", "hermes")) {
            val host = Host(backend)
            val repository = repository(host)
            try {
                repository.timeline(resumed, PageRequest())
                assertEquals(listOf("dsh/sessionHistory"), host.sessionRequests)

                repository.submitMessage(resumed, OutgoingMessage(ClientMessageId("image"), "带图", listOf("draft")))
                runCurrent()
                assertEquals(GenerationState.COMPLETED, repository.generationState.value)
                assertEquals("image", host.prompts.single().at("_meta")?.text("openandroidintelligence/clientRequestId"))
                assertEquals(listOf("image"), host.prompts.single().array("prompt").orEmpty().drop(1).map { it.text("type") })
                assertEquals(listOf("session/prompt"), host.transferredRequests.filter { it == "session/prompt" })

                repository.submitMessage(resumed, OutgoingMessage(ClientMessageId("follow-up"), "继续"))
                runCurrent()
                assertEquals(GenerationState.COMPLETED, repository.generationState.value)
                assertEquals(listOf("dsh/sessionHistory", "initialize", "session/load", "session/prompt", "session/prompt"),
                    host.sessionRequests)
            } finally {
                repository.close()
            }
        }
    }
    @Test fun `Host 不声明加载能力时仍使用既有发送会话`() = runTest {
        val host = Host("hermes", supportsLoad = false)
        val repository = repository(host)
        try {
            repository.submitMessage(resumed, OutgoingMessage(ClientMessageId("first"), "继续"))
            runCurrent()
            assertEquals(listOf("initialize", "session/prompt"), host.sessionRequests)
            assertEquals(GenerationState.COMPLETED, repository.generationState.value)
        } finally {
            repository.close()
        }
    }
    @Test fun `加载被拒绝保留未送达诊断且再次发送前重新准备`() = runTest {
        val host = Host("hermes").apply { rejectLoad = true }
        val observed = mutableListOf<VerifiedConversationEvent>()
        val repository = repository(host, onEvent = { observed += it })
        try {
            val first = OutgoingMessage(ClientMessageId("first"), "历史续发")
            repository.submitMessage(resumed, first)
            runCurrent()
            val delivery = observed.filterIsInstance<VerifiedConversationEvent.PendingDeliveryUpdated>().single().delivery
            assertEquals(PendingDeliveryState.FAILED, delivery.state)
            assertEquals("REMOTE_SUBMISSION_NOT_SENT", delivery.errorCode)
            val detail = requireNotNull(delivery.failure)
            assertEquals(ConversationFailureOrigin.REMOTE, detail.origin)
            assertEquals("ACP_WORKSPACE_UNAVAILABLE", detail.code)
            assertEquals("Host 无法确认本会话工作区。", detail.message)
            assertEquals(listOf("initialize", "session/load"), host.sessionRequests)
            assertEquals(GenerationState.FAILED, repository.generationState.value)

            repository.submitMessage(resumed, first)
            runCurrent()
            assertEquals(GenerationState.FAILED, repository.generationState.value)
            val rejections = observed.filterIsInstance<VerifiedConversationEvent.PendingDeliveryUpdated>()
            assertEquals(List(2) { first.clientMessageId }, rejections.map { it.delivery.clientMessageId })
            assertEquals(2, rejections.map { it.eventId }.toSet().size)
            assertEquals(2, rejections.map { it.delivery.generationId }.toSet().size)

            host.rejectLoad = false
            repository.submitMessage(resumed, first)
            runCurrent()
            assertEquals(listOf("initialize", "session/load", "session/load", "session/load", "session/prompt"), host.sessionRequests)
            assertEquals(GenerationState.COMPLETED, repository.generationState.value)
            val statuses = observed.filterIsInstance<VerifiedConversationEvent.MessageStatus>()
            assertEquals(listOf(AgentMessageStatus.COMPLETED), statuses.filter { it.status != AgentMessageStatus.DELIVERED }.map { it.status })
            assertTrue(statuses.zipWithNext().all { (previous, next) -> previous.revision < next.revision })
        } finally {
            repository.close()
        }
    }
    @Test fun `加载期间停止当前轮次后只派发已排队的下一条`() = runTest {
        val loaded = CompletableDeferred<Unit>()
        val host = Host("hermes").apply { sessionLoadReady = loaded }
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = repository(host, onEvent = { events += it })
        val clientId = ClientMessageId("cancel-me")
        val first = async { repository.submitMessage(resumed, OutgoingMessage(clientId, "取消这条", listOf("draft"))) }
        try {
            runCurrent()
            assertEquals(listOf("initialize", "session/load"), host.sessionRequests)
            assertEquals(GenerationState.QUEUED, repository.generationState.value)
            val generation = requireNotNull(repository.generationId.value)
            assertEquals(generation, first.await().generationId)

            val next = OutgoingMessage(ClientMessageId("queued"), "保留这条", delivery = MessageDeliveryMode.QUEUE)
            assertEquals(MessageDeliveryMode.QUEUE, repository.submitMessage(resumed, next).delivery)
            assertEquals(CancelGenerationOutcome.CANCELLED, repository.cancelGeneration(resumed, generation, "cancel").outcome)
            val undispatched = events.filterIsInstance<VerifiedConversationEvent.GenerationCancelled>()
                .mapNotNull { it.undispatchedAttachmentClientId }
            assertEquals(listOf(clientId), undispatched)
            loaded.complete(Unit)
            runCurrent()

            assertEquals(listOf("initialize", "session/load", "session/prompt"), host.sessionRequests)
            assertEquals("保留这条", host.prompts.single().requiredArray("prompt").single().text("text"))
            assertEquals(GenerationState.COMPLETED, repository.generationState.value)
        } finally {
            loaded.complete(Unit)
            first.cancel()
            repository.close()
        }
    }
    @Test fun `准备中的 ACP 发送不被历史回放或迟到的终态结算`() = runTest {
        val load = CompletableDeferred<Unit>()
        val host = Host("opencode").apply { sessionLoadReady = load }
        val observed = mutableListOf<VerifiedConversationEvent>()
        val repository = repository(host, onEvent = { observed += it })
        try {
            repository.submitMessage(resumed, OutgoingMessage(ClientMessageId("new-request"), "续发"))
            runCurrent()
            host.update("history", obj("sessionUpdate" to "agent_message_chunk", "content" to obj("type" to "text", "text" to "上一轮")))
            host.update("history", obj("sessionUpdate" to "prompt_completed", "stopReason" to "end_turn"))
            runCurrent()
            assertEquals(GenerationState.QUEUED, repository.generationState.value)
            assertTrue(observed.none { it is VerifiedConversationEvent.MessageStatus || it is VerifiedConversationEvent.TimelineUpsert })
            load.complete(Unit)
            runCurrent()
            assertEquals(GenerationState.COMPLETED, repository.generationState.value)
            assertEquals(1, host.prompts.size)
        } finally {
            load.complete(Unit)
            repository.close()
        }
    }
    @Test fun `分块结束前到达的旧 ACP 终态不能确认新消息`() = runTest {
        val chunkReady = CompletableDeferred<Unit>()
        val host = Host("hermes").apply { transferChunkReady = chunkReady }
        val observed = mutableListOf<VerifiedConversationEvent>()
        val repository = repository(host, onEvent = { observed += it })
        try {
            repository.submitMessage(resumed, OutgoingMessage(ClientMessageId("media"), "带图", listOf("draft")))
            runCurrent()
            assertTrue(host.prompts.isEmpty())
            host.update("history", obj("sessionUpdate" to "prompt_completed", "stopReason" to "end_turn"))
            runCurrent()
            assertEquals(GenerationState.QUEUED, repository.generationState.value)
            assertTrue(observed.none { it is VerifiedConversationEvent.MessageStatus })
            chunkReady.complete(Unit)
            runCurrent()
            assertEquals(1, host.prompts.size)
            assertEquals(GenerationState.COMPLETED, repository.generationState.value)
        } finally {
            chunkReady.complete(Unit)
            repository.close()
        }
    }
    @Test fun `ACP 模型达到限额或拒绝后正常结束本轮`() = runTest {
        for (reason in listOf("max_tokens", "max_turn_requests", "refusal")) {
            val host = Host("opencode").apply { stopReason = reason }
            val repository = repository(host)
            try {
                repository.submitMessage(resumed, OutgoingMessage(ClientMessageId("terminal"), "输入"))
                runCurrent()
                assertEquals(reason, GenerationState.COMPLETED, repository.generationState.value)
            } finally {
                repository.close()
            }
        }
    }
    private suspend fun TestScope.repository(
        host: Host,
        active: () -> String = { resumed },
        prior: List<TimelineMessage> = emptyList(),
        onEvent: (VerifiedConversationEvent) -> Unit = {},
        deviceNameProvider: (suspend () -> String)? = null,
        attachmentContent: suspend (String, String) -> List<JsonValue> = { _, _ ->
            listOf(obj("type" to "image", "mimeType" to "image/png",
                "data" to "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aN9sAAAAASUVORK5CYII="))
        },
    ): RemoteConversationRepository {
        val carrier = AcpSessionCarrier(host, host.backend)
        return RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, active,
            attachmentContent = attachmentContent,
            onEvent = { _, event -> onEvent(event) }, deviceNameProvider = deviceNameProvider, readPriorStreams = { prior })
    }

    /** 对照 Host 的严格允许字段、分块封装及独立历史读取进程。 */
    internal class Host(val backend: String, private val supportsLoad: Boolean = true) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.$backend.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private val transferChunks = mutableMapOf<String, ByteArrayOutputStream>()
        private val liveSessions = mutableSetOf<String>()
        val sessionRequests = mutableListOf<String>()
        val transferredRequests = mutableListOf<String>()
        val prompts = mutableListOf<JsonValue>()
        var rejectLoad = false
        var stopReason = "end_turn"
        var sessionLoadReady: CompletableDeferred<Unit>? = null
        var transferChunkReady: CompletableDeferred<Unit>? = null
        var promptEchoes: List<JsonValue> = emptyList()
        var historyRecords: List<JsonValue> = emptyList()
        var historyReady: CompletableDeferred<Unit>? = null
        val historyStarted = CompletableDeferred<Unit>()
        var running: Boolean? = null
        var promptReceiptReady: CompletableDeferred<Unit>? = null

        override suspend fun close() = Unit

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue = when (method) {
            "agent.acp.call" -> call(params)
            "agent.acp.transfer.open" -> obj().also { transferChunks[params.requiredText("transferId")] = ByteArrayOutputStream() }
            "agent.acp.transfer.chunk" -> {
                transferChunkReady?.await()
                transferChunks.getValue(params.requiredText("transferId")).write(Base64.getDecoder().decode(params.requiredText("data")))
                obj()
            }
            "agent.acp.transfer.commit" -> {
                val bytes = transferChunks.getValue(params.requiredText("transferId")).toByteArray()
                val envelope = RemoteWireJson.decode(bytes)
                transferredRequests += envelope.requiredText("method")
                obj("kind" to "inline", "response" to call(envelope))
            }
            "agent.acp.transfer.close" -> obj().also { transferChunks.remove(params.requiredText("transferId")) }
            "agent.acp.stream.open", "agent.acp.stream.close" -> obj()
            else -> error("意外的 ACP 传输请求 $method")
        }

        private suspend fun call(envelope: JsonValue): JsonValue {
            val method = envelope.requiredText("method")
            val params = requireNotNull(envelope.at("params")).objectValue()
            if (method != "dsh/workspaceList") sessionRequests += method
            return when (method) {
                "dsh/workspaceList" -> JsonValue.JArray(listOf(obj("path" to "/fixture")))
                "initialize" -> {
                    assertEquals(obj("protocolVersion" to 1, "backend" to backend), params)
                    obj("capabilities" to obj("loadSession" to supportsLoad, "methods" to listOf("session/load", "session/prompt")))
                }
                "session/new" -> {
                    assertEquals(obj("cwd" to "/fixture", "backend" to backend, "mcpServers" to emptyList<JsonValue>()), params)
                    liveSessions += "new"
                    obj("sessionId" to "new")
                }
                "dsh/sessionHistory" -> {
                    historyStarted.complete(Unit)
                    historyReady?.await()
                    assertEquals(obj("sessionId" to "history", "backend" to backend).fields.toMap(), params.fields.toMap())
                    obj("events" to historyRecords, "running" to running)
                }
                "session/load" -> {
                    assertEquals(obj("sessionId" to "history", "backend" to backend).fields.toMap(), params.fields.toMap())
                    assertTrue(supportsLoad)
                    if (rejectLoad) throw reject("ACP_WORKSPACE_UNAVAILABLE", "Host 无法确认本会话工作区。")
                    sessionLoadReady?.await()
                    liveSessions += "history"
                    // ACP v1 的加载响应允许没有 sessionId。
                    obj()
                }
                "session/prompt" -> handlePrompt(params)
                else -> error("意外的 ACP 方法 $method")
            }
        }

        private suspend fun handlePrompt(params: JsonValue.JObject): JsonValue {
            if (params.fields.map { it.first }.toSet() != setOf("sessionId", "backend", "prompt", "_meta")) {
                throw reject("INVALID_MESSAGE", "The ACP parameters are invalid.")
            }
            assertEquals(backend, params.text("backend"))
            val native = params.requiredText("sessionId")
            if (supportsLoad && native !in liveSessions) throw reject("ACP_SESSION_NOT_LOADED", "会话尚未加载。")
            val blocks = params.requiredArray("prompt")
            if (blocks.size !in 1..16 || blocks.any { it.text("type") == "text" && it.requiredText("text").length !in 1..262_144 }) {
                throw reject("INVALID_MESSAGE", "The ACP prompt is outside the allowed block sizes.")
            }
            prompts += params
            promptEchoes.forEach { update(native, it) }
            events.emit(RemoteRpcEvent("agent.acp.frame", obj("streamId" to "session:$native", "frame" to obj(
                "method" to "session/update", "params" to obj("sessionId" to native,
                    "update" to obj("sessionUpdate" to "prompt_completed", "stopReason" to stopReason)),
            ))))
            promptReceiptReady?.await()
            return obj("accepted" to true, "stopReason" to "in_progress")
        }

        suspend fun update(native: String, update: JsonValue) {
            events.emit(RemoteRpcEvent("agent.acp.frame", obj("streamId" to "session:$native", "frame" to obj(
                "method" to "session/update", "params" to obj("sessionId" to native, "update" to update),
            ))))
        }

        private fun reject(code: String, message: String): RemoteRpcException = RemoteRpcException(code,
            origin = RemoteRpcFailureOrigin.REMOTE, diagnostic = RemoteRpcDiagnostic(code, obj("message" to message)))
    }
}
