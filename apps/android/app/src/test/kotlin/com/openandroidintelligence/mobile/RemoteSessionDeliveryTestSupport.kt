package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.schema.*
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before

/** 用真实工作台和加密镜像接入可控的外部账号与 RPC 对端。 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class RemoteSessionDeliveryTestSupport {
    protected val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val root = SupervisorJob()
    protected val scope = CoroutineScope(root + Dispatchers.Unconfined)
    protected val connection = Account()
    protected var runtimeConnection: RemoteAccountConnection = connection
    private val runtimeFixture = lazy { createRuntime(runtimeConnection) }
    protected val runtime by runtimeFixture
    protected val native = "opaque-thread-identity"
    protected val assistantNative = "first-assistant-thread"
    protected val local get() = RemoteLocalIds.encode(native)
    protected val key: AesGcmKeyProvider = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 61 }, "AES")
        override fun delete() = Unit
    }
    @Before fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }
    private fun createRuntime(connection: RemoteAccountConnection): RemoteRuntime {
        return RemoteRuntime(context, scope, accountFactory = { connection }, localDocumentKeyProvider = key)
    }
    @After fun close() = runBlocking {
        if (runtimeFixture.isInitialized()) runtime.logout().join()
        root.cancelAndJoin()
        Dispatchers.resetMain()
    }
    protected fun obj(vararg pairs: Pair<String, Any?>) = Json.of(linkedMapOf(*pairs)) as JsonValue.JObject
    protected suspend fun ready(): WorkbenchController {
        runtime.restoreSessionIfAvailable().join()
        val workspace = RemoteWorkspace(AgentEndpoint(EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin("https://delivery.example"),
            "account", "host", BackendId("codex"), "workspace"), "工作区"), "/workspace")
        runtime.select(workspace).join()
        val controller = requireNotNull(runtime.controller.value)
        withTimeout(5_000) { controller.state.first { it.activeThreadId == local && (it.timeline is Loadable.Ready || it.timeline is Loadable.Empty) } }
        while (connection.rpc.historyReads.tryReceive().isSuccess) Unit
        return controller
    }
    protected fun rows(controller: WorkbenchController) = (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty()

    protected fun assertSettledUserBeforeReply(controller: WorkbenchController, userId: String, replyId: String) {
        val currentRows = rows(controller)
        val user = currentRows.single { it.key == userId && it.isUser }
        val clientId = requireNotNull(user.clientMessageId)
        val replyIndex = currentRows.indexOfFirst { it.key == replyId && !it.isUser }
        assertTrue("对应的 Assistant 回复必须存在", replyIndex >= 0)
        assertTrue("用户输入必须位于所属回复之前", currentRows.indexOf(user) < replyIndex)
        assertFalse("确认原生用户身份后对应发送成员不应残留待接收占位", controller.state.value.pendingBatch.any {
            it.key.removePrefix("local_") == clientId.value
        })
    }
    protected fun turnReceipt(turnId: String, userItemId: String) = obj(
        "turn" to obj("id" to turnId, "items" to listOf(obj("id" to userItemId, "type" to "userMessage"))),
    )

    protected suspend fun awaitReply(controller: WorkbenchController, text: String) {
        val observed = withTimeoutOrNull(5_000) { controller.state.first { state ->
            assertFalse("正文消费者不能因身份异常中止：${state.notice}", state.notice?.startsWith("EVENT_APPLY_FAILED:") == true)
            (state.timeline as? Loadable.Ready)?.value.orEmpty().any { !it.isUser && it.text == text }
        } }
        assertNotNull("未收到实时正文：active=${controller.state.value.activeThreadId}, notice=${controller.state.value.notice}, " +
            "health=${controller.state.value.streamHealth}, generation=${controller.state.value.generation}, " +
            "rows=${rows(controller).map { it.key to it.generationId }}, " +
            "notifications=${runtime.nativeConversationNotifications.sessions.value.map { it.target.conversationId to it.status }}, " +
            "rpc=${connection.rpc.calls}, sent=${connection.rpc.sentFrames}, listeners=${connection.rpc.events.subscriptionCount.value}", observed)
    }

    protected suspend fun selectHermes(account: HermesAccount): RemoteWorkspace {
        val agents = runtime.agentConnection.value.agents
        val cursor = agents.single { it.key.backendId.value == "cursor" }
        val hermes = agents.single { it.key.backendId.value == "hermes" }
        assertEquals(EndpointAvailability.AVAILABLE, hermes.availability)

        runtime.selectAgent(cursor).join()
        assertEquals(cursor.key, runtime.agentConnection.value.activeAgent)
        runtime.selectAgent(hermes).join()
        assertNull("应能从 Cursor 切换到赫尔墨斯", runtime.agentConnection.value.errorCode)
        assertEquals(hermes.key, runtime.agentConnection.value.activeAgent)
        val workspace = runtime.workspaceContext.value.workspaces.single()
        assertEquals(workspace.endpoint.key, runtime.workspaceContext.value.activeWorkspace)
        assertEquals(HERMES_CWD, workspace.endpoint.key.workspaceId)
        assertEquals(HERMES_CWD, workspace.path)
        assertTrue("应实际读取赫尔墨斯的空工作区目录", account.calls.any {
            it.method == "dsh/workspaceList" && JsonFields.string(it.params, "backend") == "hermes"
        })
        assertEquals(setOf("."), account.calls.filter { it.method == "dsh/directoryList" }
            .map { JsonFields.string(it.params, "path") }.toSet())
        assertTrue("显式创建前不应有建会话请求", account.calls.none { it.method == "session/new" })
        return workspace
    }

    protected fun deliveryCarrier(
        workspace: RemoteWorkspace,
        frames: MutableSharedFlow<JsonValue>,
        prompts: Channel<Pair<String, CompletableDeferred<JsonValue>>>,
    ): RemoteSessionCarrier = object : RemoteSessionCarrier {
        override val backend = "codex"
        override val channel = connection.rpc
        override val capabilities = setOf(SessionCapability.SEND, SessionCapability.STREAM)
        override suspend fun workspaces() = listOf(workspace)
        override suspend fun sessions(workspace: RemoteWorkspace, page: PageRequest) = RemoteSessionPage(listOf(RemoteSessionRow(native, "已有会话标题", 1L, 1L)))
        override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow = error("不应新建")
        override suspend fun history(sessionId: String, page: PageRequest) = RemoteHistoryPage(emptyList())
        override fun follow(sessionId: String): Flow<JsonValue> = flow {
            emit(obj("type" to "remote-stream-ready"))
            emitAll(frames)
        }
        override suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?): JsonValue =
            CompletableDeferred<JsonValue>().also { prompts.send(requestId to it) }.await()
        override suspend fun interrupt(sessionId: String, generationId: String): JsonValue = obj()
        override suspend fun respond(sessionId: String, handle: String, allow: Boolean): JsonValue = obj()
        override suspend fun models(sessionId: String): RemoteModelCatalog = RemoteModelCatalog(emptyList(), emptyMap())
        override suspend fun selectModel(sessionId: String, selection: RemoteModelSelection) = selection
    }

    protected data class AcpCall(val method: String, val params: JsonValue.JObject)

    protected data class AcpPrompt(val params: JsonValue.JObject, val emitUpdate: suspend (JsonValue.JObject) -> Unit)

    protected inner class HermesAccount : RemoteAccountConnection {
        override val account = MutableStateFlow<RemoteActiveAccount?>(null)
        override val state = MutableStateFlow(RemoteAccountConnectionState.READY)
        val calls = CopyOnWriteArrayList<AcpCall>()
        val prompt = CompletableDeferred<AcpPrompt>()
        private val created = AtomicBoolean()
        private val nextGeneration = AtomicLong()
        private val peers = ConcurrentHashMap<String, AuthenticatedRemotePeer>()

        override suspend fun login(origin: String, email: String, password: String): RemoteLoginResult =
            error("本测试只恢复已认证账号")

        override suspend fun restore() = RemoteActiveAccount(ORIGIN, ACCOUNT_ID, 1).also { account.value = it }

        override suspend fun listHosts() = listOf(RemoteHostDevice("acp-host", "测试电脑", "linux", "membership", true))

        override suspend fun connect(hostDeviceId: String): RemoteRpcChannel {
            val generation = nextGeneration.incrementAndGet()
            val scope = RemoteRpcConnectionScope(ORIGIN, ACCOUNT_ID, hostDeviceId, "acp-client", "acp-connection-$generation", generation)
            peers[scope.connectionId] = AuthenticatedRemotePeer(
                scope, "sha256:" + "1".repeat(64), "sha256:" + "2".repeat(64), RemoteRole.CLIENT,
            )
            return AcpChannel(scope)
        }

        override fun authenticatedPeer(connectionId: String) = peers[connectionId]
            ?: throw RemoteRpcException("CONNECTION_BINDING_MISMATCH")

        override suspend fun logout() { account.value = null }

        private inner class AcpChannel(override val scope: RemoteRpcConnectionScope) : RemoteRpcChannel {
            override val capabilities = setOf("agent.acp.v1", "agent.acp.cursor.v1", "agent.acp.hermes.v1")
            override val workspaceTypes = listOf("cursor", "hermes").map { backend ->
                obj("id" to backend, "name" to backend, "capability" to "agent.acp.$backend.v1", "available" to true)
            }
            override val events = MutableSharedFlow<RemoteRpcEvent>()
            private val streams = ConcurrentHashMap<String, String>()
            private val transfers = ConcurrentHashMap<String, String>()

            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
                when (method) {
                    "harness.transport.describe", "agent.acp.transfer.open" -> obj()
                    "agent.acp.call" -> call(params)
                    "agent.acp.stream.open" -> {
                        streams[params.required("streamId")] = params.required("sessionId")
                        obj()
                    }
                    "agent.acp.stream.close" -> {
                        streams.remove(params.required("streamId"))
                        obj()
                    }
                    "agent.acp.transfer.chunk" -> {
                        transfers[params.required("transferId")] = params.required("data")
                        obj()
                    }
                    "agent.acp.transfer.commit" -> {
                        val bytes = Base64.getDecoder().decode(transfers.getValue(params.required("transferId")))
                        val envelope = requireNotNull(JsonFields.obj(Json.parse(bytes.decodeToString())))
                        obj("kind" to "inline", "response" to call(envelope))
                    }
                    "agent.acp.transfer.close" -> {
                        transfers.remove(params.required("transferId"))
                        obj()
                    }
                    else -> error("未预期的宿主请求：$method")
                }

            private fun call(envelope: JsonValue.JObject): JsonValue {
                val method = envelope.required("method")
                val params = requireNotNull(JsonFields.obj(JsonFields.field(envelope, "params")))
                calls += AcpCall(method, params)
                return when (method) {
                    "initialize" -> obj("capabilities" to obj("loadSession" to true, "methods" to listOf("session/load")))
                    "session/load" -> obj("sessionId" to params.required("sessionId"))
                    "session/new" -> {
                        check(created.compareAndSet(false, true)) { "重复创建测试会话" }
                        obj("sessionId" to HERMES_SESSION_ID)
                    }
                    "session/prompt" -> acceptPrompt(params)
                    else -> readDirectoryOrSession(method, params)
                }
            }

            private fun readDirectoryOrSession(method: String, params: JsonValue.JObject): JsonValue = when (method) {
                "dsh/workspaceList" -> workspaces(params.required("backend"))
                "dsh/directoryList" -> obj("path" to HERMES_CWD, "entries" to emptyList<JsonValue>(), "truncated" to false)
                "dsh/sessionList" -> sessions(params.required("backend"))
                "dsh/sessionHistory" -> obj("events" to emptyList<JsonValue>())
                "dsh/sessionModels" -> obj("groups" to emptyList<JsonValue>())
                else -> error("未预期的 ACP 请求：$method")
            }

            private fun workspaces(backend: String): JsonValue = when (backend) {
                "cursor" -> Json.of(listOf(obj("path" to "/workspace/cursor", "title" to "原工作区")))
                "hermes" -> Json.of(emptyList<JsonValue>())
                else -> error("未预期的后端")
            }

            private fun sessions(backend: String) = obj("items" to if (backend == "hermes" && created.get()) {
                listOf(obj("conversationId" to HERMES_SESSION_ID, "title" to "测试会话", "updatedAt" to 1))
            } else emptyList<JsonValue>())

            private fun acceptPrompt(params: JsonValue.JObject): JsonValue {
                // 固定 Host 在派发前严格校验提示字段。
                val meta = JsonFields.obj(JsonFields.field(params, "_meta"))
                val id = JsonFields.string(meta, "openandroidintelligence/clientRequestId")
                if (meta?.fields?.size != 1 || id.isNullOrBlank() || id.length > 128 || id.any { it in "\r\n\u0000" }) {
                    throw RemoteRpcException("INVALID_MESSAGE", origin = RemoteRpcFailureOrigin.REMOTE,
                        diagnostic = RemoteRpcDiagnostic("INVALID_MESSAGE", obj(
                            "code" to "INVALID_MESSAGE", "message" to "The ACP parameters are invalid.",
                        )))
                }
                val sessionId = params.required("sessionId")
                prompt.complete(AcpPrompt(params) { update -> emitUpdate(sessionId, update) })
                return obj("accepted" to true, "stopReason" to "in_progress")
            }

            private suspend fun emitUpdate(sessionId: String, update: JsonValue.JObject) {
                val streamIds = streams.filterValues { it == sessionId }.keys
                check(streamIds.isNotEmpty()) { "客户端尚未订阅该会话的 ACP 流" }
                val frame = obj("method" to "session/update", "params" to obj("sessionId" to sessionId, "update" to update))
                for (streamId in streamIds) {
                    events.emit(RemoteRpcEvent("agent.acp.frame", obj("streamId" to streamId, "frame" to frame)))
                }
            }

            override suspend fun close() { peers.remove(scope.connectionId) }
        }
    }

    private fun JsonValue.JObject.required(name: String): String =
        requireNotNull(JsonFields.string(this, name)) { "缺少请求字段 $name" }

    companion object {
        private const val ORIGIN = "https://acp-switch.example"
        private const val ACCOUNT_ID = "acp-switch-account"
        const val HERMES_CWD = "/workspace/canonical-hermes"
        const val HERMES_SESSION_ID = "hermes-session-native"
    }

    protected inner class Account : RemoteAccountConnection {
        override val account = MutableStateFlow<RemoteActiveAccount?>(null)
        override val state = MutableStateFlow(RemoteAccountConnectionState.READY)
        val rpc = Rpc()
        override suspend fun login(origin: String, email: String, password: String): RemoteLoginResult = error("测试只恢复账号")
        override suspend fun restore() = RemoteActiveAccount("https://delivery.example", "account", 1).also { account.value = it }
        override suspend fun listHosts() = listOf(RemoteHostDevice("host", "电脑", "linux", "membership", true))
        override suspend fun connect(hostDeviceId: String): RemoteRpcChannel = rpc
        override fun authenticatedPeer(connectionId: String) = AuthenticatedRemotePeer(rpc.scope, "sha256:" + "1".repeat(64), "sha256:" + "2".repeat(64), RemoteRole.CLIENT)
        override suspend fun logout() { account.value = null }
    }
    protected inner class Rpc : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://delivery.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("codex.appserver.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val prompts = Channel<CompletableDeferred<JsonValue>>(Channel.UNLIMITED)
        val inputs = CopyOnWriteArrayList<JsonValue>()
        val steers = Channel<CompletableDeferred<JsonValue>>(Channel.UNLIMITED)
        val historyReads = Channel<Unit>(Channel.UNLIMITED)
        var historyRecords: List<JsonValue> = emptyList()
        private val streamIds = ConcurrentHashMap<String, String>()
        // RPC 回调和失败诊断同时读写，诊断必须读取稳定快照。
        val calls = CopyOnWriteArrayList<String>()
        val sentFrames = CopyOnWriteArrayList<String>()
        private val transfers = mutableMapOf<String, MutableList<ByteArray>>()
        fun followCount(thread: String): Int = streamIds.values.count { it == thread }
        suspend fun failStream(thread: String, message: String) {
            val stream = streamIds.entries.single { it.value == thread }.key
            events.emit(RemoteRpcEvent("codex.app.stream.closed", obj(
                "streamId" to stream, "reason" to "failed", "failure" to obj("code" to "INVALID_MESSAGE", "message" to message),
            )))
        }
        suspend fun frame(method: String, params: JsonValue.JObject, thread: String = native) {
            sentFrames += method
            val fields = params.fields + ("threadId" to JsonValue.JString(thread))
            val subscribed = streamIds.entries.filter { it.value == thread }.map { it.key }
            check(subscribed.isNotEmpty()) { "没有订阅目标会话" }
            subscribed.forEach { stream ->
                events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to stream,
                    "frame" to obj("method" to method, "params" to JsonValue.JObject(fields)))))
            }
        }
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method + ":" + JsonFields.string(params, "method").orEmpty()
            fun text(value: JsonValue.JObject, name: String) = JsonFields.string(value, name) ?: error("缺少$name")
            when (method) {
                "codex.app.stream.open" -> { streamIds[text(params, "streamId")] = text(params, "threadId"); return obj() }
                "codex.app.stream.close" -> { streamIds.remove(text(params, "streamId")); return obj() }
                "codex.app.transfer.close" -> return obj()
                "codex.app.transfer.open" -> { transfers[text(params, "transferId")] = mutableListOf(); return obj() }
                "codex.app.transfer.chunk" -> { transfers.getValue(text(params, "transferId")) += Base64.getDecoder().decode(text(params, "data")); return obj() }
                "codex.app.transfer.commit" -> {
                    val bytes = transfers.getValue(text(params, "transferId")).fold(byteArrayOf()) { all, part -> all + part }
                    val envelope = JsonFields.obj(Json.parse(bytes.decodeToString())) ?: error("传输包无效")
                    return obj("kind" to "inline", "response" to call(envelope))
                }
            }
            assertEquals("codex.app.call", method)
            return call(params)
        }
        private suspend fun call(envelope: JsonValue.JObject): JsonValue = when (val method = JsonFields.string(envelope, "method")) {
            "turn/start" -> CompletableDeferred<JsonValue>().also {
                inputs += requireNotNull(JsonFields.field(JsonFields.obj(JsonFields.field(envelope, "params")), "input"))
                prompts.send(it)
            }.await()
            "turn/steer" -> CompletableDeferred<JsonValue>().also { steers.send(it) }.await()
            else -> directory(method, JsonFields.obj(JsonFields.field(envelope, "params")))
        }

        private fun directory(method: String?, params: JsonValue.JObject?): JsonValue = when (method) {
            "project/list" -> obj("data" to listOf(obj("id" to "workspace", "name" to "工作区", "roots" to listOf(obj("path" to "/workspace")))))
            // 这两个用来测试实时投递的会话都属于活动目录。
            "thread/list" -> if (JsonFields.bool(params, "archived") == true) obj("data" to emptyList<Any>())
            else obj("data" to listOf(obj("id" to native, "name" to "已有会话标题", "cwd" to "/workspace"),
                obj("id" to "other-thread", "name" to "另一个会话", "cwd" to "/workspace")))
            "thread/start" -> obj("thread" to obj("id" to assistantNative))
            "thread/read", "thread/resume" -> obj("thread" to obj("id" to (JsonFields.string(params, "threadId") ?: native)))
            "dsh/sessionHistory" -> {
                historyReads.trySend(Unit)
                obj("cursor" to historyRecords.size, "records" to historyRecords, "hasMore" to false)
            }
            "model/list" -> obj("data" to emptyList<Any>())
            else -> obj()
        }
        override suspend fun close() = Unit
    }
}
