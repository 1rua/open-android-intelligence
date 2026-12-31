package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistration
import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.remote.runtime.RemoteDataConnectionClosure
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule

abstract class RemoteWorkspaceUiFixture {
    @get:Rule val compose = createComposeRule()
    protected val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val root = SupervisorJob()
    private val scope = CoroutineScope(root + Dispatchers.Default)
    protected lateinit var account: FakeUiAccountConnection
    protected lateinit var runtime: RemoteRuntime
    protected val origin = "https://remote.example"
    protected val accountId = "acct-ui-decouple"
    private val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 41 }, "AES")
        override fun delete() = Unit
    }

    @Before
    fun setup() {
        account = FakeUiAccountConnection()
        runtime = newRuntime()
    }

    protected fun newRuntime(): RemoteRuntime {
        return RemoteRuntime(
            context = context,
            scope = scope,
            accountFactory = { account },
            localDocumentKeyProvider = key,
            coldStartOnInit = false,
        )
    }

    @After
    fun teardown() {
        runBlocking {
            withTimeout(5_000) {
                if (::runtime.isInitialized) runtime.logout().join()
                root.cancelAndJoin()
            }
        }
    }

    protected inner class FakeUiAccountConnection : RemoteAccountConnection {
        override val account = MutableStateFlow<RemoteActiveAccount?>(null)
        override val state = MutableStateFlow(RemoteAccountConnectionState.CONNECTED)
        override val dataConnectionClosures = MutableSharedFlow<RemoteDataConnectionClosure>(replay = 1)
        val channels = CopyOnWriteArrayList<FakeUiChannel>()
        private val peers = mutableMapOf<String, AuthenticatedRemotePeer>()
        var beforeConnect: suspend (String) -> Unit = {}
        @Volatile var primaryThreadTitle = "一号会话"
        @Volatile var primaryWorkspacePath = "/repo/one"
        var restorable: RemoteActiveAccount? = RemoteActiveAccount(origin, accountId, 1)
        var availableHosts = listOf(
            RemoteHostDevice("host-1", "主力电脑", "linux", "membership", true),
            RemoteHostDevice("host-2", "工作站", "linux", "membership", true),
        )

        override fun peekRestorableAccount(): RemoteActiveAccount? = account.value ?: restorable
        override suspend fun login(origin: String, email: String, password: String): RemoteLoginResult {
            account.value = RemoteActiveAccount(origin, email, (account.value?.epoch ?: 0) + 1)
            return RemoteLoginResult(
                email,
                RemoteRoleRegistration(RemoteRole.CLIENT, RemoteRoleRegistrationState.REGISTERED),
            )
        }
        override suspend fun restore(): RemoteActiveAccount? = restorable?.also { account.value = it }
        override suspend fun listHosts(): List<RemoteHostDevice> = availableHosts
        override suspend fun connect(hostDeviceId: String): RemoteRpcChannel {
            val active = requireNotNull(account.value)
            beforeConnect(hostDeviceId)
            return FakeUiChannel(channels.size + 1, hostDeviceId, active, this).also { ch ->
                channels += ch
                peers[ch.scope.connectionId] = AuthenticatedRemotePeer(
                    ch.scope,
                    "sha256:" + "1".repeat(64),
                    "sha256:" + "2".repeat(64),
                    RemoteRole.CLIENT,
                )
            }
        }

        override fun authenticatedPeer(connectionId: String): AuthenticatedRemotePeer =
            peers[connectionId] ?: throw RemoteRpcException("CONNECTION_BINDING_MISMATCH")

        override suspend fun logout() {
            account.value = null
            restorable = null
        }

        fun releasePeer(id: String) {
            peers.remove(id)
        }
    }

    protected inner class FakeUiChannel(gen: Int, hostId: String, account: RemoteActiveAccount,
        private val owner: FakeUiAccountConnection) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope(account.origin, account.accountId, hostId, "client", "ui-conn-$gen", gen.toLong())
        override val capabilities = if (hostId == "host-1") setOf("harness.remote.v3") else setOf("codex.appserver.v1")
        override val workspaceTypes = if (hostId == "host-1") emptyList() else listOf(
            Json.of(
                mapOf(
                    "id" to "codex",
                    "name" to "Codex",
                    "capability" to "codex.appserver.v1",
                    "available" to true,
                )
            ) as JsonValue.JObject
        )
        override val events = MutableSharedFlow<RemoteRpcEvent>(extraBufferCapacity = 16)
        @Volatile var closed = false

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (closed) throw RemoteRpcException("TRANSPORT_CLOSED", RemoteDeliveryOutcome.NOT_SENT)
            return when (method) {
                "harness.remote.stream.open" -> openHarnessStream(params)
                "harness.remote.call" -> callHarness(params)
                "codex.app.call" -> callCodex(params)
                else -> Json.of(emptyMap<String, Any>())
            }
        }

        private suspend fun openHarnessStream(params: JsonValue.JObject): JsonValue {
            val endpoint = JsonFields.string(params, "endpoint")
            val streamId = JsonFields.string(params, "streamId")
            if (endpoint == "workspace/follow") {
                events.emit(
                    RemoteRpcEvent(
                        "harness.remote.frame",
                        Json.of(
                            mapOf(
                                "streamId" to streamId, "hasValue" to true,
                                "value" to mapOf(
                                    "type" to "baseline",
                                    "value" to mapOf(
                                        "items" to listOf(
                                            mapOf("workspaceId" to "one", "title" to "工作区一", "path" to owner.primaryWorkspacePath, "sessionIds" to listOf("s1")),
                                            mapOf("workspaceId" to "two", "title" to "工作区二", "path" to "/repo/two", "sessionIds" to listOf("s2")),
                                        )
                                    ),
                                ),
                            )
                        ),
                    )
                )
            }
            return Json.of(emptyMap<String, Any>())
        }

        private fun callHarness(params: JsonValue.JObject): JsonValue {
            val value = when (JsonFields.string(params, "endpoint")) {
                "session/list" -> Json.of(
                    mapOf(
                        "items" to listOf(
                            mapOf("sessionId" to "s1", "title" to owner.primaryThreadTitle, "updatedAt" to 100),
                            mapOf("sessionId" to "s2", "title" to "二号会话", "updatedAt" to 200),
                        )
                    )
                )
                "session/page" -> Json.of(mapOf("cursor" to 0, "records" to emptyList<Any>(), "hasMore" to false))
                "session/modelCatalog" -> Json.of(mapOf("default" to mapOf("provider" to "provider", "model" to "model"), "routableProviders" to emptyList<Any>(), "groups" to emptyList<Any>(), "failures" to emptyList<Any>()))
                "session/projections" -> Json.of(mapOf("kind" to "sequenced", "asOfSeq" to 0, "values" to emptyMap<String, Any>()))
                "commands/list" -> Json.of(mapOf("items" to emptyList<Any>()))
                else -> Json.of(emptyMap<String, Any>())
            }
            return Json.of(mapOf("ok" to true, "value" to value))
        }

        private fun callCodex(params: JsonValue.JObject): JsonValue = when (JsonFields.string(params, "method")) {
            "project/list" -> Json.of(
                mapOf(
                    "data" to listOf(
                        mapOf("id" to "cx-one", "name" to "Codex项目", "roots" to listOf(mapOf("path" to "/cx-one"))),
                    )
                )
            )
            "thread/list" -> if (JsonFields.bool(JsonFields.obj(JsonFields.field(params, "params")), "archived") == true) {
                Json.of(mapOf("data" to emptyList<Any>()))
            } else Json.of(
                mapOf(
                    "data" to listOf(
                        mapOf("id" to "cx-1", "name" to "Codex会话", "cwd" to "/cx-one", "createdAt" to 1, "updatedAt" to 10)
                    )
                )
            )
            "dsh/sessionHistory" -> Json.of(mapOf("cursor" to 0, "records" to emptyList<Any>(), "hasMore" to false))
            "model/list" -> Json.of(mapOf("data" to emptyList<Any>()))
            "thread/read" -> Json.of(mapOf("thread" to mapOf("id" to "cx-1")))
            else -> Json.of(emptyMap<String, Any>())
        }

        override suspend fun close() {
            closed = true
            owner.releasePeer(scope.connectionId)
        }
    }
}
