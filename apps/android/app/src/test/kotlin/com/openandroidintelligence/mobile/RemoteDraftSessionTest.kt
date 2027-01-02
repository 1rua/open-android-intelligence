package com.openandroidintelligence.mobile
import android.app.Application
import android.content.SharedPreferences
import com.openandroidintelligence.conversation.data.remote.RemoteModelSelection
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ACP_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CODEX_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.child
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
/** 只替换认证通道的宿主应答，走真实工作台、加密镜像与三种载体。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteDraftSessionTest : RemoteRuntimeRedesignTestSupport() {
    private val sent = CompletableDeferred<Unit>()
    private val preset = "workspace-write"
    private val created = "draft-created"

    @Test fun `仅关闭通道也应取消草稿模型请求并淘汰旧身份的待确认设置`() = runBlocking {
        openPrimary()
        runtime.refreshModels().finish()
        runtime.hydrateWorkspaces().finish()
        val two = runtime.workspaceContext.value.workspaces.first { it.endpoint.key.workspaceId == "two" }
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        connection.chatReply = { method, args ->
            if (method == "session/modelCatalog") {
                started.complete(Unit)
                try {
                    gate.await()
                } finally {
                    stopped.complete(Unit)
                }
            }
            reply("harness", method, args)
        }
        try {
            runtime.createSessionInWorkspace(two).finish()
            withTimeout(TEST_TIMEOUT) { started.await() }
            val active = requireNotNull(runtime.assistantIdentity)
            val settings = runtime.pendingDrafts.getValue(active)
            val oldPeer = active.copy(hostFingerprint = "old-host")
            val oldLogin = active.copy(account = active.account.copy(epoch = active.account.epoch + 1))
            runtime.pendingDrafts[oldPeer] = settings
            runtime.pendingDrafts[oldLogin] = settings
            val request = requireNotNull(runtime.draftModelWarm)
            runtime.closeChannelOnly()
            assertTrue(request.isCancelled)
            withTimeout(TEST_TIMEOUT) { stopped.await() }
            assertFalse(runtime.pendingDrafts.containsKey(oldPeer))
            assertFalse(runtime.pendingDrafts.containsKey(oldLogin))
            assertSame(settings, runtime.pendingDrafts[active])
        } finally {
            gate.complete(Unit)
        }
    }
    @Test fun `工作区草稿发布时通知存储失败不得保留已关闭的控制器且可重试`() = runBlocking {
        openPrimary()
        runtime.hydrateWorkspaces().finish()
        val two = runtime.workspaceContext.value.workspaces.first { it.endpoint.key.workspaceId == "two" }
        val notifications = runtime.nativeConversationNotifications
        // 模拟重新绑定通知账户时，上一批未写入的数据遇到存储故障。
        notifications.leave()
        val storage = object : SharedPreferences by runtime.preferences {
            override fun edit(): SharedPreferences.Editor = error("LOCAL_SAVE_FAILED")
        }
        notifications.metadata["previous"] = NativeConversationNotifications.MetadataBatch(storage).apply {
            changes["completed"] = 1L
        }
        try {
            runtime.createSessionInWorkspace(two).finish()
            assertNotNull(runtime.agentConnection.value.errorCode)
            assertNull(runtime.controller.value)
            assertNull(runtime.ownerConversationScope)
            assertNull(runtime.hotRepository)
        } finally {
            notifications.metadata.remove("previous")
        }
        runtime.createSessionInWorkspace(two).finish()
        val state = requireNotNull(runtime.controller.value).state.value
        assertTrue(state.isOnline && state.isDraftSession)
        assertNull(state.activeThreadId)
    }
    @Test fun `DSH 草稿预选后只在新会话首发前写入模型与权限`() = runBlocking {
        verifyFirstMessage("harness", MAIN_SESSION, "session/create", "session/prompt")
        val calls = connection.channel(PRIMARY).calls
        assertEquals(created, calls.single { it.endpoint == "session/selectModel" }.args.child("request").text("sessionId"))
        assertEquals(created, calls.single { it.endpoint == "commands/execute" }.args.text("agentId"))
        assertEquals("/permission $preset", calls.single { it.endpoint == "commands/execute" }.args.text("line"))
    }
    @Test fun `跨 Agent 新建在宿主确认之前显示空白草稿且不恢复上次历史`() = runBlocking {
        openPrimary("codex", CODEX_SESSION)
        val codex = runtime.workspaceContext.value.workspaces.single()
        val original = requireNotNull(runtime.controller.value)
        withTimeout(TEST_TIMEOUT) { original.state.first { it.historyHydrated } }
        original.flushPendingPersistence()
        runtime.selectAgent(RemoteRuntimeRedesignTestData.agent(PRIMARY, "harness"), initialThreadId = local(MAIN_SESSION)).finish()
        val channel = connection.channel(PRIMARY)
        val from = channel.calls.size
        val confirming = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        connection.chatReply = { method, args ->
            if (method == "project/list") {
                confirming.complete(Unit)
                gate.await()
            }
            reply("codex", method, args)
        }
        val selection = runtime.createSessionInWorkspace(codex)
        try {
            withTimeout(TEST_TIMEOUT) { confirming.await() }
            assertEquals(codex.endpoint.key, runtime.workspaceContext.value.activeWorkspace)
            val draft = requireNotNull(runtime.controller.value)
            assertTrue(draft.state.value.isDraftSession)
            assertNull(draft.state.value.activeThreadId)
            draft.editDraft("new")
            gate.complete(Unit)
            selection.finish()
            assertActive(PRIMARY, "codex")
            assertSame(draft, runtime.controller.value)
            assertEquals("new", draft.state.value.draft)
            assertTrue(draft.state.value.isOnline)
            assertTrue(channel.calls.drop(from).none { it.endpoint in setOf("thread/start", "dsh/sessionHistory") })
        } finally {
            gate.complete(Unit)
        }
    }
    @Test fun `ACP 草稿复用命令和模型选项且无权限目录时首发跳过空历史`() = runBlocking {
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1", "agent.acp.session.tools.v1", "agent.acp.history.page.v1")
        verifyFirstMessage("pi", ACP_SESSION, "session/new", "session/prompt")
        val calls = connection.channel(PRIMARY).calls
        assertEquals(created, calls.single { it.endpoint == "dsh/selectModel" }.args.text("sessionId"))
        assertTrue(calls.none { it.endpoint in setOf("dsh/selectPermission", "session/set_mode") })
        assertFalse(calls.any { it.endpoint == "session/load" && it.args.text("sessionId") == created })
    }
    @Test fun `Codex 草稿手动预选写入首轮且未声明的权限不派发`() = runBlocking {
        verifyFirstMessage("codex", CODEX_SESSION, "thread/start", "turn/start")
        val calls = connection.channel(PRIMARY).calls
        val turn = calls.single { it.endpoint == "turn/start" }
        assertEquals(created, turn.args.text("threadId"))
        assertEquals("chosen", turn.args.text("model"))
        assertEquals("high", turn.args.text("effort"))
        assertTrue(calls.none { it.args.text("permissionPreset") != null })
    }
    @Test fun `跨工作区新建先显示目标空白页再确认宿主且保留确认期间的输入`() = runBlocking {
        connection.chatReply = { method, args -> reply("harness", method, args) }
        openPrimary()
        runtime.hydrateWorkspaces().finish()
        withTimeout(TEST_TIMEOUT) {
            requireNotNull(runtime.controller.value).state.first { it.historyHydrated && it.timelineDataSource == "remote" }
        }
        val channel = connection.channel(PRIMARY)
        val one = runtime.workspaceContext.value.workspaces.first { it.endpoint.key.workspaceId == "one" }
        val two = runtime.workspaceContext.value.workspaces.first { it.endpoint.key.workspaceId == "two" }
        val from = channel.calls.size
        val gate = CompletableDeferred<Unit>()
        connection.workspaceHook = { gate.await() }
        val switch = runtime.createSessionInWorkspace(two)
        try {
            withTimeout(TEST_TIMEOUT) { runtime.workspaceContext.first { it.activeWorkspace == two.endpoint.key } }
            val controller = requireNotNull(runtime.controller.value)
            assertTrue(controller.state.value.isDraftSession)
            assertNull(controller.state.value.activeThreadId)
            controller.editDraft("local")
            gate.complete(Unit)
            switch.finish()
            assertSame(controller, runtime.controller.value)
            assertEquals("local", controller.state.value.draft)
            assertTrue(controller.state.value.isOnline)
            awaitQuick { it.snapshot.permission?.options?.isNotEmpty() == true }
            assertFalse(channel.calls.drop(from).any { it.endpoint == "session/create" })
            assertTrue(channel.calls.drop(from).none { it.endpoint == "session/page" &&
                it.args.child("request")?.child("address").text("sessionId") in connection.secondWorkspaceSessionIds })
            val returning = channel.calls.size
            // 目标暂未出现在当前目录，旧检查点仍包含之前选中的会话。
            runtime.updateLayerStates(workspaceTransform = { it.copy(workspaces = listOf(two)) })
            runtime.createSessionInWorkspace(one).finish()
            val returned = requireNotNull(runtime.controller.value)
            assertTrue(returned.state.value.isDraftSession)
            assertNull(returned.state.value.activeThreadId)
            assertTrue(runtime.workspaceContext.value.containsWorkspace(one.endpoint.key))
            assertTrue(channel.calls.drop(returning).none { it.endpoint in setOf("session/create", "session/page") })
        } finally {
            gate.complete(Unit)
        }
    }
    @Test fun `首发权限被拒后可在原会话重试且不重复创建或绕过权限`() = runBlocking {
        connection.chatReply = { method, args -> reply("harness", method, args) }
        connection.harnessPresetHook = { throw com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException("MODE_REJECTED") }
        openPrimary()
        val controller = requireNotNull(runtime.controller.value)
        awaitQuick { it.snapshot.permission?.options?.isNotEmpty() == true }
        controller.createThread()
        awaitQuick { it.snapshot.permission?.options?.any { option -> option.value == preset } == true }
        runtime.selectPermissionPreset("danger-full-access").finish()
        controller.editDraft("retry")
        controller.sendDraft()
        withTimeout(TEST_TIMEOUT) {
            controller.state.first { state ->
                (state.timeline as? Loadable.Ready)?.value.orEmpty().any {
                    it.submissionFailureCode == "REMOTE_SUBMISSION_NOT_SENT" || it.failure?.code == "MODE_REJECTED"
                }
            }
        }
        assertFalse(sent.isCompleted)
        connection.harnessPresetHook = {}
        controller.retryPendingSubmissions()
        withTimeout(TEST_TIMEOUT) { sent.await() }
        val calls = connection.channel(PRIMARY).calls
        assertEquals(1, calls.count { it.endpoint == "session/create" })
        assertEquals(2, calls.count { it.endpoint == "commands/execute" })
        assertEquals(1, calls.count { it.endpoint == "session/prompt" })
        assertEquals(local(created), controller.state.value.activeThreadId)
    }
    @Test fun `连续草稿即使首个创建挂起也分别创建和发送`() = runBlocking { verifyTwoDrafts(false) }

    @Test fun `创建时尝试改选权限和模型不能污染下一份草稿`() = runBlocking { verifyTwoDrafts(true) }

    private suspend fun verifyTwoDrafts(changeWhileCreating: Boolean) {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var creations = 0
        val delivered = java.util.concurrent.CopyOnWriteArrayList<String>()
        connection.chatReply = { method, args ->
            when (method) {
                "session/create" -> {
                    val id = "new-" + ++creations
                    if (creations == 1) {
                        started.complete(Unit)
                        gate.await()
                    }
                    obj("sessionId" to id)
                }
                "session/prompt" -> {
                    delivered += requireNotNull(args.child("request").text("sessionId"))
                    obj("accepted" to true)
                }
                else -> reply("harness", method, args)
            }
        }
        openPrimary()
        val controller = requireNotNull(runtime.controller.value)
        awaitQuick { it.snapshot.permission?.options?.isNotEmpty() == true }
        try {
            controller.createThread()
            controller.editDraft("one")
            controller.sendDraft()
            withTimeout(TEST_TIMEOUT) { started.await() }
            if (changeWhileCreating) {
                assertTrue(runtime.quickControlState.value.snapshot.permission?.busy == true)
                assertTrue(runtime.workspaceContext.value.modelBusy)
                runtime.selectPermissionPreset("danger-full-access").finish()
                runtime.selectModel(RemoteModelSelection(ModelKey("chosen", "harness"))).finish()
                gate.complete(Unit)
                withTimeout(TEST_TIMEOUT) { controller.state.first { it.activeThreadId == local("new-1") } }
            }
            controller.createThread()
            controller.editDraft("two")
            controller.sendDraft()
            gate.complete(Unit)
            withTimeout(TEST_TIMEOUT) { controller.state.first { it.activeThreadId == local("new-2") } }
            withTimeout(TEST_TIMEOUT) { while (delivered.size < 2) kotlinx.coroutines.delay(10) }
            assertEquals(setOf("new-1", "new-2"), delivered.toSet())
            assertFalse(connection.channel(PRIMARY).calls.any { it.endpoint in setOf("commands/execute", "session/selectModel") })
        } finally {
            gate.complete(Unit)
        }
    }
    @Test fun `上一草稿创建迟到失败不能恢复高权限到下一草稿`() = runBlocking {
        verifyLateCreationFailure(viaExisting = false)
    }
    @Test fun `离开已提交的草稿切往已有会话后迟到失败不能恢复高权限`() = runBlocking {
        verifyLateCreationFailure(viaExisting = true)
    }

    private suspend fun verifyLateCreationFailure(viaExisting: Boolean) {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        connection.chatReply = { method, args ->
            if (method == "session/create" && started.complete(Unit)) {
                gate.await()
                throw RemoteRpcException("CREATE_REJECTED")
            }
            reply("harness", method, args)
        }
        openPrimary()
        val controller = requireNotNull(runtime.controller.value)
        awaitQuick { it.snapshot.permission?.options?.isNotEmpty() == true }
        try {
            controller.createThread()
            runtime.selectPermissionPreset("danger-full-access").finish()
            assertEquals("danger-full-access", runtime.quickControlState.value.snapshot.permission?.currentPreset)
            controller.editDraft("first")
            controller.sendDraft()
            withTimeout(TEST_TIMEOUT) { started.await() }
            if (viaExisting) controller.openThread(local(MAIN_SESSION)) else {
                controller.createThread()
                controller.editDraft("second")
            }
            gate.complete(Unit)
            withTimeout(TEST_TIMEOUT) { controller.hasActiveWork.first { !it } }
            if (viaExisting) {
                controller.createThread()
                controller.editDraft("second")
            }
            assertEquals("second", controller.state.value.draft)
            controller.sendDraft()
            withTimeout(TEST_TIMEOUT) { sent.await() }
            val calls = connection.channel(PRIMARY).calls
            assertEquals(2, calls.count { it.endpoint == "session/create" })
            assertFalse(calls.any { it.endpoint == "commands/execute" })
            assertEquals(local(created), controller.state.value.activeThreadId)
        } finally {
            gate.complete(Unit)
        }
    }
    @Test fun `权限拒绝后重启并重试仍须先确认原会话权限`() = runBlocking {
        connection.chatReply = { method, args -> reply("harness", method, args) }
        connection.harnessPresetHook = { throw RemoteRpcException("MODE_REJECTED") }
        openPrimary()
        val controller = requireNotNull(runtime.controller.value)
        awaitQuick { it.snapshot.permission?.options?.isNotEmpty() == true }
        controller.createThread()
        awaitQuick { it.snapshot.permission?.options?.any { option -> option.value == preset } == true }
        runtime.selectPermissionPreset(preset).finish()
        controller.editDraft("retry")
        controller.sendDraft()
        awaitUnsent()
        restartRuntime()
        // 应用重启后会话同时出现在宿主的工作区归属基线和会话列表中。
        connection.firstWorkspaceSessionIds = listOf(created, MAIN_SESSION)
        connection.sessionsByRecentUpdate = connection.firstWorkspaceSessionIds
        connection.chatReply = { method, args -> reply("harness", method, args) }
        openPrimary("harness", created)
        retryUnsent()
        val calls = connection.channel(PRIMARY).calls
        assertEquals("/permission $preset", calls.single { it.endpoint == "commands/execute" }.args.text("line"))
        assertEquals(1, calls.count { it.endpoint == "session/prompt" })
        assertFalse(calls.any { it.endpoint == "session/create" })
    }
    @Test fun `Codex 明确未发送后连回原会话可保留预选和后续手动改选`() = runBlocking {
        verifyCodexRetry(reselect = false)
    }
    @Test fun `Codex 未受理首轮前手动改选在重连后生效`() = runBlocking { verifyCodexRetry(reselect = true) }

    private suspend fun verifyCodexRetry(reselect: Boolean) {
        connection.chatReply = { method, args ->
            if (method == "thread/resume") throw RemoteRpcException("TRANSPORT_CLOSED", RemoteDeliveryOutcome.NOT_SENT)
            reply("codex", method, args)
        }
        openPrimary("codex", CODEX_SESSION)
        val controller = requireNotNull(runtime.controller.value)
        runtime.refreshModels().finish()
        controller.createThread()
        runtime.selectModel(RemoteModelSelection(ModelKey("chosen", "codex"), "high")).finish()
        controller.editDraft("retry")
        controller.sendDraft()
        awaitUnsent()
        val expected = if (reselect) "changed" else "chosen"
        if (reselect) runtime.selectModel(RemoteModelSelection(ModelKey(expected, "codex"), "high")).finish()
        connection.chatReply = { method, args -> reply("codex", method, args) }
        runtime.reconnectInPlace().finish()
        retryUnsent()
        val turn = connection.channel(PRIMARY).calls.single { it.endpoint == "turn/start" }
        assertEquals(expected, turn.args.text("model"))
        assertEquals("high", turn.args.text("effort"))
        assertEquals(created, turn.args.text("threadId"))
    }

    private suspend fun awaitUnsent() {
        val controller = requireNotNull(runtime.controller.value)
        withTimeout(TEST_TIMEOUT) {
            controller.state.first { state ->
                (state.timeline as? Loadable.Ready)?.value.orEmpty().any { it.submissionFailureCode == "REMOTE_SUBMISSION_NOT_SENT" }
            }
        }
        assertFalse(sent.isCompleted)
        controller.flushPendingPersistence()
    }
    private suspend fun retryUnsent() {
        val controller = requireNotNull(runtime.controller.value)
        // 等到界面实际可重试，且首发仍明确未送达。首屏可以来自本地镜像。
        withTimeout(TEST_TIMEOUT) {
            controller.state.first {
                it.activeThreadId == local(created) && it.historyHydrated && it.isOnline &&
                    it.hasRecoverableSubmissions && !it.hasUnknownSubmissionOutcome
            }
        }
        controller.retryPendingSubmissions()
        withTimeout(TEST_TIMEOUT) { sent.await() }
    }
    private suspend fun verifyFirstMessage(backend: String, session: String, creation: String, prompt: String) {
        if (backend == "codex") connection.primaryCapabilities += "codex.commands.v1"
        connection.chatReply = { method, args -> reply(backend, method, args) }
        openPrimary(backend, session)
        val controller = requireNotNull(runtime.controller.value)
        runtime.refreshModels().finish()
        runtime.hydrateWorkspaces().finish()
        controller.startThreadRefresh()?.finish() // 等启动时的远端列表同步完成，再统计新建页请求。
        withTimeout(TEST_TIMEOUT) {
            controller.state.first { it.historyHydrated && it.timelineDataSource == "remote" && it.catalog is Loadable.Ready && it.threads is Loadable.Ready }
        }
        val channel = connection.channel(PRIMARY)
        val before = controller.state.value.threads
        val beforeDraft = channel.calls.size
        controller.createThread()
        assertTrue(controller.state.value.isDraftSession)
        assertNull(controller.state.value.activeThreadId)
        assertEquals(before, controller.state.value.threads)
        with(runtime.quickControlState.value.snapshot) {
            assertTrue(tasks.isEmpty())
            assertTrue(jobs.isEmpty())
            assertNull(agentTeam)
        }
        awaitDraftDefaults(backend)
        val controlReads = setOf("dsh/sessionCommands", "dsh/sessionModels", "dsh/sessionModes")
        assertEquals(if (backend == "pi") 1 else 0, channel.calls.drop(beforeDraft).count { it.endpoint == creation })
        val selection = RemoteModelSelection(ModelKey("chosen", backend), "high")
        assertEquals("high", runtime.workspaceContext.value.models?.efforts?.get(selection.key)?.single()?.id)
        runtime.selectModel(selection).finish()
        assertEquals(selection, runtime.workspaceContext.value.models?.selected)
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.catalog is Loadable.Ready } }
        val commands = (controller.state.value.catalog as Loadable.Ready).value.commands.map { it.command }
        assertTrue(commands.containsAll(if (backend == "codex") listOf("\$inspect") else listOf("\$inspect", "/inspect")))
        controller.editDraft("first")
        controller.sendDraft()
        withTimeout(TEST_TIMEOUT) { sent.await() }
        val calls = channel.calls.drop(beforeDraft).map { it.endpoint }
        assertEquals(local(created), controller.state.value.activeThreadId)
        assertEquals(listOf(creation, prompt), calls.filter { it in setOf(creation, prompt) })
        assertTrue(channel.calls.drop(beforeDraft).filter { it.args.text("sessionId") == session }.none { it.endpoint in controlReads })
        val history = channel.calls.drop(beforeDraft).filter { it.endpoint in setOf("dsh/sessionHistory", "session/page") }
        val allowed = listOf(emptyList(), if (backend == "pi") listOf(RpcCall("dsh/sessionHistory",
            obj("sessionId" to session, "backend" to "pi", "workspacePath" to "/pi", "maxMessages" to 1))) else emptyList())
        assertTrue(history.toString(), history in allowed)
        verifyDraftWrites(backend, creation, prompt, calls)
    }
    private fun verifyDraftWrites(backend: String, creation: String, prompt: String, calls: List<String>) {
        val writes = when (backend) {
            "harness" -> listOf("session/selectModel", "commands/execute")
            "pi" -> listOf("dsh/selectModel")
            else -> return
        }
        writes.forEach { assertTrue(calls.indexOf(it) in (calls.indexOf(creation) + 1) until calls.indexOf(prompt)) }
    }
    private suspend fun awaitDraftDefaults(backend: String) {
        val expected = if (backend == "codex") RemoteModelSelection(ModelKey("changed", backend), "high")
            else RemoteModelSelection(ModelKey("base", backend))
        withTimeout(TEST_TIMEOUT) { runtime.workspaceContext.first { it.models?.selected == expected } }
        if (backend == "harness") {
            awaitQuick { it.snapshot.permission?.options?.any { option -> option.value == preset } == true }
            assertNull(runtime.quickControlState.value.snapshot.permission?.currentPreset)
            runtime.selectPermissionPreset(preset).finish()
        }
    }
    private fun reply(backend: String, method: String, args: JsonValue.JObject): JsonValue? = when (method) {
        "session/create", "session/new" -> obj("sessionId" to created)
        "thread/start" -> obj("thread" to obj("id" to created, "cwd" to "/codex", "updatedAt" to 1, "createdAt" to 1))
        "session/prompt", "turn/start" -> obj("accepted" to true, "generationId" to "turn").also { sent.complete(Unit) }
        "commands/list" -> obj("items" to listOf(obj("name" to "inspect")))
        "dsh/skills" -> obj("names" to listOf("inspect"), "truncated" to false)
        "skills/list" -> obj("skills" to listOf(obj("name" to "inspect")))
        "dsh/sessionCommands" -> obj("commands" to listOf(obj("name" to "inspect"), obj("name" to "\$inspect")))
        else -> modelReply(backend, method, args)
    }
    private fun modelReply(backend: String, method: String, args: JsonValue.JObject): JsonValue? = when (method) {
        "dsh/sessionHistory" -> if (backend == "pi") obj("events" to emptyList<Any>(),
            "commands" to listOf(obj("name" to "inspect"), obj("name" to "\$inspect")), "models" to modelReply(backend, "dsh/sessionModels", args)) else null
        "model/list" -> obj("data" to listOf("chosen", "changed").map {
            obj("model" to it, "isDefault" to (it == "changed"), "defaultReasoningEffort" to "high",
                "supportedReasoningEfforts" to listOf(obj("reasoningEffort" to "high")))
        })
        "session/modelCatalog", "dsh/sessionModels" -> obj("default" to obj("provider" to backend, "model" to "base"),
            "groups" to listOf(obj("id" to backend, "models" to listOf(obj("id" to "base"),
                obj("id" to "chosen", "reasoning" to obj("efforts" to listOf(obj("id" to "high"))))))))
        "session/selectModel", "dsh/selectModel" -> {
            val request = args.child("request") ?: args
            obj("selected" to obj("provider" to backend, "model" to request.text("model"), "reasoningEffort" to request.text("reasoningEffort")))
        }
        else -> null
    }
}
