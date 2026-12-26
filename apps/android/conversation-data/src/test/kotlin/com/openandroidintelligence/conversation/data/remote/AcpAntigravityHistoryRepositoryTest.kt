package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcDiagnostic
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlin.test.assertFailsWith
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
class AcpAntigravityHistoryRepositoryTest {
    @Test fun `冷打开无工具的Antigravity历史能读到用户与助手正文`() = runTest {
        val channel = HistoryChannel(SESSION) { historyFixture() }
        withRepository(channel) { repository, id ->
            val page = repository.timeline(id, PageRequest())
            assertEquals(expectedTranscript, page.transcript())
            assertTrue(page.hasCompleteHistory)
        }
    }
    @Test fun `带acp前缀的历史按原始请求ID匹配且重读不重复`() = runTest {
        val session = "acp:$SESSION"
        val channel = HistoryChannel(session) { historyFixture(session) }
        withRepository(channel) { repository, id ->
            val first = repository.timeline(id, PageRequest())
            val again = repository.timeline(id, PageRequest())
            assertEquals(expectedTranscript, first.transcript())
            assertEquals(first.transcript(), again.transcript())
            assertEquals(listOf("user:11", "$session:15"), again.messages.map { it.id })
        }
    }
    @Test fun `历史只补合法归档形态的正文来源`() = runTest {
        val session = "acp:$SESSION"
        val channel = HistoryChannel(session) { historyWithMismatchedRecords(session) }
        withRepository(channel) { repository, id ->
            assertEquals(expectedTranscript, repository.timeline(id, PageRequest()).transcript())
        }
    }
    @Test fun `历史保留正文清洗可见性和推理工具的独立展示`() = runTest {
        val channel = HistoryChannel(SESSION) { annotatedHistory() }
        withRepository(channel) { repository, id ->
            val page = repository.timeline(id, PageRequest())
            assertEquals(listOf(
                "user" to "请概括样例。明确用户内容。",
                "assistant" to "样例只有一行。明确助手内容。",
            ), page.transcript())
            assertEquals(listOf("先核对样例。"), page.messages.flatMap { it.reasoning }.map { it.text })
            assertEquals(listOf("read_file"), page.messages.flatMap { it.executionSteps }.map { it.toolName })
            assertTrue(page.messages.flatMap { it.parts }.all { it is MessagePart.Text })
        }
    }
    @Test fun `重启后已有镜像正文时空页不能覆盖本地时间线`() = runTest {
        val carrier = AcpSessionCarrier(HistoryChannel(SESSION) { emptyHistory }, BACKEND)
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null },
            hasMirroredHistory = { it == com.openandroidintelligence.conversation.remote.RemoteLocalIds.encode(SESSION) })
        try {
            val id = repository.listConversations(conversationScope, PageRequest()).conversations.single().id.value
            assertHistoryNotReturned(repository, id)
        } finally {
            repository.close()
        }
    }
    @Test fun `目录空会话无需本机创建回执且读过非空历史后拒绝空包`() = runTest {
        var listedHistory = emptyHistory
        val channel = HistoryChannel(SESSION, createdSession = NEW_SESSION) { session ->
            if (session == SESSION) listedHistory else emptyHistory
        }
        withRepository(channel) { repository, listed ->
            assertCompleteEmptyHistory(repository, listed)
            listedHistory = historyFixture()
            val loaded = repository.timeline(listed, PageRequest())
            assertEquals(expectedTranscript, loaded.transcript())
            val created = repository.createConversation(conversationScope, "local-new").id.value
            val first = repository.timeline(created, PageRequest())
            assertTrue(first.hasCompleteHistory && first.messages.isEmpty())
            assertTrue(repository.timeline(created, PageRequest()).messages.isEmpty())
            listedHistory = emptyHistory
            assertHistoryNotReturned(repository, listed)
            listedHistory = historyFixture()
            val recovered = repository.timeline(listed, PageRequest())
            assertEquals(loaded.transcript(), recovered.transcript())
            assertEquals(loaded.messages.map { it.id }, recovered.messages.map { it.id })
        }
    }
    @Test fun `相同认证身份重建连接后仍能读取新建会话的完整空历史`() = runTest {
        val factory = AcpSessionCarrier.Factory()
        val original = HistoryChannel(SESSION, createdSession = NEW_SESSION) { emptyHistory }
        val created = createNewSession(original, factory)
        val rebuilt = HistoryChannel(NEW_SESSION, scope = original.scope.reconnected()) { emptyHistory }
        withRepository(rebuilt, factory) { repository, listed ->
            assertEquals(created, listed)
            assertCompleteEmptyHistory(repository, listed)
        }
    }
    @Test fun `不同认证端点账号或设备的同名会话不能共享非空历史证据`() = runTest {
        val factory = AcpSessionCarrier.Factory()
        val original = HistoryChannel(SESSION, createdSession = NEW_SESSION) { emptyHistory }
        val created = createNewSession(original, factory)
        val owner = original.scope.reconnected()
        factory.create(HistoryChannel(NEW_SESSION) { historyFixture(it) }, BACKEND).history(NEW_SESSION, PageRequest())
        val otherOwners = listOf(
            owner.copy(origin = "https://other.example"),
            owner.copy(accountId = "other-account"),
            owner.copy(hostDeviceId = "other-host"),
            owner.copy(clientDeviceId = "other-client"),
        )
        for (other in otherOwners) {
            withRepository(HistoryChannel(NEW_SESSION, scope = other) { emptyHistory }, factory) { repository, listed ->
                assertEquals(created, listed)
                assertCompleteEmptyHistory(repository, listed)
            }
        }
        val rebuilt = HistoryChannel(NEW_SESSION, scope = owner) { emptyHistory }
        withRepository(rebuilt, AcpSessionCarrier.Factory(), ::assertCompleteEmptyHistory)
        withRepository(rebuilt, factory, ::assertHistoryNotReturned)
    }
    @Test fun `重建后读到非空历史则后续代次的空包仍可重试`() = runTest {
        val factory = AcpSessionCarrier.Factory()
        val original = HistoryChannel(SESSION, createdSession = NEW_SESSION) { emptyHistory }
        val created = createNewSession(original, factory)
        val rebuilt = HistoryChannel(NEW_SESSION, scope = original.scope.reconnected()) { historyFixture(it) }
        withRepository(rebuilt, factory) { repository, listed ->
            assertEquals(created, listed)
            assertEquals(expectedTranscript, repository.timeline(listed, PageRequest()).transcript())
        }
        val later = HistoryChannel(NEW_SESSION, scope = rebuilt.scope.reconnected()) { emptyHistory }
        withRepository(later, factory, ::assertHistoryNotReturned)
    }

    @Test fun `提示词受理后重建连接仍拒绝空包`() = runTest {
        assertPromptHistory(expectHistory = true) { obj("stopReason" to "end_turn") }
    }

    @Test fun `未确认受理的RPC错误不构成已有历史的证据`() = runTest {
        val failures = listOf(
            rpcFailure("CURSOR_UNAVAILABLE", "The requested ACP backend is disabled or unavailable on this Host."),
            rpcFailure("INVALID_MESSAGE", origin = RemoteRpcFailureOrigin.LOCAL),
            rpcFailure("INVALID_MESSAGE", outcome = RemoteDeliveryOutcome.UNKNOWN),
            rpcFailure("PROMPT_IN_PROGRESS"),
            rpcFailure("RPC_TIMEOUT"),
        )
        for (failure in failures) assertPromptHistory(expectHistory = false) { throw failure }
    }

    @Test fun `提交后读取回执失败仍为未知且不假定已有历史`() = runTest {
        val channel = HistoryChannel(SESSION, createdSession = NEW_SESSION,
            promptReceiptReadError = rpcFailure("INVALID_MESSAGE")) { emptyHistory }
        val carrier = AcpSessionCarrier(channel, BACKEND)
        val created = carrier.create(carrier.workspaces().single()).id
        val image = obj("type" to "image", "mimeType" to "image/png", "data" to "AA==")
        val failure = assertFailsWith<RemoteSessionException> {
            carrier.prompt(created, "chunked", listOf(image))
        }
        assertEquals(RemoteDeliveryOutcome.UNKNOWN, failure.deliveryOutcome)
        assertEquals("INVALID_MESSAGE", failure.failure?.code)
        assertTrue(carrier.history(created, PageRequest()).historyAvailable)
    }

    private suspend fun TestScope.assertPromptHistory(expectHistory: Boolean, prompt: suspend () -> JsonValue) {
        val verify = if (expectHistory) ::assertHistoryNotReturned else ::assertCompleteEmptyHistory
        val factory = AcpSessionCarrier.Factory()
        val original = HistoryChannel(SESSION, createdSession = NEW_SESSION, promptResult = prompt) { emptyHistory }
        withRepository(original, factory) { repository, _ ->
            val created = repository.createConversation(conversationScope, "local-new").id.value
            repository.submitMessage(created, OutgoingMessage(ClientMessageId("accepted"), "发送提示。"))
            runCurrent()
            verify(repository, created)
        }
        val rebuilt = HistoryChannel(NEW_SESSION, scope = original.scope.reconnected()) { emptyHistory }
        withRepository(rebuilt, factory, verify)
    }

    @Test fun `提示词发送中或断连后未确认受理时仍可重建空会话`() = runTest {
        val factory = AcpSessionCarrier.Factory()
        val promptSent = CompletableDeferred<Unit>()
        val loseConnection = CompletableDeferred<Unit>()
        val original = HistoryChannel(SESSION, createdSession = NEW_SESSION, promptResult = {
            promptSent.complete(Unit)
            loseConnection.await()
            throw RemoteRpcException("TRANSPORT_CLOSED", RemoteDeliveryOutcome.UNKNOWN)
        }) { emptyHistory }
        withRepository(original, factory) { oldRepository, _ ->
            val created = oldRepository.createConversation(conversationScope, "local-new").id.value
            oldRepository.submitMessage(created, OutgoingMessage(ClientMessageId("sent"), "发送提示。"))
            promptSent.await()
            val rebuilt = HistoryChannel(NEW_SESSION, scope = original.scope.reconnected()) { emptyHistory }
            withRepository(rebuilt, factory) { repository, listed ->
                try {
                    assertCompleteEmptyHistory(repository, listed)
                } finally {
                    loseConnection.complete(Unit)
                    runCurrent()
                }
                assertCompleteEmptyHistory(repository, listed)
            }
        }
    }

    @Test fun `清空工厂后新载体不会读取旧载体迟到的非空历史`() = runTest {
        val factory = AcpSessionCarrier.Factory()
        val readStarted = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        val original = HistoryChannel(NEW_SESSION) {
            readStarted.complete(Unit)
            releaseHistory.await()
            historyFixture(it)
        }
        withRepository(original, factory) { oldRepository, id ->
            val read = async { oldRepository.timeline(id, PageRequest()) }
            readStarted.await()
            factory.clear()
            val rebuilt = HistoryChannel(NEW_SESSION, scope = original.scope.reconnected()) { emptyHistory }
            withRepository(rebuilt, factory) { repository, listed ->
                releaseHistory.complete(Unit)
                assertEquals(expectedTranscript, read.await().transcript())
                assertCompleteEmptyHistory(repository, listed)
            }
        }
    }

    @Test fun `非空历史使同一新建会话迟到的空回包可重试`() = runTest {
        val emptyRequest = CompletableDeferred<Unit>()
        val releaseEmpty = CompletableDeferred<Unit>()
        var historyCalls = 0
        val channel = HistoryChannel(SESSION, createdSession = NEW_SESSION) {
            when (++historyCalls) {
                1 -> {
                    emptyRequest.complete(Unit)
                    releaseEmpty.await()
                    emptyHistory
                }
                2 -> historyFixture(NEW_SESSION)
                else -> emptyHistory
            }
        }
        withRepository(channel) { repository, _ ->
            val created = repository.createConversation(conversationScope, "local-new").id.value
            // 首屏只开流，后续两次实际远端读取仍须防止迟到空回包覆盖正文。
            assertCompleteEmptyHistory(repository, created)
            val lateRead = async { assertHistoryNotReturned(repository, created) }
            emptyRequest.await()
            assertEquals(expectedTranscript, repository.timeline(created, PageRequest()).transcript())
            releaseEmpty.complete(Unit)
            lateRead.await()
            assertHistoryNotReturned(repository, created)
        }
    }

    @Test fun `提示词被拒可读空页且受理后迟到的空历史可重试`() = runTest {
        assertEmptyUntilAccepted { obj("accepted" to false) }
    }

    @Test fun `宿主在受理前明确拒绝时可读空页`() = runTest {
        val codes = listOf("INVALID_MESSAGE", "METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND", "FEATURE_NOT_SUPPORTED")
        for (code in codes) assertEmptyUntilAccepted { throw rpcFailure(code) }
        assertEmptyUntilAccepted { throw RemoteRpcException("RPC_NOT_SENT", RemoteDeliveryOutcome.NOT_SENT) }
    }

    private suspend fun TestScope.assertEmptyUntilAccepted(reject: () -> JsonValue) {
        val emptyRequest = CompletableDeferred<Unit>()
        val releaseEmpty = CompletableDeferred<Unit>()
        var historyCalls = 0
        var accepted = false
        val channel = HistoryChannel(SESSION, createdSession = NEW_SESSION, promptResult = {
            if (accepted) obj("accepted" to true, "stopReason" to "end_turn") else reject()
        }) {
            if (++historyCalls == 2) {
                emptyRequest.complete(Unit)
                releaseEmpty.await()
            }
            emptyHistory
        }
        withRepository(channel) { repository, _ ->
            val created = repository.createConversation(conversationScope, "local-new").id.value
            repository.submitMessage(created, OutgoingMessage(ClientMessageId("rejected"), "第一次提示。"))
            runCurrent()
            assertCompleteEmptyHistory(repository, created)
            val lateRead = async { assertHistoryNotReturned(repository, created) }
            emptyRequest.await()
            accepted = true
            repository.submitMessage(created, OutgoingMessage(ClientMessageId("accepted"), "第二次提示。"))
            runCurrent()
            releaseEmpty.complete(Unit)
            lateRead.await()
            assertHistoryNotReturned(repository, created)
        }
    }

    private fun rpcFailure(
        code: String,
        message: String? = null,
        origin: RemoteRpcFailureOrigin = RemoteRpcFailureOrigin.REMOTE,
        outcome: RemoteDeliveryOutcome = RemoteDeliveryOutcome.REJECTED,
    ): RemoteRpcException = RemoteRpcException(code, outcome, origin, RemoteRpcDiagnostic(code, obj("message" to message)))

    private fun RemoteRpcConnectionScope.reconnected(): RemoteRpcConnectionScope =
        copy(connectionId = "connection-${generation + 1}", generation = generation + 1)

    private suspend fun TestScope.createNewSession(channel: HistoryChannel, factory: AcpSessionCarrier.Factory): String =
        withRepository(channel, factory) { repository, _ ->
            repository.createConversation(conversationScope, "local-new").id.value
        }

    private suspend fun assertCompleteEmptyHistory(repository: RemoteConversationRepository, id: String) {
        val page = repository.timeline(id, PageRequest())
        assertTrue(page.hasCompleteHistory)
        assertTrue(page.messages.isEmpty())
    }

    private suspend fun assertHistoryNotReturned(repository: RemoteConversationRepository, id: String) {
        assertEquals("REMOTE_HISTORY_NOT_RETURNED", assertFailsWith<RemoteSessionException> {
            repository.timeline(id, PageRequest())
        }.code)
    }

    private fun historyWithMismatchedRecords(session: String): JsonValue {
        val original = historyFixture(session).requiredArray("events")
        val invalid = listOf(
            archiveRecord(10, "user", "user:21", "没有外层用户来源", source = null),
            archiveRecord(11, "user", "user:-22", "非法用户步骤号"),
            archiveRecord(12, "assistant", "$SESSION:22", "缺少请求中的前缀"),
            archiveRecord(13, "assistant", "$session:23:24", "非法助手步骤号"),
            archiveRecord(14, "assistant", "$session:25", "非追加事件", eventFields = obj("surfaceOp" to "replace")),
            archiveRecord(-1, "assistant", "$session:26", "事件序号为负"),
            archiveRecord(15, "assistant", "$session:27", "事件序号缺失", eventFields = obj("seq" to null)),
            archiveRecord(16, "assistant", "$session:28", "封装类型不匹配", envelopeFields = obj("type" to "other")),
            archiveRecord(17, "assistant", "$session:29", "消息角色不匹配", messageFields = obj("role" to "user")),
            archiveRecord(18, "assistant", "$session:30", "其他提供方", source = obj("kind" to "model", "provider" to "other")),
            archiveRecord(19, "assistant", "$session:31", "事件层隐藏", eventFields = obj("visibility" to "model_only")),
            archiveRecord(20, "assistant", "$session:32", "数据层冲突", dataFields = obj("origin" to "user")),
            archiveRecord(21, "assistant", "$session:33", "消息层隐藏", messageFields = obj("hidden" to true)),
            archiveRecord(22, "assistant", "$session:34", "外层隐藏", envelopeFields = obj("hidden" to true)),
        )
        return obj("events" to (original + invalid))
    }

    private fun annotatedHistory(): JsonValue {
        val original = historyFixture().requiredArray("events")
        val context = "<environment_context><cwd>/fixture</cwd></environment_context>\n"
        val user = archiveRecord(2, "user", "user:11", "请概括样例。", messageFields = obj("content" to listOf(
            textBlock(context + "请概括样例。"),
            textBlock("明确用户内容。", "source" to obj("kind" to "user")),
            textBlock("隐藏用户内容。", "visibility" to "model_only"),
            textBlock("冲突用户内容。", "source" to obj("kind" to "model")),
            obj("type" to "image", "data" to "AA==", "mimeType" to "image/png"),
        )))
        val assistant = archiveRecord(4, "assistant", "$SESSION:15", "样例只有一行。", messageFields = obj("content" to listOf(
            obj("type" to "reasoning", "text" to "先核对样例。"),
            obj("type" to "reasoning", "text" to "隐藏推理。", "visibility" to "model_only"),
            textBlock("样例只有一行。"),
            textBlock("明确助手内容。", "source" to obj("kind" to "model")),
            textBlock("冲突助手内容。", "source" to obj("kind" to "user")),
            textBlock("未标注来源的扩展内容。", "extension" to true),
        )))
        val tool = obj("type" to "event", "event" to obj("type" to "tool/call", "seq" to 3, "time" to 1700000001000L,
            "data" to obj("turn" to 1, "step" to 1, "callId" to "14:read_file", "name" to "read_file",
                "arguments" to "{}", "toolCallId" to "14:read_file", "toolName" to "read_file", "status" to "finished")))
        return obj("events" to (original.take(2) + listOf(user, tool, assistant) + original.last()))
    }

    private fun archiveRecord(
        seq: Int,
        role: String,
        id: String,
        text: String,
        source: JsonValue? = if (role == "user") obj("kind" to "user") else null,
        envelopeFields: JsonValue = obj(),
        eventFields: JsonValue = obj(),
        dataFields: JsonValue = obj(),
        messageFields: JsonValue = obj(),
    ): JsonValue {
        val message = obj("id" to id, "role" to role, "content" to listOf(textBlock(text)))
            .mergedWith(source?.let { obj("source" to it) } ?: obj()).mergedWith(messageFields)
        val data = if (role == "user") message else obj("turn" to 1, "step" to 1, "message" to message, "stream" to emptyList<Any>())
        val event = obj("type" to "$role/message", "seq" to seq, "time" to 1700000001000L, "surfaceOp" to "append",
            "data" to data.mergedWith(dataFields)).mergedWith(eventFields)
        return obj("type" to "event", "event" to event).mergedWith(envelopeFields)
    }

    private fun JsonValue.JObject.mergedWith(overrides: JsonValue): JsonValue.JObject {
        val overridden = overrides.objectValue().fields.toMap()
        return copy(fields = fields.filterNot { it.first in overridden } + overrides.objectValue().fields)
    }

    private fun textBlock(text: String, vararg fields: Pair<String, Any?>): JsonValue =
        obj("type" to "text", "text" to text, *fields)

    private suspend fun <T> TestScope.withRepository(
        channel: HistoryChannel,
        factory: AcpSessionCarrier.Factory? = null,
        verify: suspend (RemoteConversationRepository, String) -> T,
    ): T {
        val carrier = factory?.create(channel, BACKEND) ?: AcpSessionCarrier(channel, BACKEND)
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null })
        try {
            val id = repository.listConversations(conversationScope, PageRequest()).conversations.single().id.value
            return verify(repository, id)
        } finally {
            repository.close()
        }
    }

    private fun TimelinePage.transcript(): List<Pair<String, String>> = messages.flatMap { message ->
        message.parts.filterIsInstance<MessagePart.Text>().map { message.sender to it.value }
    }

    /** 固定 Host eef232d2c 的转录格式，消息 ID 中的步骤号独立于事件序号。 */
    private fun historyFixture(session: String = SESSION): JsonValue =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("remote-acp-wire/antigravity-history.json"))
            .bufferedReader().use { Json.parse(it.readText().replace(SESSION, session)) }

    internal class HistoryChannel(
        private val session: String,
        private val createdSession: String? = null,
        private val promptResult: suspend () -> JsonValue = { error("未预期的测试提示词") },
        private val promptCommitError: RemoteRpcException? = null,
        private val promptReceiptReadError: RemoteRpcException? = null,
        override val scope: RemoteRpcConnectionScope = RemoteRpcConnectionScope(
            "https://remote.example", "account", "host", "client", "connection", 1,
        ),
        private val history: suspend (String) -> JsonValue,
    ) : RemoteRpcChannel {
        override val capabilities = setOf("agent.acp.v1", "agent.acp.$BACKEND.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private val requests = mutableMapOf<String, JsonValue>()

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "agent.acp.call" -> call(params)
                "agent.acp.transfer.chunk" -> {
                    requests[params.requiredText("transferId")] =
                        Json.parse(Base64.getDecoder().decode(params.requiredText("data")).decodeToString())
                    obj()
                }
                "agent.acp.transfer.commit" -> transferResponse(params.requiredText("transferId"))
                "agent.acp.transfer.read" -> throw requireNotNull(promptReceiptReadError)
                "agent.acp.transfer.close" -> {
                    requests.remove(params.requiredText("transferId"))
                    obj()
                }
                "agent.acp.stream.open", "agent.acp.stream.close", "agent.acp.transfer.open" -> obj()
                else -> error("未预期的测试 RPC 方法 $method")
            }

        private suspend fun transferResponse(transferId: String): JsonValue {
            val request = requests.getValue(transferId)
            if (request.text("method") == "session/prompt") {
                promptCommitError?.let { throw it }
                return obj("kind" to "chunked", "transferId" to transferId, "totalBytes" to 42, "totalChunks" to 1)
            }
            assertEquals("dsh/sessionHistory", request.text("method"))
            val params = requireNotNull(request.at("params"))
            val requestedSession = params.requiredText("sessionId")
            assertTrue(requestedSession == session || requestedSession == createdSession)
            assertEquals(BACKEND, params.text("backend"))
            return obj("kind" to "inline", "response" to history(requestedSession))
        }

        private suspend fun call(request: JsonValue): JsonValue = when (request.text("method")) {
            "dsh/workspaceList" -> JsonValue.JArray(listOf(obj("path" to "/workspace")))
            "dsh/sessionList" -> obj("items" to listOf(obj("conversationId" to session)))
            "session/new" -> obj("sessionId" to requireNotNull(createdSession))
            "session/prompt" -> {
                assertEquals(createdSession, request.at("params")?.text("sessionId"))
                promptResult()
            }
            else -> error("未预期的测试 ACP 方法 ${request.text("method")}")
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val BACKEND = "antigravity"
        const val SESSION = "fixture-antigravity"
        const val NEW_SESSION = "new-antigravity"
        val emptyHistory: JsonValue = obj("events" to emptyList<JsonValue>())
        val conversationScope = ConversationScope("profile", "https://remote.example", "account", "install")
        val expectedTranscript = listOf("user" to "请概括样例。", "assistant" to "样例只有一行。")
    }
}
