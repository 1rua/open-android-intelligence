package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.ports.ConversationSortMode
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.BackgroundJobStatus
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.conversation.state.Loadable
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
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.plugins.thirdPartyOnlyHost
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 运行真实工作台、协议载体和加密存储，只替换认证后的通道和账号连接。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RemoteRuntimeRedesignTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private var root = SupervisorJob()
    private lateinit var connection: FakeAccount
    private lateinit var runtime: RemoteRuntime
    private val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 27 }, "AES")
        override fun delete() = Unit
    }

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        connection = FakeAccount()
        runtime = buildRuntime()
    }

    @After
    fun teardown(): Unit = runBlocking {
        try {
            if (::runtime.isInitialized) runtime.logout().finish()
        } finally {
            root.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `主通道路由持续同步且临时发现和迟到事件不会污染当前连接`(): Unit = runBlocking {
        openPrimary()
        val observed = CopyOnWriteArrayList<RemoteTransportRoute?>()
        val routeObserver = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            runtime.agentConnection.collect { observed += it.activeTransport }
        }
        try {
            val first = connection.channel(PRIMARY)
            awaitAgent { it.activeTransport == RemoteTransportRoute.LAN }
            first.activeTransport.value = RemoteTransportType.P2P
            awaitAgent { it.activeTransport == RemoteTransportRoute.P2P }
            first.activeTransport.value = RemoteTransportType.TURN
            awaitAgent { it.activeTransport == RemoteTransportRoute.TURN }

            val discoveryEntered = CompletableDeferred<Unit>()
            val completeDiscovery = CompletableDeferred<Unit>()
            connection.workspaceHook = { hostId ->
                if (hostId == TARGET) {
                    discoveryEntered.complete(Unit)
                    completeDiscovery.await()
                }
            }
            val discovery = runtime.discover(connection.host(TARGET))
            try {
                withTimeout(TEST_TIMEOUT) { discoveryEntered.await() }
                assertEquals(RemoteTransportType.RELAY, connection.channel(TARGET).activeTransport.value)
                assertFalse(RemoteTransportRoute.RELAY in observed)
            } finally {
                completeDiscovery.complete(Unit)
            }
            discovery.finish()
            awaitAgent { it.phase == AgentConnectionPhase.CONNECTED && it.activeTransport != null }
            assertFalse("临时发现使用的中继路由不能出现在主连接上", RemoteTransportRoute.RELAY in observed)

            val current = connection.channel(PRIMARY)
            val temporary = connection.channel(TARGET)
            assertTrue(temporary.closed)
            temporary.activeTransport.value = RemoteTransportType.TURN
            connection.emitClosure(temporary)
            current.activeTransport.value = RemoteTransportType.RELAY
            awaitAgent { it.activeTransport == RemoteTransportRoute.RELAY }
            assertEquals(AgentConnectionPhase.CONNECTED, runtime.agentConnection.value.phase)

            connection.emitClosure(current)
            awaitAgent { it.phase == AgentConnectionPhase.OFFLINE && it.activeTransport == null }
            current.activeTransport.value = RemoteTransportType.TURN
            assertNull(runtime.agentConnection.value.activeTransport)
            assertFalse(requireNotNull(runtime.controller.value).state.value.isOnline)
        } finally {
            routeObserver.cancelAndJoin()
        }
    }

    @Test
    fun `切宿主优先匹配当前后端并保留目标宿主其他后端`(): Unit = runBlocking {
        openPrimary()
        runtime.switchHost(TARGET).finish()
        assertActive(TARGET, "harness")
        runtime.switchHost(PRIMARY).finish()
        openPrimary(backend = "codex", session = CODEX_SESSION)

        runtime.switchHost(connection.host(TARGET)).finish()
        assertActive(TARGET, "codex")
        assertEquals(setOf("harness", "codex"), backends(TARGET))
        assertEquals(setOf("harness", "codex"), backends(PRIMARY))
        awaitAgent { it.activeTransport == RemoteTransportRoute.RELAY }
    }

    @Test
    fun `没有同后端时优先恢复目标宿主记忆 无记忆时选第一个可用后端`(): Unit = runBlocking {
        openPrimary()
        runtime.switchHost(PI_HOST).finish()
        assertActive(PI_HOST, "pi")
        runtime.switchHost(TARGET).finish()
        assertActive(TARGET, "harness")
        runtime.selectAgent(agent(TARGET, "codex"), initialThreadId = local(CODEX_SESSION)).finish()
        assertActive(TARGET, "codex")
        runtime.switchHost(PI_HOST).finish()
        assertActive(PI_HOST, "pi")

        restartRuntime()
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED && it.activeAgent == agent(PI_HOST, "pi") }
        assertTrue("冷启动恢复后目标宿主必须位于目录中", runtime.agentConnection.value.hosts.any { it.deviceId == TARGET })
        runtime.switchHost(TARGET).finish()
        assertActive(TARGET, "codex")
    }

    @Test
    fun `目标宿主无法连接或没有后端时原工作台与连接继续可用`(): Unit = runBlocking {
        openPrimary()
        awaitAgent { it.activeTransport == RemoteTransportRoute.LAN }
        val oldController = requireNotNull(runtime.controller.value)
        val oldChannel = connection.channel(PRIMARY)
        val oldAccount = runtime.agentConnection.value.account
        val oldWorkspace = runtime.workspaceContext.value.activeWorkspace
        oldController.editDraft("当前会话的未发送草稿")

        val connectionEntered = CompletableDeferred<Unit>()
        val rejectConnection = CompletableDeferred<Unit>()
        connection.connectHook = { hostId ->
            if (hostId == TARGET) {
                connectionEntered.complete(Unit)
                rejectConnection.await()
                throw RemoteRpcException("HOST_UNREACHABLE")
            }
        }
        val switch = runtime.switchHost(TARGET)
        try {
            withTimeout(TEST_TIMEOUT) { connectionEntered.await() }
            assertEquals(TARGET, runtime.agentConnection.value.switchingHostId)
            assertTrue(runtime.agentConnection.value.busy)
            assertNull(runtime.agentConnection.value.errorCode)
            assertSame(oldController, runtime.controller.value)
        } finally {
            rejectConnection.complete(Unit)
        }
        switch.finish()
        assertEquals("HOST_UNREACHABLE", runtime.agentConnection.value.errorCode)
        runtime.switchHost(connection.host(EMPTY_HOST)).finish()
        assertEquals("REMOTE_BACKEND_UNAVAILABLE", runtime.agentConnection.value.errorCode)

        assertActive(PRIMARY, "harness")
        assertSame(oldController, runtime.controller.value)
        assertEquals(oldWorkspace, runtime.workspaceContext.value.activeWorkspace)
        assertEquals(oldAccount, runtime.agentConnection.value.account)
        assertEquals(local(MAIN_SESSION), oldController.state.value.activeThreadId)
        assertEquals("当前会话的未发送草稿", oldController.state.value.draft)
        assertTrue(oldController.state.value.isOnline)
        assertFalse(oldChannel.closed)
        assertEquals(RemoteTransportRoute.LAN, runtime.agentConnection.value.activeTransport)
        oldChannel.activeTransport.value = RemoteTransportType.P2P
        awaitAgent { it.activeTransport == RemoteTransportRoute.P2P }
        assertTrue(runtime.switchHost("missing-host").isCompleted)
    }

    @Test
    fun `冷启动补齐握手新增后端且同宿主切 Agent 保留完整目录`(): Unit = runBlocking {
        connection.primaryCapabilities = setOf(HARNESS)
        openPrimary()
        assertEquals(setOf("harness"), backends(PRIMARY))
        runtime.discover(connection.host(TARGET)).finish()
        assertEquals(setOf("harness", "codex"), backends(TARGET))

        restartRuntime()
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED && it.activeAgent == agent(PRIMARY, "harness") }
        assertEquals(setOf("harness", "codex"), backends(PRIMARY))
        assertEquals(setOf("harness", "codex"), backends(TARGET))
        val mainChannel = connection.channel(PRIMARY)
        runtime.selectAgent(agent(PRIMARY, "codex"), initialThreadId = local(CODEX_SESSION)).finish()
        assertActive(PRIMARY, "codex")
        assertSame(mainChannel, connection.channel(PRIMARY))
        assertEquals(setOf("harness", "codex"), backends(PRIMARY))
        assertEquals(setOf("harness", "codex"), backends(TARGET))
    }

    @Test
    fun `重排其他工作区保留未拖拽会话且离线首帧使用最新顺序`(): Unit = runBlocking {
        openPrimary()
        val first = workspace("one")
        val second = workspace("two")
        runtime.selectWorkspace(second, initialThreadId = local("s2")).finish()
        val secondController = requireNotNull(runtime.controller.value)
        val secondScope = secondController.localConversationScope
        withTimeout(TEST_TIMEOUT) {
            secondController.state.first { state -> (state.threads as? Loadable.Ready)?.value?.size == 3 }
        }
        val initialOrder = listOf("s4", "s3", "s2").map(::local)
        runtime.reorderWorkspaceThreads(second, initialOrder).finish()
        val baseline = runtime.readLocalOrganization(secondScope)
        assertEquals(initialOrder, baseline.customOrder)
        assertEquals(baseline, runtime.workspaceContext.value.organizationsByWorkspace[second.endpoint.key])

        runtime.selectWorkspace(first, initialThreadId = local(MAIN_SESSION)).finish()
        val firstController = requireNotNull(runtime.controller.value)
        val firstOrganization = runtime.readLocalOrganization(firstController.localConversationScope)
        val mirror = EncryptedConversationMirror(context, secondScope, key)
        try {
            assertEquals(baseline, requireNotNull(mirror.load()).organization)
            runtime.reorderWorkspaceThreads(runtime.endpointId(second.endpoint.key), listOf(local("s3"), local("s3"))).finish()
            val moved = runtime.readLocalOrganization(secondScope)
            assertEquals(baseline.revision + 1, moved.revision)
            assertEquals(ConversationSortMode.CUSTOM, moved.sortMode)
            assertEquals(listOf("s3", "s4", "s2").map(::local), moved.customOrder)
            assertEquals(moved, runtime.workspaceContext.value.organizationsByWorkspace[second.endpoint.key])
            assertEquals(moved, requireNotNull(mirror.load()).organization)
            assertSame(firstController, runtime.controller.value)
            assertEquals(firstOrganization, runtime.readLocalOrganization(firstController.localConversationScope))

            connection.connectHook = { throw RemoteRpcException("NETWORK_UNREACHABLE") }
            runtime.onNetworkLost()
            awaitAgent { it.phase == AgentConnectionPhase.OFFLINE && it.activeTransport == null }
            val firstOfflineOrganization = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                val offline = withTimeout(TEST_TIMEOUT) { runtime.controller.first { it?.localConversationScope == secondScope } }
                requireNotNull(offline).state.value.organization
            }
            runtime.selectWorkspace(second).finish()
            assertEquals(moved, firstOfflineOrganization.await())
            assertEquals(second.endpoint.key, runtime.workspaceContext.value.activeWorkspace)
            assertFalse(requireNotNull(runtime.controller.value).state.value.isOnline)
        } finally {
            mirror.closeStore()
        }
    }

    @Test
    fun `会话快照和控制流同步任务及权限且草稿状态独立`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val controller = requireNotNull(runtime.controller.value)
        val initial = awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "初始待办" }
        assertEquals(local(MAIN_SESSION), initial.conversationId)
        assertEquals("workspace-write", initial.snapshot.permission?.currentPreset)
        controller.editDraft("仍在输入的草稿")
        assertEquals(initial, runtime.quickControlState.value)

        val control = channel.awaitStream("session/control")
        channel.emitFrame(control, obj("type" to "baseline", "value" to obj("projections" to obj(
            MAIN_SESSION to obj("values" to obj("todos" to todos("实时基线"))),
        ))))
        awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "实时基线" }

        channel.emitFrame(control, obj("type" to "projection", "sessionId" to MAIN_SESSION, "changes" to listOf(
            obj("key" to "todos", "val" to todos("开始检查", "in_progress")),
            obj("key" to "permissions", "val" to permissions("danger-full-access")),
        )))
        val updated = awaitQuick {
            it.snapshot.tasks.singleOrNull()?.content == "开始检查" && it.snapshot.permission?.currentPreset == "danger-full-access"
        }
        assertEquals(SessionTaskStatus.IN_PROGRESS, updated.snapshot.tasks.single().status)
        assertEquals("仍在输入的草稿", controller.state.value.draft)

        runtime.selectPermissionPreset("workspace-write").finish()
        assertEquals("workspace-write", runtime.quickControlState.value.snapshot.permission?.currentPreset)
        assertEquals(obj("agentId" to MAIN_SESSION, "line" to "/permission workspace-write", "submittedAttachments" to emptyList<Any>()),
            channel.calls.single { it.endpoint == "commands/execute" }.args)
    }

    @Test
    fun `后台任务日志累加并保留截断标记 停止和终止使用当前会话`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val jobs = channel.awaitStream("job/list")
        assertEquals(obj("sessionId" to MAIN_SESSION), jobs.args.child("request"))
        channel.emitFrame(jobs, jobRows(job(JOB_ID, MAIN_SESSION), job("foreign", NEXT_SESSION)))
        awaitQuick { it.snapshot.jobs.map { job -> job.id } == listOf(JOB_ID) }

        runtime.followBackgroundJob(JOB_ID)
        val log = channel.awaitStream("job/follow")
        assertEquals(obj("sessionId" to MAIN_SESSION, "jobId" to JOB_ID), log.args.child("request"))
        assertTrue(requireNotNull(runtime.quickControlState.value.activeJobLog).loading)
        channel.emitFrame(log, obj("type" to "opened", "from" to 4))
        val opened = requireNotNull(awaitQuick { it.activeJobLog?.nextOffset == 4L }.activeJobLog)
        assertTrue(opened.truncatedBefore)
        assertFalse(opened.loading)

        channel.emitFrame(log, jobOutput("第一行\n", 11, lossy = true))
        channel.emitFrame(log, jobOutput("第二行\n", 19))
        val output = requireNotNull(awaitQuick { it.activeJobLog?.nextOffset == 19L }.activeJobLog)
        assertEquals("第一行\n第二行\n", output.content)
        assertTrue(output.truncatedBefore)
        assertTrue(output.lossy)

        runtime.stopFollowingBackgroundJob()
        channel.awaitClosed(log)
        assertNull(runtime.quickControlState.value.activeJobLog)

        runtime.followBackgroundJob(JOB_ID)
        val reopened = channel.awaitStream("job/follow")
        channel.failStream(reopened, "JOB_OUTPUT_UNAVAILABLE")
        val failed = requireNotNull(awaitQuick { it.activeJobLog?.error == "JOB_OUTPUT_UNAVAILABLE" }.activeJobLog)
        assertFalse(failed.loading)
        runtime.stopFollowingBackgroundJob()
        runtime.killBackgroundJob(JOB_ID).finish()
        assertEquals(obj("request" to obj("sessionId" to MAIN_SESSION, "jobId" to JOB_ID)),
            channel.calls.single { it.endpoint == "job/kill" }.args)
        channel.emitFrame(jobs, jobRows(job(JOB_ID, MAIN_SESSION, status = "killed")))
        awaitQuick { it.snapshot.jobs.singleOrNull()?.status == BackgroundJobStatus.KILLED }
        assertNull(runtime.quickControlState.value.activeJobLog)
    }

    @Test
    fun `日志收起时后台任务停止失败仍可见且重试期间只发送一次请求`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val jobs = channel.awaitStream("job/list")
        channel.emitFrame(jobs, jobRows(job(JOB_ID, MAIN_SESSION)))
        awaitQuick { it.snapshot.jobs.singleOrNull()?.id == JOB_ID }
        val entered = CompletableDeferred<Unit>()
        val reject = CompletableDeferred<Unit>()
        connection.jobKillHook = {
            entered.complete(Unit)
            reject.await()
            throw RemoteRpcException("JOB_KILL_DENIED")
        }
        val first = runtime.killBackgroundJob(JOB_ID)
        try {
            withTimeout(TEST_TIMEOUT) { entered.await() }
            assertEquals(setOf(JOB_ID), runtime.quickControlState.value.killingJobIds)
            assertNull(runtime.quickControlState.value.activeJobLog)
            assertNull(runtime.quickControlState.value.jobError)
            runtime.killBackgroundJob(JOB_ID).finish()
            assertEquals(1, channel.calls.count { it.endpoint == "job/kill" })
        } finally {
            reject.complete(Unit)
        }
        first.finish()
        val failed = runtime.quickControlState.value
        assertNull(failed.activeJobLog)
        assertEquals("JOB_KILL_DENIED", failed.jobError)
        assertEquals(mapOf(JOB_ID to "JOB_KILL_DENIED"), failed.jobErrorsById)
        assertTrue(failed.killingJobIds.isEmpty())

        runtime.clearJobError()
        assertNull(runtime.quickControlState.value.jobError)
        assertTrue(runtime.quickControlState.value.jobErrorsById.isEmpty())
        runtime.killBackgroundJob(JOB_ID).finish()
        assertEquals("JOB_KILL_DENIED", runtime.quickControlState.value.jobErrorsById[JOB_ID])
        connection.jobKillHook = {}
        runtime.killBackgroundJob(JOB_ID).finish()
        assertNull(runtime.quickControlState.value.jobError)
        assertTrue(runtime.quickControlState.value.jobErrorsById.isEmpty())
        assertTrue(runtime.quickControlState.value.killingJobIds.isEmpty())
    }

    @Test
    fun `任务停止错误独立清除并随任务列表与会话更新回收`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val jobs = channel.awaitStream("job/list")
        val other = "job-2"
        channel.emitFrame(jobs, jobRows(job(JOB_ID, MAIN_SESSION), job(other, MAIN_SESSION)))
        awaitQuick { it.snapshot.jobs.size == 2 }
        connection.jobKillHook = { throw RemoteRpcException(if (it == JOB_ID) "JOB_KILL_DENIED" else "JOB_BUSY") }
        runtime.killBackgroundJob(JOB_ID).finish()
        runtime.killBackgroundJob(other).finish()
        runtime.clearJobError(other)
        assertEquals(mapOf(JOB_ID to "JOB_KILL_DENIED"), runtime.quickControlState.value.jobErrorsById)
        assertEquals("JOB_KILL_DENIED", runtime.quickControlState.value.jobError)

        runtime.killBackgroundJob(other).finish()
        channel.emitFrame(jobs, jobRows(job(JOB_ID, MAIN_SESSION), job(other, MAIN_SESSION, status = "killed")))
        val latest = awaitQuick { it.snapshot.jobs.lastOrNull()?.status == BackgroundJobStatus.KILLED }
        assertEquals(mapOf(JOB_ID to "JOB_KILL_DENIED"), latest.jobErrorsById)
        assertEquals("JOB_KILL_DENIED", latest.jobError)
        channel.emitFrame(jobs, jobRows())
        val empty = awaitQuick { it.snapshot.jobs.isEmpty() }
        assertNull(empty.jobError)
        assertTrue(empty.jobErrorsById.isEmpty())

        runtime.killBackgroundJob(JOB_ID).finish()
        assertEquals("JOB_KILL_DENIED", runtime.quickControlState.value.jobError)
        requireNotNull(runtime.controller.value).openThread(local(NEXT_SESSION))
        val next = awaitQuick { it.conversationId == local(NEXT_SESSION) }
        assertNull(next.jobError)
        assertTrue(next.jobErrorsById.isEmpty())
        assertTrue(next.killingJobIds.isEmpty())
    }

    @Test
    fun `取消停止请求会清理等待标记并允许重新请求`(): Unit = runBlocking {
        openPrimary()
        val entered = CompletableDeferred<Unit>()
        connection.jobKillHook = {
            entered.complete(Unit)
            awaitCancellation()
        }
        val stopping = runtime.killBackgroundJob(JOB_ID)
        withTimeout(TEST_TIMEOUT) { entered.await() }
        assertEquals(setOf(JOB_ID), runtime.quickControlState.value.killingJobIds)
        stopping.cancelAndJoin()
        assertTrue(runtime.quickControlState.value.killingJobIds.isEmpty())
        assertNull(runtime.quickControlState.value.jobError)
        connection.jobKillHook = {}
        runtime.killBackgroundJob(JOB_ID).finish()
        assertEquals(2, connection.channel(PRIMARY).calls.count { it.endpoint == "job/kill" })
    }

    @Test
    fun `团队切换和子会话预览独立于主会话 切线程释放旧订阅`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val controller = requireNotNull(runtime.controller.value)
        val oldControl = channel.awaitStream("session/control")
        val oldJobs = channel.awaitStream("job/list")
        val previousTeam = awaitQuick { it.snapshot.agentTeam?.enabled == false }.snapshot.agentTeam
        assertEquals(true, previousTeam?.canToggle)
        runtime.setAgentTeamsEnabled(true).finish()
        val enabled = awaitQuick { it.snapshot.agentTeam?.enabled == true }.snapshot.agentTeam
        assertEquals(CHILD_SESSION, enabled?.subagents?.single()?.sessionId)
        assertEquals(obj("agentId" to MAIN_SESSION, "enabled" to true),
            channel.calls.single { it.endpoint == "agentTeams/setEnabled" }.args)

        runtime.openSubagentPreview(CHILD_SESSION)
        val follow = channel.awaitStream("session/follow") { it.args.child("request")?.child("address")?.text("kind") == "subagent" }
        val childAddress = obj("kind" to "subagent", "parentSessionId" to MAIN_SESSION, "childSessionId" to CHILD_SESSION, "mode" to "unknown")
        assertEquals(childAddress, follow.args.child("request")?.child("address"))
        assertTrue(channel.calls.any { it.endpoint == "session/page" && it.args.child("request")?.child("address") == childAddress })

        val preview = awaitQuick { !it.subagentPreviewLoading && it.subagentPreviewLines.any { line -> line.contains("子会话历史回复") } }
        assertEquals(CHILD_SESSION, preview.subagentPreviewId)
        assertEquals(CHILD_TITLE, preview.subagentPreviewTitle)
        channel.emitFrame(follow, assistantRecord(2, "子会话实时回复"))
        val appended = awaitQuick { it.subagentPreviewLines.any { line -> line.contains("子会话实时回复") } }
        assertEquals(preview.subagentPreviewLines, appended.subagentPreviewLines.dropLast(1))
        assertEquals(local(MAIN_SESSION), controller.state.value.activeThreadId)
        assertTrue((controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().none { it.text.contains("子会话") })

        runtime.closeSubagentPreview()
        channel.awaitClosed(follow)
        with(runtime.quickControlState.value) {
            assertNull(subagentPreviewId)
            assertNull(subagentPreviewTitle)
            assertTrue(subagentPreviewLines.isEmpty())
            assertFalse(subagentPreviewLoading)
        }

        controller.openThread(local(NEXT_SESSION))
        awaitQuick { it.conversationId == local(NEXT_SESSION) && it.snapshot.tasks.singleOrNull()?.content == "新会话待办" }
        channel.awaitClosed(oldControl)
        channel.awaitClosed(oldJobs)
        channel.emitFrame(oldControl, obj("type" to "projection", "sessionId" to MAIN_SESSION, "key" to "todos", "value" to todos("旧会话迟到待办")))
        channel.emitFrame(oldJobs, jobRows(job(JOB_ID, MAIN_SESSION)))
        channel.emitFrame(follow, assistantRecord(3, "旧会话迟到回复"))
        val newJobs = channel.awaitStream("job/list") { it.args.child("request").text("sessionId") == NEXT_SESSION }
        channel.emitFrame(newJobs, jobRows(job("new-job", NEXT_SESSION)))
        val switched = awaitQuick { it.snapshot.jobs.singleOrNull()?.id == "new-job" }
        assertEquals(local(NEXT_SESSION), switched.conversationId)
        assertEquals("新会话待办", switched.snapshot.tasks.single().content)
        assertNull(switched.subagentPreviewId)
        assertTrue(switched.subagentPreviewLines.isEmpty())
        assertTrue(switched.snapshot.agentTeam?.subagents.orEmpty().isEmpty())

        runtime.onNetworkLost()
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        assertEquals(SessionQuickControlState(), runtime.quickControlState.value)
    }

    @Test
    fun `ACP 历史确认后权限状态自动升级且旧宿主拒绝后永久隐藏`(): Unit = runBlocking {
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        val historyRequested = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        connection.acpHistoryHook = {
            historyRequested.complete(Unit)
            releaseHistory.await()
            "read-only"
        }
        openPrimary(backend = "pi", session = ACP_SESSION)
        val channel = connection.channel(PRIMARY)
        try {
            withTimeout(TEST_TIMEOUT) { historyRequested.await() }
            awaitQuick { it.snapshot.permission?.supported == false }
            runtime.selectPermissionPreset("workspace-write").finish()
            assertTrue(channel.calls.none { it.endpoint == "dsh/selectPermission" })
        } finally {
            releaseHistory.complete(Unit)
        }
        awaitQuick { state -> state.snapshot.permission?.let { it.supported && it.currentPreset == "read-only" } == true }
        runtime.selectPermissionPreset("workspace-write").finish()
        awaitQuick { it.snapshot.permission?.currentPreset == "workspace-write" }
        connection.acpPresetHook = { throw RemoteRpcException("METHOD_NOT_ALLOWED") }
        runtime.selectPermissionPreset("danger-full-access").finish()
        awaitQuick { it.snapshot.permission?.supported == false }
        runtime.selectPermissionPreset("workspace-write").finish()
        assertEquals(2, channel.calls.count { it.endpoint == "dsh/selectPermission" })
    }

    @Test
    fun `Codex 投影更新任务及只读团队且权限切换忙碌时保留已确认值`(): Unit = runBlocking {
        openPrimary(backend = "codex", session = CODEX_SESSION)
        awaitQuick { it.snapshot.permission?.currentPreset == "workspace-write" }
        val channel = connection.channel(PRIMARY)
        val follow = channel.awaitStream("codex.app") { it.args.text("threadId") == CODEX_SESSION }
        channel.emitFrame(follow, codexFrame("thread/settings/updated", "approvalPolicy" to "never"))
        channel.emitFrame(follow, codexFrame("turn/plan/updated", "plan" to listOf(obj("step" to "运行检查", "status" to "inProgress"))))
        val plan = awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "运行检查" }
        assertEquals("workspace-write", plan.snapshot.permission?.currentPreset)
        channel.emitFrame(follow, codexFrame("thread/settings/updated", "approvalPolicy" to "never",
            "sandboxPolicy" to obj("type" to "dangerFullAccess")))
        channel.emitFrame(follow, codexFrame("item/started", "turnId" to "turn-1", "item" to obj(
            "id" to "tool-1", "type" to "collabAgentToolCall", "tool" to "spawnAgent", "status" to "inProgress",
            "receiverThreadIds" to listOf("reviewer"), "agentsStates" to obj("reviewer" to obj("status" to "running")),
        )))
        val projected = awaitQuick {
            it.snapshot.tasks.singleOrNull()?.content == "运行检查" &&
                it.snapshot.permission?.currentPreset == "danger-full-access" && it.snapshot.agentTeam?.readOnlyOnly == true
        }.snapshot
        assertEquals(SessionTaskStatus.IN_PROGRESS, projected.tasks.single().status)
        assertEquals(false, projected.agentTeam?.canToggle)
        assertEquals("reviewer", projected.agentTeam?.members?.single()?.id)

        runtime.selectPermissionPreset("workspace-write").finish()
        awaitQuick { it.snapshot.permission?.currentPreset == "workspace-write" }
        val presetEntered = CompletableDeferred<Unit>()
        val rejectPreset = CompletableDeferred<Unit>()
        connection.codexPresetHook = {
            presetEntered.complete(Unit)
            rejectPreset.await()
            throw RemoteRpcException("CODEX_THREAD_BUSY")
        }
        val request = runtime.selectPermissionPreset("danger-full-access")
        try {
            withTimeout(TEST_TIMEOUT) { presetEntered.await() }
            val pending = runtime.quickControlState.value
            assertEquals("workspace-write", pending.snapshot.permission?.currentPreset)
            assertEquals(true, pending.snapshot.permission?.busy)
            assertNull(pending.permissionError)
        } finally {
            rejectPreset.complete(Unit)
        }
        request.finish()
        val failed = runtime.quickControlState.value
        assertEquals("CODEX_THREAD_BUSY", failed.permissionError)
        assertEquals("CODEX_THREAD_BUSY", failed.snapshot.permission?.error)
        assertEquals(false, failed.snapshot.permission?.busy)
        assertEquals("workspace-write", failed.snapshot.permission?.currentPreset)
        assertEquals(listOf("workspace-write", "danger-full-access"),
            channel.calls.filter { it.endpoint == "thread/resume" }.map { call ->
                assertEquals(CODEX_SESSION, call.args.text("threadId"))
                call.args.text("permissionPreset")
            })
    }

    private fun buildRuntime(coldStart: Boolean = false): RemoteRuntime {
        val audit = AndroidAuditStore(InMemoryAuditSink())
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
        val trust = DeveloperTrustMode()
        val pluginHost = thirdPartyOnlyHost(context, grants, trust, NativePluginLoader(trust), "remote-redesign-tests")
        pluginHost.attach(PluginKernel(
            HostEnvelope(pluginHost.hostCapabilities), PhoneLimits(pluginHost.phoneCapabilities), pluginHost.runtimes,
            audit, trust, pluginHost.nativeLoader, pluginHost.selector, grants::currentKernelGrant,
            mediate = pluginHost::mediate, authorizeInvocation = pluginHost::authorizeKernelInvocation,
        ))
        return RemoteRuntime(
            context = context,
            scope = CoroutineScope(root + Dispatchers.Unconfined),
            pluginHost = pluginHost,
            grants = grants,
            confirmLocally = { _, _, _ -> false },
            accountFactory = { connection },
            localDocumentKeyProvider = key,
            recoveryPolicy = ConnectionRecoveryPolicy(offlineGracePeriodMillis = 0L, graceRetryAttempts = 0),
            delayFn = { millis -> if (millis > 0) awaitCancellation() },
            coldStartOnInit = coldStart,
        )
    }

    private suspend fun restartRuntime() {
        runtime.closeRuntimeWithoutClearingCacheForTest()
        root.cancelAndJoin()
        root = SupervisorJob()
        connection = FakeAccount()
        runtime = buildRuntime(coldStart = true)
    }

    private suspend fun openPrimary(backend: String = "harness", session: String = MAIN_SESSION) {
        runtime.restoreSessionIfAvailable().finish()
        runtime.selectAgent(agent(PRIMARY, backend), initialThreadId = local(session)).finish()
        // 直接选择 Agent 不保证设备目录已加载，按宿主 ID 切换前先完成目录刷新。
        runtime.refreshHosts().finish()
        assertEquals(setOf(PRIMARY, TARGET, PI_HOST, EMPTY_HOST), runtime.agentConnection.value.hosts.map { it.deviceId }.toSet())
        assertActive(PRIMARY, backend)
        val selected = requireNotNull(runtime.controller.value)
        withTimeout(TEST_TIMEOUT) { selected.state.first { it.isOnline && it.activeThreadId == local(session) } }
    }

    private fun assertActive(hostId: String, backend: String) {
        val current = runtime.agentConnection.value
        assertEquals("宿主切换状态 ${current.phase}，错误 ${current.errorCode}",
            agent(hostId, backend), current.activeAgent)
        assertEquals(AgentConnectionPhase.CONNECTED, current.phase)
        assertNull(current.switchingHostId)
        assertFalse(current.busy)
    }

    private fun backends(hostId: String): Set<String> = runtime.agentConnection.value.agents
        .filter { it.key.hostId == hostId }.map { it.key.backendId.value }.toSet()

    private fun workspace(id: String): RemoteWorkspace = runtime.workspaceContext.value.workspaces.single { it.endpoint.key.workspaceId == id }

    private suspend fun awaitAgent(predicate: (AgentConnectionState) -> Boolean): AgentConnectionState =
        withTimeout(TEST_TIMEOUT) { runtime.agentConnection.first { predicate(it) } }

    private suspend fun awaitQuick(predicate: (SessionQuickControlState) -> Boolean): SessionQuickControlState =
        withTimeout(TEST_TIMEOUT) { runtime.quickControlState.first { predicate(it) } }

    private suspend fun Job.finish() = withTimeout(TEST_TIMEOUT) { join() }

    private data class RpcCall(val endpoint: String, val args: JsonValue.JObject)
    private data class OpenStream(val id: String, val prefix: String, val endpoint: String, val args: JsonValue.JObject)

    private class FakeAccount : RemoteAccountConnection {
        private val savedAccount = RemoteActiveAccount(ORIGIN, ACCOUNT, 1)
        override val account = MutableStateFlow<RemoteActiveAccount?>(null)
        override val state = MutableStateFlow(RemoteAccountConnectionState.READY)
        override val hostState = MutableStateFlow(RemoteHostConnectionState.ONLINE)
        private val directory = listOf(PRIMARY, TARGET, PI_HOST, EMPTY_HOST).map { id ->
            RemoteHostDevice(id, id, "linux", "member-$id", online = true)
        }
        override val dataConnectionClosures = MutableSharedFlow<RemoteDataConnectionClosure>(replay = 1)
        private val channels = CopyOnWriteArrayList<FakeChannel>()
        @Volatile var primaryCapabilities = setOf(HARNESS, CODEX)
        @Volatile var connectHook: suspend (String) -> Unit = {}
        @Volatile var workspaceHook: suspend (String) -> Unit = {}
        @Volatile var codexPresetHook: suspend () -> Unit = {}
        @Volatile var jobKillHook: suspend (String) -> Unit = {}
        @Volatile var acpHistoryHook: suspend () -> String? = { null }
        @Volatile var acpPresetHook: suspend () -> Unit = {}

        override fun peekRestorableAccount() = savedAccount
        override suspend fun restore(): RemoteActiveAccount = savedAccount.also {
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

    private class FakeChannel(
        private val owner: FakeAccount,
        hostId: String,
        generation: Long,
        override val capabilities: Set<String>,
        initialTransport: RemoteTransportType,
    ) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope(ORIGIN, ACCOUNT, hostId, "client", "connection-$generation", generation)
        override val activeTransport = MutableStateFlow<RemoteTransportType?>(initialTransport)
        override val events = MutableSharedFlow<RemoteRpcEvent>(extraBufferCapacity = 32)
        @Volatile var closed = false
            private set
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
            val valueField = if (stream.prefix == "harness.remote") "value" else "frame"
            events.emit(RemoteRpcEvent("${stream.prefix}.frame", obj("streamId" to stream.id, valueField to frame)))
        }

        suspend fun failStream(stream: OpenStream, code: String) {
            events.emit(RemoteRpcEvent("${stream.prefix}.stream.closed", obj(
                "streamId" to stream.id, "reason" to "failed", "failure" to obj("code" to code),
            )))
        }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (closed) throw RemoteRpcException("TRANSPORT_CLOSED", RemoteDeliveryOutcome.NOT_SENT)
            return when (method) {
                "harness.remote.stream.open" -> {
                    val stream = OpenStream(requireNotNull(params.text("streamId")), "harness.remote",
                        requireNotNull(params.text("endpoint")), requireNotNull(params.child("payload")?.child("args")))
                    streams.update { it + (stream.id to stream) }
                    if (stream.endpoint == "workspace/follow") {
                        owner.workspaceHook(scope.hostDeviceId)
                        emitFrame(stream, obj("type" to "baseline", "value" to obj("items" to listOf(
                            obj("workspaceId" to "one", "path" to "/one", "sessionIds" to listOf(MAIN_SESSION, NEXT_SESSION, CHILD_SESSION)),
                            obj("workspaceId" to "two", "path" to "/two", "sessionIds" to listOf("s2", "s3", "s4")),
                        ))))
                    }
                    obj()
                }
                "codex.app.stream.open" -> {
                    val stream = OpenStream(requireNotNull(params.text("streamId")), "codex.app", "codex.app", params)
                    streams.update { it + (stream.id to stream) }
                    obj()
                }
                "agent.acp.stream.open" -> obj()
                "harness.remote.stream.close", "codex.app.stream.close", "agent.acp.stream.close" -> {
                    val id = requireNotNull(params.text("streamId"))
                    streams.update { it - id }
                    obj()
                }
                "harness.transport.describe" -> obj()
                "harness.remote.call" -> {
                    val endpoint = requireNotNull(params.text("endpoint"))
                    val args = requireNotNull(params.child("payload")?.child("args"))
                    calls += RpcCall(endpoint, args)
                    obj("ok" to true, "value" to harnessCall(endpoint, args))
                }
                "codex.app.call" -> codexCall(params)
                "agent.acp.call" -> acpCall(params)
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
        }

        private suspend fun harnessCall(endpoint: String, args: JsonValue.JObject): JsonValue = when (endpoint) {
            "session/list" -> obj("items" to listOf(MAIN_SESSION, NEXT_SESSION, "s2", "s3", "s4").mapIndexed { index, id ->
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
                obj("kind" to "sequenced", "asOfSeq" to 0, "values" to obj(
                    "todos" to todos(if (id == NEXT_SESSION) "新会话待办" else "初始待办"),
                    "agentTeam" to obj("id" to "team-$id", "enabled" to (teamEnabled[id] == true)),
                    "permissions" to permissions(currentPresets[id] ?: "workspace-write"),
                ))
            }
            "agentTeams/setEnabled" -> {
                teamEnabled[requireNotNull(args.text("agentId"))] = requireNotNull(JsonFields.bool(args, "enabled"))
                obj()
            }
            "job/kill" -> {
                owner.jobKillHook(requireNotNull(args.child("request").text("jobId")))
                obj()
            }
            "commands/execute" -> {
                currentPresets[requireNotNull(args.text("agentId"))] = requireNotNull(args.text("line")).removePrefix("/permission ")
                obj("result" to obj("kind" to "success"))
            }
            "commands/list" -> obj("items" to emptyList<Any>())
            else -> obj()
        }

        private suspend fun codexCall(envelope: JsonValue.JObject): JsonValue {
            val method = requireNotNull(envelope.text("method"))
            val args = requireNotNull(envelope.child("params"))
            calls += RpcCall(method, args)
            return when (method) {
                "project/list" -> obj("data" to listOf(obj("id" to "codex-workspace", "roots" to listOf(obj("path" to "/codex")))))
                "thread/list" -> obj("data" to listOf(obj("id" to CODEX_SESSION, "name" to "Codex", "cwd" to "/codex", "createdAt" to 1, "updatedAt" to 10)))
                "dsh/sessionHistory" -> obj("cursor" to 0, "records" to emptyList<Any>(), "hasMore" to false)
                "model/list" -> obj("data" to emptyList<Any>())
                "thread/read" -> obj("thread" to obj("id" to CODEX_SESSION))
                "thread/resume" -> {
                    owner.codexPresetHook()
                    obj("permissionPreset" to args.text("permissionPreset"))
                }
                else -> obj()
            }
        }

        private suspend fun acpCall(envelope: JsonValue.JObject): JsonValue {
            val method = requireNotNull(envelope.text("method"))
            val args = requireNotNull(envelope.child("params"))
            calls += RpcCall(method, args)
            return when (method) {
                "dsh/workspaceList" -> Json.of(listOf(obj("path" to "/pi")))
                "dsh/sessionList" -> obj("items" to listOf(obj("conversationId" to ACP_SESSION, "title" to "Pi")))
                "dsh/sessionHistory" -> obj("events" to emptyList<Any>(), "permissionPreset" to owner.acpHistoryHook())
                "dsh/selectPermission" -> {
                    owner.acpPresetHook()
                    obj("preset" to args.text("preset"))
                }
                else -> obj()
            }
        }

        override suspend fun close() { closed = true }
    }

    private companion object {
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
        fun jobOutput(text: String, next: Int, lossy: Boolean = false) = obj(
            "type" to "output", "chunks" to listOf(obj("text" to text)), "next" to next, "lossy" to lossy,
        )
        fun assistantRecord(seq: Int, text: String) = obj("type" to "event", "event" to obj(
            "seq" to seq, "type" to "assistant/message", "data" to obj("message" to obj(
                "id" to "child-reply-$seq", "content" to listOf(obj("type" to "text", "text" to text)),
            )),
        ))
        fun codexFrame(method: String, vararg fields: Pair<String, Any?>) =
            obj("method" to method, "params" to obj("threadId" to CODEX_SESSION, *fields))
    }
}
