package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.mobile.plugins.thirdPartyOnlyHost
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class RemoteConnectionFixture {
    protected val context get() = ApplicationProvider.getApplicationContext<Application>()
    protected val root = SupervisorJob()
    protected val scope = CoroutineScope(root + Dispatchers.Unconfined)
    protected lateinit var account: FakeAccountConnection
    protected lateinit var runtime: RemoteRuntime
    protected lateinit var grants: PairingGrantStateHolder
    protected val origin = "https://remote.example"
    protected val accountId = "acct-lifecycle"
    protected val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 31 }, "AES")
        override fun delete() = Unit
    }

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        account = FakeAccountConnection()
        runtime = buildRuntime()
    }

    @After
    fun teardown() = runBlocking {
        if (::runtime.isInitialized) runtime.logout().join()
        root.cancelAndJoin()
        Dispatchers.resetMain()
    }

    protected fun buildRuntime(
        policy: ConnectionRecoveryPolicy = ConnectionRecoveryPolicy(
            offlineGracePeriodMillis = 200L,
            graceRetryAttempts = 2,
            graceRetryDelayMillis = 20L,
            backgroundReconnectInitialDelayMillis = 40L,
            backgroundReconnectMaxDelayMillis = 120L,
        ),
        delayFn: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        customScope: CoroutineScope = scope,
        customAccount: FakeAccountConnection = account,
        customKeyProvider: AesGcmKeyProvider = key,
        coldStartOnInit: Boolean = true,
        reconnectRandom: () -> Double = { 0.5 },
    ): RemoteRuntime {
        val audit = AndroidAuditStore(InMemoryAuditSink())
        grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
        val trust = DeveloperTrustMode()
        val host = thirdPartyOnlyHost(context, grants, trust, NativePluginLoader(trust), "lifecycle-tests")
        host.attach(
            PluginKernel(
                HostEnvelope(host.hostCapabilities),
                PhoneLimits(host.phoneCapabilities),
                host.runtimes,
                audit,
                trust,
                host.nativeLoader,
                host.selector,
                grants::currentKernelGrant,
                mediate = host::mediate,
                authorizeInvocation = host::authorizeKernelInvocation,
            )
        )
        return RemoteRuntime(
            context = context,
            scope = customScope,
            pluginHost = host,
            grants = grants,
            confirmLocally = { _, _, _ -> false },
            accountFactory = { customAccount },
            localDocumentKeyProvider = customKeyProvider,
            recoveryPolicy = policy,
            delayFn = delayFn,
            reconnectRandom = reconnectRandom,
            coldStartOnInit = coldStartOnInit,
        )
    }

    protected suspend fun seedSavedWorkspaceWithCachedTimeline(
        workspaceId: String = "one",
        sessionId: String = "s1",
        cachedText: String = "冷启动本地缓存回复",
    ) {
        val seedAccount = FakeAccountConnection().apply {
            initialHistoryText = cachedText
        }
        val seedRoot = SupervisorJob()
        val seedScope = CoroutineScope(seedRoot + Dispatchers.Unconfined)
        val seedRuntime = buildRuntime(customScope = seedScope, customAccount = seedAccount)
        try {
            seedRuntime.restoreSessionIfAvailable().join()
            val targetAgent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))
            seedRuntime.selectAgent(targetAgent).join()
            val targetWs = seedRuntime.workspaceContext.value.workspaces.first { it.endpoint.key.workspaceId == workspaceId }
            seedRuntime.selectWorkspace(targetWs, initialThreadId = RemoteLocalIds.encode(sessionId)).join()
            eventually {
                val st = seedRuntime.controller.value?.state?.value ?: return@eventually false
                val timeline = (st.timeline as? Loadable.Ready)?.value.orEmpty()
                st.activeThreadId == RemoteLocalIds.encode(sessionId) &&
                    (st.threads as? Loadable.Ready)?.value?.isNotEmpty() == true &&
                    timeline.any { msg -> msg.text == cachedText }
            }
        } finally {
            seedRuntime.closeRuntimeWithoutClearingCacheForTest()
            seedRoot.cancelAndJoin()
        }
    }

    protected suspend fun eventually(check: () -> Boolean) = withTimeout(5_000) {
        while (!check()) delay(10)
    }

    protected fun delayedRecoveryPolicy(grace: Long = 80L, attempts: Int = 0) = ConnectionRecoveryPolicy(
        offlineGracePeriodMillis = grace, graceRetryAttempts = attempts, graceRetryDelayMillis = 10L,
        backgroundReconnectInitialDelayMillis = 60_000L, backgroundReconnectMaxDelayMillis = 60_000L,
    )

    protected fun withConnectedRuntime(run: suspend (RemoteRuntime, FakeAccountConnection) -> Unit) = runBlocking {
        seedSavedWorkspaceWithCachedTimeline()
        val coldAccount = FakeAccountConnection()
        val coldRoot = SupervisorJob()
        val coldRuntime = buildRuntime(
            policy = delayedRecoveryPolicy(),
            customScope = CoroutineScope(coldRoot + Dispatchers.Unconfined),
            customAccount = coldAccount,
        )
        try {
            eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED }
            run(coldRuntime, coldAccount)
        } finally {
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    protected inner class FakeAccountConnection : RemoteAccountConnection {
        override val account = MutableStateFlow<RemoteActiveAccount?>(null)
        override val state = MutableStateFlow(RemoteAccountConnectionState.READY)
        override val hostState = MutableStateFlow(RemoteHostConnectionState.ONLINE)
        override val hosts = MutableStateFlow<List<RemoteHostDevice>>(emptyList())
        override val clientControlGeneration = MutableStateFlow(0L)
        private val closureFlow = MutableSharedFlow<RemoteDataConnectionClosure>(extraBufferCapacity = 8, replay = 1)
        override val dataConnectionClosures: Flow<RemoteDataConnectionClosure> = closureFlow
        override val clientFailureSnapshot = MutableStateFlow<RemoteClientFailure?>(null)
        val forceClientControlReconnectCalls = java.util.concurrent.atomic.AtomicInteger(0)
        var listCalls = 0
        var registration: RemoteLoginResult? = null
        var restorableAccount: RemoteActiveAccount? = RemoteActiveAccount(origin, accountId, 1)
        val channels = CopyOnWriteArrayList<FakeRpcChannel>()
        var connectCalls = 0
        var connectFailuresBeforeSuccess = 0
        var nextConnectError: Exception? = null
        var connectTimeoutMillis: Long? = null
        var hostOneOffline = false
        var connectGate: CompletableDeferred<Unit>? = null
        var restoreCalls = 0
        var restoreGate: CompletableDeferred<Unit>? = null
        var restoreResult: RemoteActiveAccount? = null
        var initialHistoryText: String = "冷启动本地缓存回复"
        var incrementalReplyText: String? = null
        var availableHosts = listOf(
            RemoteHostDevice("host-1", "主力电脑", "linux", "membership", true),
            RemoteHostDevice("host-2", "工作站", "linux", "membership", true),
        )
        val extraWorkspaceTwoSessions = CopyOnWriteArrayList<Map<String, Any>>()
        @Volatile var harnessWorkspacesOverride: List<Map<String, Any>>? = null
        @Volatile var workspaceFollowHook: (suspend () -> Unit)? = null
        @Volatile var modelsError: Exception? = null
        val createdSessionsCount = java.util.concurrent.atomic.AtomicInteger(0)
        val createdSessions = CopyOnWriteArrayList<Map<String, Any>>()
        val codexThreadPages = linkedMapOf<String?, Pair<List<Map<String, Any>>, String?>>()
        private val peers = mutableMapOf<String, AuthenticatedRemotePeer>()

        override fun peekRestorableAccount(): RemoteActiveAccount? = account.value ?: restorableAccount

        private fun finishLogin(): RemoteLoginResult = requireNotNull(registration).also { result ->
            account.value = if (listOf(result.client, result.host).any { it.state == RemoteRoleRegistrationState.REGISTERED })
                RemoteActiveAccount(origin, accountId, 2) else null
        }
        override suspend fun login(origin: String, email: String, password: String) = finishLogin()
        override suspend fun loginAccountToken(origin: String, token: String, loginAttemptId: String) = finishLogin()

        override suspend fun restore(): RemoteActiveAccount? {
            restoreCalls++
            val restored = restoreResult ?: restorableAccount
            if (restored != null) {
                account.value = restored
                state.value = RemoteAccountConnectionState.CONNECTED
                hostState.value = RemoteHostConnectionState.ONLINE
            }
            restoreGate?.await()
            return restored
        }

        override suspend fun listHosts(): List<RemoteHostDevice> { listCalls++; return availableHosts }

        fun publishHosts(next: List<RemoteHostDevice>) {
            availableHosts = next
            hosts.value = next
        }

        fun publishClientControlConnected() {
            clientControlGeneration.value += 1
        }

        fun failClient(code: String, clearAccount: Boolean = false) {
            val failedAccount = requireNotNull(account.value)
            if (clearAccount) {
                account.value = null
                restorableAccount = null
            }
            clientFailureSnapshot.value = RemoteClientFailure(failedAccount, code)
        }

        fun closeDataConnection(scope: RemoteRpcConnectionScope, code: String = "TRANSPORT_CLOSED") {
            closureFlow.tryEmit(RemoteDataConnectionClosure(scope, code))
        }

        override fun refreshControlConnection() = Unit

        override fun forceClientControlReconnect() {
            forceClientControlReconnectCalls.incrementAndGet()
        }

        override suspend fun connect(hostDeviceId: String): RemoteRpcChannel {
            connectCalls++
            connectGate?.await()
            connectTimeoutMillis?.let { timeoutMs ->
                withTimeout(timeoutMs) { delay(timeoutMs + 200L) }
            }
            if (hostDeviceId == "host-1" && hostOneOffline) {
                throw RemoteRpcException("HOST_UNREACHABLE")
            }
            if (connectFailuresBeforeSuccess > 0) {
                connectFailuresBeforeSuccess--
                throw RemoteRpcException("NETWORK_UNREACHABLE")
            }
            nextConnectError?.let { throw it }
            return FakeRpcChannel(channels.size + 1, hostDeviceId, this).also { ch ->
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
            restorableAccount = null
        }

        fun releasePeer(connectionId: String) {
            peers.remove(connectionId)
        }
    }

    protected inner class FakeRpcChannel(
        generation: Int,
        hostDeviceId: String,
        private val owner: FakeAccountConnection,
    ) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope(
            origin,
            accountId,
            hostDeviceId,
            "client",
            "connection-$generation",
            generation.toLong(),
        )
        override val capabilities = setOf("harness.remote.v3", "codex.appserver.v1")
        override val workspaceTypes = listOf(
            Json.of(
                mapOf(
                    "id" to "codex",
                    "name" to "Codex",
                    "capability" to "codex.appserver.v1",
                    "available" to true,
                )
            ) as JsonValue.JObject
        )
        override val events = MutableSharedFlow<RemoteRpcEvent>(extraBufferCapacity = 32)
        @Volatile var closed = false
        val invokedMethods = CopyOnWriteArrayList<String>()
        val sessionFollowStreams = java.util.concurrent.ConcurrentHashMap<String, String>()

        suspend fun emitAssistantMessage(sessionId: String, text: String) {
            val streamId = sessionFollowStreams.getValue(sessionId)
            events.emit(RemoteRpcEvent("harness.remote.frame", Json.of(mapOf(
                "streamId" to streamId, "value" to assistantEvent(2, "live-msg-2", text),
            ))))
        }

        private fun assistantEvent(seq: Int, id: String, text: String) = mapOf(
            "type" to "event", "event" to mapOf("seq" to seq, "type" to "assistant/message",
                "data" to mapOf("message" to mapOf("id" to id, "content" to listOf(mapOf("type" to "text", "text" to text))))),
        )

        override suspend fun invoke(
            method: String,
            params: JsonValue.JObject,
            requestId: String,
            timeoutMs: Long,
        ): JsonValue {
            if (closed) throw RemoteRpcException("TRANSPORT_CLOSED", RemoteDeliveryOutcome.NOT_SENT)
            invokedMethods += method
            return when (method) {
                "harness.remote.stream.open" -> openStream(params)
                "harness.remote.call" -> Json.of(mapOf("ok" to true, "value" to harnessCall(params)))
                "codex.app.call" -> codexCall(params)
                else -> Json.of(emptyMap<String, Any>())
            }
        }

        private suspend fun openStream(params: JsonValue.JObject): JsonValue {
            val endpoint = JsonFields.string(params, "endpoint")
            val streamId = JsonFields.string(params, "streamId")
            if (endpoint == "session/follow") {
                val address = listOf("payload", "args", "request", "address").fold<String, JsonValue?>(params) { value, name ->
                    JsonFields.field(JsonFields.obj(value), name)
                }
                sessionFollowStreams[requireNotNull(JsonFields.string(JsonFields.obj(address), "sessionId"))] = requireNotNull(streamId)
            }
            if (endpoint == "workspace/follow") {
                owner.workspaceFollowHook?.invoke()
                val extraIds = owner.extraWorkspaceTwoSessions.map { it["sessionId"] as String }
                val items = owner.harnessWorkspacesOverride ?: listOf(
                    mapOf("workspaceId" to "one", "title" to "工作区一", "path" to "/one", "sessionIds" to listOf("s1")),
                    mapOf("workspaceId" to "two", "title" to "工作区二", "path" to "/two", "sessionIds" to (listOf("s2") + extraIds)),
                )
                events.emit(RemoteRpcEvent("harness.remote.frame", Json.of(mapOf(
                    "streamId" to streamId, "value" to mapOf("type" to "baseline", "value" to mapOf("items" to items)),
                ))))
            }
            return Json.of(emptyMap<String, Any>())
        }

        private fun harnessCall(params: JsonValue.JObject): JsonValue = when (JsonFields.string(params, "endpoint")) {
            "session/list" -> Json.of(
                mapOf(
                    "items" to (listOf(
                        mapOf("sessionId" to "s1", "title" to "一号会话", "updatedAt" to 100),
                        mapOf("sessionId" to "s2", "title" to "二号会话", "updatedAt" to 200),
                    ) + owner.extraWorkspaceTwoSessions + owner.createdSessions)
                )
            )
            "session/create" -> {
                val newId = "s-created-${owner.createdSessionsCount.incrementAndGet()}"
                owner.createdSessions += mapOf("sessionId" to newId, "title" to "新建会话", "updatedAt" to 400)
                Json.of(mapOf("sessionId" to newId))
            }
            "session/page" -> {
                val records = buildList {
                    add(assistantEvent(1, "seed-msg-1", owner.initialHistoryText))
                    owner.incrementalReplyText?.let { add(assistantEvent(2, "inc-msg-2", it)) }
                }
                Json.of(mapOf("cursor" to records.size, "records" to records, "hasMore" to false))
            }
            "session/modelCatalog" -> {
                owner.modelsError?.let { throw it }
                Json.of(mapOf("default" to mapOf("provider" to "provider", "model" to "model"), "routableProviders" to emptyList<Any>(), "groups" to emptyList<Any>(), "failures" to emptyList<Any>()))
            }
            "session/projections" -> Json.of(mapOf("kind" to "sequenced", "asOfSeq" to 0, "values" to emptyMap<String, Any>()))
            "commands/list" -> Json.of(mapOf("items" to emptyList<Any>()))
            else -> Json.of(emptyMap<String, Any>())
        }

        private fun codexCall(params: JsonValue.JObject): JsonValue = when (JsonFields.string(params, "method")) {
            "project/list" -> Json.of(
                mapOf(
                    "data" to listOf(
                        mapOf("id" to "cx-one", "name" to "Codex一", "roots" to listOf(mapOf("path" to "/cx-one"))),
                        mapOf("id" to "cx-two", "name" to "Codex二", "roots" to listOf(mapOf("path" to "/cx-two"))),
                    )
                )
            )
            "thread/list" -> threadList(params)
            "dsh/sessionHistory" -> Json.of(mapOf("cursor" to 0, "records" to emptyList<Any>(), "hasMore" to false))
            "model/list" -> Json.of(mapOf("data" to emptyList<Any>()))
            "thread/read" -> Json.of(mapOf("thread" to mapOf("id" to "cx-thread-1")))
            else -> Json.of(emptyMap<String, Any>())
        }

        private fun threadList(params: JsonValue.JObject): JsonValue {
            return if (owner.codexThreadPages.isNotEmpty()) {
                val nested = JsonFields.obj(JsonFields.field(params, "params"))
                val cursor = nested?.let { JsonFields.string(it, "cursor") }
                val (items, nextCursor) = owner.codexThreadPages[cursor] ?: (emptyList<Map<String, Any>>() to null)
                Json.of(
                    buildMap {
                        put("data", items)
                        if (nextCursor != null) put("nextCursor", nextCursor)
                    }
                )
            } else {
                Json.of(
                    mapOf(
                        "data" to listOf(
                            mapOf("id" to "cx-thread-1", "name" to "Codex会话", "cwd" to "/cx-one", "createdAt" to 1, "updatedAt" to 10)
                        )
                    )
                )
            }
        }

        override suspend fun close() {
            closed = true
            owner.releasePeer(scope.connectionId)
        }
    }
}
