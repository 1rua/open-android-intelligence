package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.remote.EndpointAvailability
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.remote.runtime.RemoteHostConnectionState
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.AndroidAuditStore
import com.openandroidintelligence.kernel.DeveloperTrustMode
import com.openandroidintelligence.kernel.HostEnvelope
import com.openandroidintelligence.kernel.InMemoryAuditSink
import com.openandroidintelligence.kernel.InMemoryPairingGrantStore
import com.openandroidintelligence.kernel.NativePluginLoader
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.kernel.PhoneLimits
import com.openandroidintelligence.kernel.PluginKernel
import com.openandroidintelligence.mobile.plugins.thirdPartyOnlyHost
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteAcpHermesSwitchTest {
    private val root = SupervisorJob()
    private val account = Account()
    private lateinit var runtime: RemoteRuntime

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val context = ApplicationProvider.getApplicationContext<Application>()
        val audit = AndroidAuditStore(InMemoryAuditSink())
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
        val trust = DeveloperTrustMode()
        val host = thirdPartyOnlyHost(context, grants, trust, NativePluginLoader(trust), "hermes-switch-tests")
        host.attach(PluginKernel(
            HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities), host.runtimes,
            audit, trust, host.nativeLoader, host.selector, grants::currentKernelGrant,
            mediate = host::mediate, authorizeInvocation = host::authorizeKernelInvocation,
        ))
        val key = object : AesGcmKeyProvider {
            override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 42 }, "AES")
            override fun delete() = Unit
        }
        runtime = RemoteRuntime(context, CoroutineScope(root + Dispatchers.Unconfined), host, grants,
            { _, _, _ -> false }, { account }, key)
    }

    @After
    fun close() = runBlocking<Unit> {
        try {
            if (::runtime.isInitialized) runtime.logout().join()
        } finally {
            root.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `赫尔墨斯工作区为空时仍可切换并在宿主规范目录新建会话和收发消息`() = runBlocking {
        runtime.restoreSessionIfAvailable().join()
        runtime.discover(account.listHosts().single()).join()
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

        val controller = requireNotNull(runtime.controller.value)
        runtime.createSessionInWorkspace(workspace).join()
        val conversation = RemoteLocalIds.encode(HERMES_SESSION_ID)
        withTimeout(5_000) {
            controller.state.first { it.activeThreadId == conversation && it.historyHydrated }
        }
        val creation = account.calls.single { it.method == "session/new" }.params
        assertEquals("hermes", JsonFields.string(creation, "backend"))
        assertEquals(HERMES_CWD, JsonFields.string(creation, "cwd"))

        val draft = "请回复一条测试消息"
        controller.editDraft(draft)
        controller.sendDraft()
        val prompt = withTimeout(5_000) { account.prompt.await() }
        assertEquals("hermes", JsonFields.string(prompt.params, "backend"))
        assertEquals(HERMES_SESSION_ID, JsonFields.string(prompt.params, "sessionId"))
        assertEquals(Json.of(listOf(obj("type" to "text", "text" to draft))), JsonFields.field(prompt.params, "prompt"))

        val reply = "赫尔墨斯实时回复"
        prompt.emitUpdate(obj("sessionUpdate" to "agent_message_chunk", "content" to obj("type" to "text", "text" to reply)))
        withTimeout(5_000) {
            controller.state.first { state ->
                state.activeThreadId == conversation &&
                    (state.timeline as? Loadable.Ready)?.value.orEmpty().any { !it.isUser && it.text == reply }
            }
        }
        prompt.emitUpdate(obj("sessionUpdate" to "prompt_completed", "stopReason" to "end_turn"))
        val completed = withTimeout(5_000) { controller.state.first { it.generation == GenerationState.COMPLETED } }
        assertEquals(conversation, completed.activeThreadId)
    }

    private data class AcpCall(val method: String, val params: JsonValue.JObject)

    private data class Prompt(val params: JsonValue.JObject, val emitUpdate: suspend (JsonValue.JObject) -> Unit)

    private class Account : RemoteAccountConnection {
        override val account = MutableStateFlow<RemoteActiveAccount?>(null)
        override val state = MutableStateFlow(RemoteAccountConnectionState.READY)
        override val hostState = MutableStateFlow(RemoteHostConnectionState.ONLINE)
        val calls = CopyOnWriteArrayList<AcpCall>()
        val prompt = CompletableDeferred<Prompt>()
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
                    "dsh/workspaceList" -> when (params.required("backend")) {
                        "cursor" -> Json.of(listOf(obj("path" to "/workspace/cursor", "title" to "原工作区")))
                        "hermes" -> Json.of(emptyList<JsonValue>())
                        else -> error("未预期的后端")
                    }
                    "dsh/directoryList" -> obj("path" to HERMES_CWD, "entries" to emptyList<JsonValue>(), "truncated" to false)
                    "dsh/sessionList" -> obj("items" to if (params.required("backend") == "hermes" && created.get()) {
                        listOf(obj("conversationId" to HERMES_SESSION_ID, "title" to "测试会话", "updatedAt" to 1))
                    } else emptyList<JsonValue>())
                    "session/new" -> {
                        check(created.compareAndSet(false, true)) { "重复创建测试会话" }
                        obj("sessionId" to HERMES_SESSION_ID)
                    }
                    "dsh/sessionHistory" -> obj("events" to emptyList<JsonValue>())
                    "dsh/sessionModels" -> obj("groups" to emptyList<JsonValue>())
                    "session/prompt" -> {
                        val sessionId = params.required("sessionId")
                        prompt.complete(Prompt(params) { update -> emitUpdate(sessionId, update) })
                        obj("accepted" to true, "stopReason" to "in_progress")
                    }
                    else -> error("未预期的 ACP 请求：$method")
                }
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

    private companion object {
        const val ORIGIN = "https://acp-switch.example"
        const val ACCOUNT_ID = "acp-switch-account"
        const val HERMES_CWD = "/workspace/canonical-hermes"
        const val HERMES_SESSION_ID = "hermes-session-native"

        fun obj(vararg fields: Pair<String, Any?>) = Json.of(linkedMapOf(*fields)) as JsonValue.JObject

        fun JsonValue.JObject.required(name: String): String =
            requireNotNull(JsonFields.string(this, name)) { "缺少请求字段 $name" }
    }
}
