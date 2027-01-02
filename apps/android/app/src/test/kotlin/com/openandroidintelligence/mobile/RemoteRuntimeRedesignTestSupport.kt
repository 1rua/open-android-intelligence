package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.remote.runtime.RemoteDataConnectionClosure
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.phone.PhoneActions
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ACCOUNT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ACP_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CHILD_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CHILD_TITLE
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CODEX
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CODEX_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.EMPTY_HOST
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.HARNESS
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.NEXT_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ORIGIN
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PI_HOST
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TARGET
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.agent
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.assistantRecord
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.child
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.permissions
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.todos
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before

/** 运行真实工作台、协议载体和加密存储，只替换认证后的通道和账号连接。 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class RemoteRuntimeRedesignTestSupport {
    protected val context get() = ApplicationProvider.getApplicationContext<Application>()
    private var root = SupervisorJob()
    protected lateinit var connection: FakeAccount
        private set
    protected lateinit var runtime: RemoteRuntime
        private set
    protected open fun phoneActions(): PhoneActions? = null
    protected open fun accountBoundary(): RemoteAccountConnection = connection
    protected open fun reconnectRandomSample(): Double = kotlin.random.Random.nextDouble()
    protected open suspend fun awaitRuntimeDelay(millis: Long) {
        if (millis > 0) awaitCancellation()
    }
    @Volatile protected var keyCreationHook: () -> Unit = {}
    protected val key: AesGcmKeyProvider = object : AesGcmKeyProvider {
        override fun getOrCreate(): SecretKeySpec {
            keyCreationHook()
            return SecretKeySpec(ByteArray(32) { 27 }, "AES")
        }
        override fun delete() = Unit
    }

    @Before fun setup() {
        // 生产应用也会在待命协程首次读取主线程。先同步完成同一份延迟初始化，再替换测试调度器。
        (context as? OpenAndroidIntelligenceApplication)?.backgroundRemoteRuntime
        Dispatchers.setMain(UnconfinedTestDispatcher())
        connection = FakeAccount()
        runtime = buildRuntime()
    }

    @After fun teardown(): Unit = runBlocking {
        try {
            if (::runtime.isInitialized) runtime.logout().finish()
        } finally {
            root.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }
    private fun buildRuntime(coldStart: Boolean = false, dispatcher: CoroutineDispatcher? = null): RemoteRuntime {
        return RemoteRuntime(
            context = context,
            scope = CoroutineScope(root + Dispatchers.Unconfined),
            phoneActions = phoneActions(),
            accountFactory = { accountBoundary() },
            localDocumentKeyProvider = key,
            recoveryPolicy = ConnectionRecoveryPolicy(offlineGracePeriodMillis = 0L, graceRetryAttempts = 0),
            delayFn = ::awaitRuntimeDelay,
            reconnectRandom = ::reconnectRandomSample,
            coldStartOnInit = coldStart,
            workbenchDispatcher = dispatcher,
        )
    }
    protected suspend fun restartRuntime(dispatcher: CoroutineDispatcher? = null) {
        runtime.closeRuntimeWithoutClearingCacheForTest()
        root.cancelAndJoin()
        root = SupervisorJob()
        connection = FakeAccount()
        runtime = buildRuntime(coldStart = true, dispatcher)
    }
    protected suspend fun openPrimary(backend: String = "harness", session: String = MAIN_SESSION) {
        runtime.restoreSessionIfAvailable().finish()
        runtime.selectAgent(agent(PRIMARY, backend), initialThreadId = local(session)).finish()
        // 直接选择 Agent 不保证设备目录已加载，按宿主 ID 切换前先完成目录刷新。
        runtime.refreshHosts().finish()
        assertEquals(setOf(PRIMARY, TARGET, PI_HOST, EMPTY_HOST), runtime.agentConnection.value.hosts.map { it.deviceId }.toSet())
        assertActive(PRIMARY, backend)
        val selected = requireNotNull(runtime.controller.value)
        withTimeout(TEST_TIMEOUT) { selected.state.first { it.isOnline && it.activeThreadId == local(session) } }
    }

    protected fun assertActive(hostId: String, backend: String) {
        val current = runtime.agentConnection.value
        assertEquals("宿主切换状态 ${current.phase}，错误 ${current.errorCode}",
            agent(hostId, backend), current.activeAgent)
        assertEquals(AgentConnectionPhase.CONNECTED, current.phase)
        assertNull(current.switchingHostId)
        assertFalse(current.busy)
    }

    protected suspend fun awaitAgent(predicate: (AgentConnectionState) -> Boolean): AgentConnectionState =
        withTimeout(TEST_TIMEOUT) { runtime.agentConnection.first { predicate(it) } }

    protected suspend fun awaitQuick(predicate: (SessionQuickControlState) -> Boolean): SessionQuickControlState =
        withTimeout(TEST_TIMEOUT) { runtime.quickControlState.first { predicate(it) } }

    protected suspend fun Job.finish() = withTimeout(TEST_TIMEOUT) { join() }

    protected data class RpcCall(val endpoint: String, val args: JsonValue.JObject)
    protected data class OpenStream(val id: String, val prefix: String, val endpoint: String, val args: JsonValue.JObject)

    protected class FakeAccount : RemoteAccountConnection {
        @Volatile var restorableAccount = RemoteActiveAccount(ORIGIN, ACCOUNT, 1)
        override val account = MutableStateFlow<RemoteActiveAccount?>(null)
        override val state = MutableStateFlow(RemoteAccountConnectionState.READY)
        private val directory = listOf(PRIMARY, TARGET, PI_HOST, EMPTY_HOST).map { id ->
            RemoteHostDevice(id, id, "linux", "member-$id", online = true)
        }
        override val dataConnectionClosures = MutableSharedFlow<RemoteDataConnectionClosure>(replay = 1)
        private val channels = CopyOnWriteArrayList<FakeChannel>()
        @Volatile var primaryCapabilities = setOf(HARNESS, CODEX)
        @Volatile var clientDeviceId = "client"
        @Volatile var phoneProbe: suspend (RemoteRpcConnectionScope, JsonValue.JObject) -> JsonValue =
            { _, _ -> error("未授权手机探测") }
        @Volatile var connectHook: suspend (String) -> Unit = {}
        @Volatile var closeHook: suspend (FakeChannel) -> Unit = {}
        @Volatile var chatReply: (suspend (String, JsonValue.JObject) -> JsonValue?)? = null
        @Volatile var workspaceHook: suspend (String) -> Unit = {}
        @Volatile var firstWorkspaceSessionIds = listOf(MAIN_SESSION, NEXT_SESSION, CHILD_SESSION)
        @Volatile var secondWorkspaceSessionIds = listOf("s2", "s3", "s4")
        @Volatile var sessionsByRecentUpdate = listOf(MAIN_SESSION, NEXT_SESSION, "s2", "s3", "s4")
        @Volatile var workspaceEndsBeforeBaselineForHost: String? = null
        @Volatile var harnessProjectionReply: ((String) -> JsonValue)? = null
        @Volatile var harnessPresetHook: suspend () -> Unit = {}
        @Volatile var harnessPermissionProjection: (String) -> JsonValue = ::permissions
        @Volatile var harnessPermissionCatalog: suspend () -> JsonValue = { error("未配置权限目录") }
        @Volatile var harnessControlBaseline: suspend () -> JsonValue? = { null }
        @Volatile var jobKillHook: suspend (String) -> Unit = {}
        @Volatile var acpHistoryHook: suspend () -> JsonValue? = { null }
        @Volatile var acpPresetHook: suspend () -> Unit = {}

        override fun peekRestorableAccount() = restorableAccount
        override suspend fun restore(): RemoteActiveAccount = restorableAccount.also {
            account.value = it
            state.value = RemoteAccountConnectionState.CONNECTED
        }
        override suspend fun listHosts() = directory
        override suspend fun login(origin: String, email: String, password: String): RemoteLoginResult =
            error("本夹具只用已认证账号恢复")

        override suspend fun connect(hostDeviceId: String): RemoteRpcChannel {
            connectHook(hostDeviceId)
            val capabilities = when (hostDeviceId) {
                PRIMARY -> primaryCapabilities
                TARGET -> setOf(HARNESS, CODEX)
                PI_HOST -> setOf("agent.acp.v1", "agent.acp.pi.v1")
                EMPTY_HOST -> emptySet()
                else -> error("意外连接到宿主 $hostDeviceId")
            }
            val route = if (hostDeviceId == PRIMARY) RemoteTransportType.LAN else RemoteTransportType.RELAY
            return FakeChannel(this, hostDeviceId, channels.size + 1L, capabilities, route).also { channels += it }
        }

        override fun authenticatedPeer(connectionId: String): AuthenticatedRemotePeer = AuthenticatedRemotePeer(
            channels.single { it.scope.connectionId == connectionId && !it.closed }.scope,
            "sha256:" + "1".repeat(64), "sha256:" + "2".repeat(64), RemoteRole.CLIENT,
        )

        override suspend fun logout() { account.value = null }

        fun host(id: String): RemoteHostDevice = directory.single { it.deviceId == id }
        fun channel(hostId: String): FakeChannel = channels.last { it.scope.hostDeviceId == hostId }
        suspend fun emitClosure(channel: FakeChannel) {
            dataConnectionClosures.emit(RemoteDataConnectionClosure(channel.scope, "TRANSPORT_CLOSED"))
        }
    }

    protected class FakeChannel(
        private val owner: FakeAccount,
        hostId: String,
        generation: Long,
        override val capabilities: Set<String>,
        initialTransport: RemoteTransportType,
    ) : RemoteRpcChannel {
        override val scope = requireNotNull(owner.account.value).let { account ->
            RemoteRpcConnectionScope(account.origin, account.accountId, hostId, owner.clientDeviceId, "connection-$generation", generation)
        }
        override val activeTransport = MutableStateFlow<RemoteTransportType?>(initialTransport)
        override val events = MutableSharedFlow<RemoteRpcEvent>(extraBufferCapacity = 32)
        @Volatile var closed = false
            private set
        @Volatile var describeFailure: RemoteRpcException? = null
        @Volatile var onDescribe: (Long) -> Unit = {}
        val calls = CopyOnWriteArrayList<RpcCall>()
        private val streams = MutableStateFlow<Map<String, OpenStream>>(emptyMap())
        private val transferBodies = ConcurrentHashMap<String, String>()
        private val teamEnabled = ConcurrentHashMap<String, Boolean>()
        private val currentPresets = ConcurrentHashMap<String, String>()

        suspend fun awaitStream(endpoint: String, predicate: (OpenStream) -> Boolean = { true }): OpenStream =
            withTimeout(TEST_TIMEOUT) {
                streams.first { active -> active.values.any { it.endpoint == endpoint && predicate(it) } }
                    .values.first { it.endpoint == endpoint && predicate(it) }
            }

        suspend fun awaitClosed(stream: OpenStream) {
            withTimeout(TEST_TIMEOUT) { streams.first { stream.id !in it } }
        }

        suspend fun emitFrame(stream: OpenStream, frame: JsonValue) {
            val data = if (stream.prefix == "harness.remote") obj("streamId" to stream.id, "hasValue" to true, "value" to frame)
                else obj("streamId" to stream.id, "frame" to frame)
            events.emit(RemoteRpcEvent("${stream.prefix}.frame", data))
        }

        // 问答与工作台各占一条控制流。切换会话时等待旧的工作台订阅退出。
        suspend fun awaitControls(previous: List<OpenStream> = emptyList()) = withTimeout(TEST_TIMEOUT) {
            streams.first { map -> map.values.count { it.endpoint == "session/control" } >= 2 && previous.count { it.id in map } < 2 }
                .values.filter { it.endpoint == "session/control" }
        }
        suspend fun failStream(stream: OpenStream, code: String) {
            events.emit(RemoteRpcEvent("${stream.prefix}.stream.closed", obj(
                "streamId" to stream.id, "reason" to "failed", "failure" to obj("code" to code),
            )))
        }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (closed) throw RemoteRpcException("TRANSPORT_CLOSED", RemoteDeliveryOutcome.NOT_SENT)
            if (method == "harness.transport.describe") {
                onDescribe(timeoutMs)
                describeFailure?.let { throw it }
            }
            if (method == "loopback.call") return owner.phoneProbe(scope, params)
            return invokeChat(method, params)
        }

        private suspend fun invokeChat(method: String, params: JsonValue.JObject): JsonValue {
            return when (method) {
                "harness.remote.stream.open" -> openHarnessStream(params)
                "codex.app.stream.open" -> openCodexStream(params)
                "agent.acp.stream.open", "harness.transport.describe" -> obj()
                "harness.remote.stream.close", "codex.app.stream.close", "agent.acp.stream.close" -> closeStream(params)
                "harness.remote.call" -> harnessCall(params)
                "codex.app.call" -> codexCall(params)
                "agent.acp.call" -> acpCall(params)
                else -> handleTransfer(method, params)
            }
        }

        private suspend fun openHarnessStream(params: JsonValue.JObject): JsonValue {
            val stream = OpenStream(
                id = requireNotNull(params.text("streamId")),
                prefix = "harness.remote",
                endpoint = requireNotNull(params.text("endpoint")),
                args = requireNotNull(params.child("payload")?.child("args")),
            )
            streams.update { it + (stream.id to stream) }
            if (stream.endpoint == "workspace/follow") {
                owner.workspaceHook(scope.hostDeviceId)
                if (owner.workspaceEndsBeforeBaselineForHost == scope.hostDeviceId) {
                    events.emit(RemoteRpcEvent("harness.remote.stream.closed", obj("streamId" to stream.id, "reason" to "completed")))
                    return obj()
                }
                emitFrame(stream, obj("type" to "baseline", "value" to obj("items" to listOf(
                    obj("workspaceId" to "one", "path" to "/one", "sessionIds" to owner.firstWorkspaceSessionIds),
                    obj("workspaceId" to "two", "path" to "/two", "sessionIds" to owner.secondWorkspaceSessionIds),
                ))))
            }
            if (stream.endpoint == "session/control") owner.harnessControlBaseline()?.let { emitFrame(stream, it) }
            return obj()
        }

        private fun openCodexStream(params: JsonValue.JObject): JsonValue {
            val stream = OpenStream(requireNotNull(params.text("streamId")), "codex.app", "codex.app", params)
            streams.update { it + (stream.id to stream) }
            return obj()
        }

        private fun closeStream(params: JsonValue.JObject): JsonValue {
            val id = requireNotNull(params.text("streamId"))
            streams.update { it - id }
            return obj()
        }

        private suspend fun handleTransfer(method: String, params: JsonValue.JObject): JsonValue = when (method) {
            "codex.app.transfer.open", "agent.acp.transfer.open" -> obj()
            "codex.app.transfer.chunk", "agent.acp.transfer.chunk" -> {
                check(JsonFields.int(params, "index") == 0)
                val body = requireNotNull(params.text("data"))
                transferBodies[requireNotNull(params.text("transferId"))] = Base64.getDecoder().decode(body).decodeToString()
                obj()
            }
            "codex.app.transfer.commit", "agent.acp.transfer.commit" -> {
                val id = requireNotNull(params.text("transferId"))
                val body = requireNotNull(JsonFields.obj(Json.parse(transferBodies.getValue(id))))
                val reply = if (method.startsWith("agent.acp")) acpCall(body) else codexCall(body)
                obj("kind" to "inline", "response" to reply)
            }
            "codex.app.transfer.close", "agent.acp.transfer.close" -> {
                transferBodies.remove(requireNotNull(params.text("transferId")))
                obj()
            }
            else -> obj()
        }

        private suspend fun harnessCall(params: JsonValue.JObject): JsonValue {
            val endpoint = requireNotNull(params.text("endpoint"))
            val args = requireNotNull(params.child("payload")?.child("args"))
            calls += RpcCall(endpoint, args)
            val reply = owner.chatReply?.invoke(endpoint, args) ?: if (endpoint.startsWith("session/")) readHarnessSession(endpoint, args) else runHarnessControl(endpoint, args)
            return obj("ok" to true, "value" to reply)
        }

        private fun readHarnessSession(endpoint: String, args: JsonValue.JObject): JsonValue = when (endpoint) {
            "session/list" -> obj("items" to owner.sessionsByRecentUpdate.mapIndexed { index, id ->
                obj("sessionId" to id, "title" to id, "createdAt" to (index + 1), "updatedAt" to (10 - index))
            } + obj("sessionId" to CHILD_SESSION, "title" to CHILD_TITLE, "parentSessionId" to MAIN_SESSION,
                "origin" to "subagent", "running" to true))
            "session/page" -> if (args.child("request")?.child("address").text("kind") == "subagent") {
                obj("cursor" to 1, "records" to listOf(assistantRecord(1, "子会话历史回复")), "hasMore" to false)
            } else {
                obj("cursor" to 0, "records" to emptyList<Any>(), "hasMore" to false)
            }
            "session/modelCatalog" -> obj("routableProviders" to emptyList<Any>(), "groups" to emptyList<Any>(), "failures" to emptyList<Any>())
            "session/projections" -> {
                val id = requireNotNull(args.child("request").text("sessionId"))
                owner.harnessProjectionReply?.invoke(id) ?: obj("kind" to "sequenced", "asOfSeq" to 0, "values" to obj(
                    "todos" to todos(if (id == NEXT_SESSION) "新会话待办" else "初始待办"),
                    "agentTeam" to obj("id" to "team-$id", "enabled" to (teamEnabled[id] == true)),
                    "permissions" to owner.harnessPermissionProjection(currentPresets[id] ?: "workspace-write"),
                ))
            }
            else -> obj()
        }

        private suspend fun runHarnessControl(endpoint: String, args: JsonValue.JObject): JsonValue = when (endpoint) {
            "permissionPresets/catalog" -> owner.harnessPermissionCatalog()
            "agentTeams/setEnabled" -> {
                teamEnabled[requireNotNull(args.text("agentId"))] = requireNotNull(JsonFields.bool(args, "enabled"))
                obj()
            }
            "job/kill" -> {
                owner.jobKillHook(requireNotNull(args.child("request").text("jobId")))
                obj()
            }
            "commands/execute" -> {
                owner.harnessPresetHook()
                currentPresets[requireNotNull(args.text("agentId"))] = requireNotNull(args.text("line")).removePrefix("/permission ")
                obj("result" to obj("kind" to "success"))
            }
            "commands/list" -> obj("items" to emptyList<Any>())
            else -> obj()
        }

        private fun validateCodexPreset(method: String, args: JsonValue.JObject) {
            if (method == "thread/resume" && args.text("permissionPreset") !in setOf(null, "workspace-write", "danger-full-access")) {
                throw RemoteRpcException("INVALID_MESSAGE")
            }
        }
        private suspend fun codexCall(envelope: JsonValue.JObject): JsonValue {
            val method = requireNotNull(envelope.text("method"))
            val args = requireNotNull(envelope.child("params"))
            calls += RpcCall(method, args)
            validateCodexPreset(method, args)
            owner.chatReply?.invoke(method, args)?.let { return it }
            return when (method) {
                "project/list" -> obj("data" to listOf(obj("id" to "codex-workspace", "roots" to listOf(obj("path" to "/codex")))))
                "thread/list" -> obj("data" to listOf(obj("id" to CODEX_SESSION, "name" to "Codex", "cwd" to "/codex",
                    "createdAt" to 1, "updatedAt" to 10)).filterNot { JsonFields.bool(args, "archived") == true })
                "dsh/sessionHistory" -> obj("cursor" to 0, "records" to emptyList<Any>(), "hasMore" to false)
                "model/list" -> obj("data" to emptyList<Any>())
                "thread/read" -> obj("thread" to obj("id" to CODEX_SESSION))
                "thread/resume" -> {
                    obj("permissionPreset" to args.text("permissionPreset"))
                }
                else -> obj()
            }
        }

        private suspend fun acpCall(envelope: JsonValue.JObject): JsonValue {
            val method = requireNotNull(envelope.text("method"))
            val args = requireNotNull(envelope.child("params"))
            calls += RpcCall(method, args)
            owner.chatReply?.invoke(method, args)?.let { return it }
            return when (method) {
                "initialize" -> obj("capabilities" to obj("methods" to listOf("dsh/sessionModes", "session/set_mode")))
                "dsh/workspaceList" -> Json.of(listOf(obj("path" to "/pi")))
                "dsh/sessionList" -> obj("items" to listOf(obj("conversationId" to ACP_SESSION, "title" to "Pi")))
                "dsh/sessionHistory" -> obj("events" to emptyList<Any>(), "modes" to owner.acpHistoryHook())
                "dsh/sessionModes" -> obj()
                "session/set_mode" -> {
                    owner.acpPresetHook()
                    obj("currentModeId" to args.text("modeId"))
                }
                "dsh/selectPermission" -> error("客户端不能派发通用权限写入")
                else -> obj()
            }
        }

        override suspend fun close() {
            owner.closeHook(this)
            closed = true
        }
    }
}

internal object RemoteRuntimeRedesignTestData {
    const val TEST_TIMEOUT = 10_000L
    const val ORIGIN = "https://redesign.example"
    const val ACCOUNT = "redesign-account"
    const val PRIMARY = "host-primary"
    const val TARGET = "host-target"
    const val PI_HOST = "host-pi"
    const val EMPTY_HOST = "host-empty"
    const val HARNESS = "harness.remote.v3"
    const val CODEX = "codex.appserver.v1"
    const val MAIN_SESSION = "s1"
    const val NEXT_SESSION = "s-next"
    const val CHILD_SESSION = "s-child"
    const val CHILD_TITLE = "审阅子会话"
    const val JOB_ID = "job-1"
    const val CODEX_SESSION = "cx-thread"
    const val ACP_SESSION = "pi-thread"

    fun agent(hostId: String, backend: String) = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(ORIGIN), ACCOUNT, hostId, BackendId(backend))
    fun local(nativeId: String) = RemoteLocalIds.encode(nativeId)
    fun obj(vararg fields: Pair<String, Any?>) = JsonValue.JObject(fields.map { (name, value) -> name to Json.of(value) })
    fun JsonValue.JObject?.text(name: String): String? = JsonFields.string(this, name)
    fun JsonValue.JObject?.child(name: String): JsonValue.JObject? = JsonFields.obj(JsonFields.field(this, name))

    fun todos(content: String, status: String = "pending") = listOf(obj("id" to "task", "content" to content, "status" to status))
    fun permissions(preset: String) = obj("currentValue" to preset, "options" to listOf(
        obj("value" to "workspace-write", "name" to "Workspace"),
        obj("value" to "danger-full-access", "name" to "Full access"),
    ))
    fun job(id: String, owner: String, status: String = "running") = obj("id" to id, "label" to id, "owner" to owner, "status" to status)
    fun jobRows(vararg jobs: JsonValue.JObject) = obj("type" to "rows", "jobs" to jobs.toList())

    fun assistantRecord(seq: Int, text: String) = obj("type" to "event", "event" to obj(
        "seq" to seq, "type" to "assistant/message", "data" to obj("message" to obj(
            "id" to "child-reply-$seq", "content" to listOf(obj("type" to "text", "text" to text)),
        )),
    ))
}
