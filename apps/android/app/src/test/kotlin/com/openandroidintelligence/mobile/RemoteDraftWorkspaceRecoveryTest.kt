package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.components.noticeText
import com.openandroidintelligence.conversation.data.remote.RemoteModelSelection
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.SavedFailedDraftCreation
import com.openandroidintelligence.conversation.state.SavedSubmission
import com.openandroidintelligence.conversation.state.WorkbenchCheckpoint
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ACP_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 宿主可能列出有旧会话、但禁止新建的目录。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteDraftWorkspaceRecoveryTest : RemoteRuntimeRedesignTestSupport() {
    private val sent = CompletableDeferred<Unit>()
    private val registered = CompletableDeferred<Unit>()
    private val path = "/work/retry"
    private val message = "保留我的问题"

    @Config(sdk = [35])
    @Test fun `同页创建被拒后改选只读并重发不沿用旧的读写权限`() = runBlocking {
        val firstCreate = CompletableDeferred<Unit>()
        val presets = listOf("read-only", "workspace-write")
        connection.harnessPermissionProjection = { current ->
            obj("currentValue" to current, "options" to presets.map { obj("value" to it, "name" to it) })
        }
        connection.chatReply = { method, _ ->
            when (method) {
                "session/create" -> if (firstCreate.complete(Unit)) {
                    obj("ok" to false, "error" to obj("code" to "CREATE_REJECTED"))
                } else {
                    obj("sessionId" to "retry")
                }
                "session/prompt" -> obj("accepted" to true).also { sent.complete(Unit) }
                else -> null
            }
        }
        openPrimary()
        val controller = requireNotNull(runtime.controller.value)
        controller.createThread()
        // 等待空白草稿自己的权限目录，已有会话的选项不能证明此时可预选。
        awaitQuick { state ->
            state.conversationId == null && state.snapshot.permission?.options
                ?.filterNot { it.displayOnly }?.map { it.value } == presets
        }
        assertTrue(controller.state.value.isDraftSession)
        runtime.selectPermissionPreset("workspace-write").finish()
        assertEquals("workspace-write", runtime.quickControlState.value.snapshot.permission?.currentPreset)
        controller.editDraft("retry")
        assertTrue("工作台应受理首次发送", controller.enqueueDraft() != null)
        val rejected = withTimeout(TEST_TIMEOUT) { controller.state.first { it.composer == ComposerState.FAILED } }
        assertTrue("宿主应收到创建请求", firstCreate.isCompleted)
        assertEquals("SEND_FAILED:CREATE_REJECTED", rejected.notice)
        assertTrue(rejected.isDraftSession)
        assertFalse(rejected.creatingThread)
        assertEquals("retry", rejected.draft)

        runtime.selectPermissionPreset("read-only").finish()
        controller.editDraft("编辑后重发")
        assertEquals("read-only", runtime.quickControlState.value.snapshot.permission?.currentPreset)
        assertTrue("工作台应受理编辑后的发送", controller.enqueueDraft() != null)
        withTimeout(TEST_TIMEOUT) { sent.await() }
        val calls = connection.channel(PRIMARY).calls
        val writes = calls.filter { it.endpoint in setOf("session/create", "commands/execute", "session/prompt") }
        assertEquals(listOf("session/create", "session/create", "commands/execute", "session/prompt"), writes.map { it.endpoint })
        val permission = writes.single { it.endpoint == "commands/execute" }
        assertEquals("retry", permission.args.text("agentId"))
        assertEquals("/permission read-only", permission.args.text("line"))
    }

    @Test fun `首问在等待预建回执时已将原文和创建号写入加密工作台`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        connection.chatReply = { method, _ ->
            when (method) {
                "session/new" -> {
                    started.complete(Unit)
                    release.await()
                    obj("sessionId" to "prepared")
                }
                "session/prompt" -> obj("accepted" to true).also { sent.complete(Unit) }
                else -> null
            }
        }
        openPrimary("pi", ACP_SESSION)
        val controller = requireNotNull(runtime.controller.value)
        val mirror = requireNotNull(runtime.localWorkspace).mirror
        try {
            withTimeout(TEST_TIMEOUT) { controller.state.first { it.historyHydrated } }
            controller.createThread()
            withTimeout(TEST_TIMEOUT) { started.await() }
            controller.editDraft(message)
            assertNotNull(controller.enqueueDraft())
            // 不放行宿主，直接从加密镜像回读。只有正文而没有创建号时重启仍可能重复创建。
            val saved = withTimeout(TEST_TIMEOUT) {
                flow {
                    while (true) {
                        emit(mirror.load()?.submission)
                        delay(20)
                    }
                }.first { it?.text == message }
            }
            assertFalse(saved?.creationClientId.isNullOrBlank())
            assertFalse(sent.isCompleted)
        } finally {
            release.complete(Unit)
        }
        withTimeout(TEST_TIMEOUT) { sent.await() }
        val calls = connection.channel(PRIMARY).calls
        assertEquals(1, calls.count { it.endpoint == "session/new" })
        assertEquals(1, calls.count { it.endpoint == "session/prompt" })
    }

    @Test fun `只读草稿首发失去创建回执后编辑重试不再次建会话`() = runBlocking {
        openPrimary()
        connection.chatReply = { method, _ ->
            if (method == "session/create") throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN)
            null
        }
        val controller = requireNotNull(runtime.controller.value)
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.historyHydrated } }
        controller.createThread()
        controller.editDraft(message)
        controller.sendDraft()
        withTimeout(TEST_TIMEOUT) { controller.state.first { !it.creatingThread && it.notice?.contains("RPC_TIMEOUT") == true } }
        controller.editDraft("编辑后的问题")
        controller.sendDraft()
        withTimeout(TEST_TIMEOUT) { controller.state.first { !it.creatingThread && it.notice?.contains("OUTCOME_UNKNOWN") == true } }
        val calls = connection.channel(PRIMARY).calls
        assertEquals(1, calls.count { it.endpoint == "session/create" })
        assertFalse(calls.any { it.endpoint == "session/prompt" })
    }

    @Test fun `离线明确新建的草稿只在上线后读取新会话默认且重连不重复预建`() = runBlocking {
        val default = RemoteModelSelection(ModelKey("native", "pi"), "low")
        val mode = obj("id" to "mode", "category" to "mode", "currentValue" to "review",
            "options" to listOf(obj("value" to "review", "name" to "审核"), obj("value" to "edit", "name" to "编辑")))
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        connection.chatReply = { method, args ->
            when (method) {
                "session/new" -> obj("sessionId" to "fresh", "configOptions" to listOf(mode))
                "dsh/sessionModels" -> if (args.text("sessionId") == "fresh") obj(
                    "default" to obj("provider" to "pi", "model" to "native", "reasoningEffort" to "low"),
                    "groups" to listOf(obj("id" to "pi", "models" to listOf(obj("id" to "native",
                        "reasoning" to obj("efforts" to listOf(obj("id" to "low"))))))),
                ) else obj("groups" to emptyList<Any>())
                else -> null
            }
        }
        openPrimary("pi", ACP_SESSION)
        val controller = requireNotNull(runtime.controller.value)
        val old = connection.channel(PRIMARY)
        old.close()
        connection.emitClosure(old)
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        controller.createThread()
        controller.editDraft(message)
        assertFalse(old.calls.any { it.endpoint == "session/new" })
        runtime.reconnectInPlace().finish()
        val first = connection.channel(PRIMARY)
        awaitQuick { it.snapshot.permission?.currentPreset == "review" }
        withTimeout(TEST_TIMEOUT) { runtime.workspaceContext.first { it.models?.selected == default } }
        assertEquals(1, first.calls.count { it.endpoint == "session/new" })
        runtime.reconnectInPlace().finish()
        val restored = connection.channel(PRIMARY)
        assertNotSame(first, restored)
        withTimeout(TEST_TIMEOUT) { runtime.workspaceContext.first { it.models?.selected == default } }
        awaitQuick { it.snapshot.permission?.currentPreset == "review" }
        assertSame(controller, runtime.controller.value)
        assertEquals(message, controller.state.value.draft)
        assertFalse(restored.calls.any { it.endpoint in setOf("session/new", "session/prompt") })
    }

    private fun openAt(cwd: String?) = when (cwd) {
        path -> obj("sessionId" to "retry")
        else -> throw RemoteRpcException("CURSOR_PATH_NOT_ALLOWED")
    }

    private var existing = false
    private fun directories() = when {
        existing -> Json.of(listOf(obj("path" to "/pi"), obj("path" to path)))
        registered.isCompleted -> Json.of(listOf(obj("path" to path)))
        else -> null
    }

    private fun configureDirectoryHost(beforeRegistration: suspend () -> Unit = {}) {
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        connection.chatReply = { method, args ->
            when (method) {
                "dsh/workspaceList" -> directories()
                "dsh/workspaceCreate" -> obj("path" to path).also { beforeRegistration(); registered.complete(Unit) }
                "dsh/sessionList" -> if (args.text("path") == path) obj("items" to emptyList<Any>()) else null
                "session/new" -> openAt(args.text("cwd"))
                "session/prompt" -> obj("accepted" to true).also { sent.complete(Unit) }
                else -> null
            }
        }
    }

    @Test fun `目录被拒时告知换目录并保留草稿等待用户确认`() = runBlocking {
        configureDirectoryHost()
        openPrimary("pi", ACP_SESSION)
        val controller = requireNotNull(runtime.controller.value)
        // 先等原会话的历史加载结束，避免后台刷新与测试切换新草稿交错。
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.historyHydrated } }
        controller.createThread()
        controller.editDraft(message)
        controller.sendDraft()
        val state = withTimeout(TEST_TIMEOUT) { controller.state.first { it.notice?.contains("PATH_NOT_ALLOWED") == true } }
        assertTrue(state.isDraftSession)
        assertEquals(message, state.draft)
        assertFalse(registered.isCompleted || sent.isCompleted)
        val notice = context.noticeText(requireNotNull(state.notice))
        assertFalse(notice, notice.contains("CURSOR_PATH_NOT_ALLOWED"))
        val retry = requireNotNull(runtime.rejectedDraft(controller, state))
        assertNull(withTimeout(TEST_TIMEOUT) { runtime.reopenDraft(retry, path) })
        val restored = requireNotNull(runtime.controller.value)
        assertNotSame(controller, restored)
        assertEquals(path, runtime.workspaceContext.value.activeWorkspace?.workspaceId)
        assertEquals(message, restored.state.value.draft)
        assertTrue(restored.state.value.isDraftSession)
        assertFalse(sent.isCompleted)
        val calls = connection.channel(PRIMARY).calls
        val register = calls.single { it.endpoint == "dsh/workspaceCreate" }
        assertEquals("pi", register.args.text("backend"))
        assertEquals(path, register.args.text("path"))
        restored.sendDraft()
        withTimeout(TEST_TIMEOUT) {
            sent.await()
            restored.state.first { state ->
                (state.timeline as? Loadable.Ready)?.value.orEmpty().any { it.messageStatus == AgentMessageStatus.DELIVERED }
            }
        }
        assertEquals(listOf("/pi", path), calls.filter { it.endpoint == "session/new" }.map { it.args.text("cwd") })
        assertEquals(1, calls.count { it.endpoint == "session/prompt" })
    }

    @Test fun `登记目录过程中改写原草稿后迟到的成功回执不得切走或代发`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        configureDirectoryHost { started.complete(Unit); release.await() }
        openPrimary("pi", ACP_SESSION)
        val controller = requireNotNull(runtime.controller.value)
        // 先等原会话的历史加载结束，避免后台刷新与测试切换新草稿交错。
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.historyHydrated } }
        controller.createThread()
        controller.editDraft(message)
        controller.sendDraft()
        val state = withTimeout(TEST_TIMEOUT) { controller.state.first { it.notice?.contains("PATH_NOT_ALLOWED") == true } }
        val retry = requireNotNull(runtime.rejectedDraft(controller, state))
        val job = async { runtime.reopenDraft(retry, path) }
        withTimeout(TEST_TIMEOUT) { started.await() }
        controller.editDraft("新的内容")
        release.complete(Unit)
        assertNull(withTimeout(TEST_TIMEOUT) { job.await() })
        assertSame(controller, runtime.controller.value)
        assertEquals("新的内容", controller.state.value.draft)
        assertFalse(sent.isCompleted)
    }

    @Test fun `更换目录不能占用尚未恢复的失败原稿`() = verifySavedSubmission { draft ->
        copy(failedDraftCreations = listOf(SavedFailedDraftCreation(draft, errorCode = "CREATE_REJECTED")))
    }

    @Test fun `更换目录不能占用待校验的首发原稿`() = verifySavedSubmission { draft ->
        copy(pendingSubmissions = listOf(draft))
    }

    @Test fun `更换目录不能占用尚未绑定创建号的首发原稿`() = verifySavedSubmission { draft ->
        copy(submission = draft)
    }

    private fun verifySavedSubmission(restore: WorkbenchCheckpoint.(SavedSubmission) -> WorkbenchCheckpoint) = runBlocking {
        existing = true
        configureDirectoryHost()
        openPrimary("pi", ACP_SESSION)
        runtime.hydrateWorkspaces().finish()
        val target = runtime.workspaceContext.value.workspaces.single { it.path == path }
        val destination = runtime.conversationScope(target.endpoint.key)
        val mirror = EncryptedConversationMirror(context, destination, key)
        // 目标目录从未在当前进程打开，只有磁盘上未绑定会话的首发原稿。
        try {
            val saved = WorkbenchCheckpoint(emptyList(), null, "", emptyList(), emptyMap(), "", 0L,
                emptyList(), null, emptySet(), emptySet())
            mirror.saveCheckpoint(saved.restore(SavedSubmission("目标原稿", emptyList(), 1L, null, "cm_target")))
        } finally {
            mirror.closeStore()
        }
        val controller = requireNotNull(runtime.controller.value)
        // 先等原会话的历史加载结束，避免后台刷新与测试切换新草稿交错。
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.historyHydrated } }
        controller.createThread()
        controller.editDraft(message)
        controller.sendDraft()
        val state = withTimeout(TEST_TIMEOUT) { controller.state.first { it.notice?.contains("PATH_NOT_ALLOWED") == true } }
        val retry = requireNotNull(runtime.rejectedDraft(controller, state))
        assertEquals("WORKSPACE_DRAFT_CONFLICT", withTimeout(TEST_TIMEOUT) { runtime.reopenDraft(retry, path) })
        assertSame(controller, runtime.controller.value)
        assertEquals(message, controller.state.value.draft)
        assertFalse(sent.isCompleted)
    }

    @Test fun `更换目录不能占用有手选模型的空白草稿`() = verifyExistingDraft(withText = false)

    @Test fun `更换目录不能覆盖已经保存的目标文字`() = verifyExistingDraft(withText = true)

    private fun verifyExistingDraft(withText: Boolean) = runBlocking {
        existing = true
        configureDirectoryHost()
        openPrimary("pi", ACP_SESSION)
        runtime.hydrateWorkspaces().finish()
        val workspaces = runtime.workspaceContext.value.workspaces
        val source = workspaces.single { it.path == "/pi" }
        val target = workspaces.single { it.path == path }
        runtime.createSessionInWorkspace(target).finish()
        assertEquals(path, runtime.workspaceContext.value.activeWorkspace?.workspaceId)
        if (withText) requireNotNull(runtime.controller.value).editDraft("原有目标草稿")
        else runtime.selectModel(RemoteModelSelection(ModelKey("chosen", "pi"))).finish()
        runtime.createSessionInWorkspace(source).finish()
        val controller = requireNotNull(runtime.controller.value)
        controller.editDraft(message)
        controller.sendDraft()
        val state = withTimeout(TEST_TIMEOUT) { controller.state.first { it.notice?.contains("PATH_NOT_ALLOWED") == true } }
        val retry = requireNotNull(runtime.rejectedDraft(controller, state))
        assertEquals("WORKSPACE_DRAFT_CONFLICT", withTimeout(TEST_TIMEOUT) { runtime.reopenDraft(retry, path) })
        assertEquals("/pi", runtime.workspaceContext.value.activeWorkspace?.workspaceId)
        assertEquals(message, controller.state.value.draft)
        assertNull(runtime.agentConnection.value.errorCode)
        assertFalse(sent.isCompleted)
    }

    @Test fun `冷会话输入斜杠后加载当前会话再读命令且草稿不加载历史会话`() = runBlocking {
        val loaded = CompletableDeferred<Unit>()
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        connection.chatReply = { method, args ->
            when (method) {
                "initialize" -> obj("capabilities" to obj("methods" to listOf("session/load", "dsh/sessionCommands")))
                "session/load" -> obj("sessionId" to args.text("sessionId")).also { loaded.complete(Unit) }
                "dsh/sessionCommands" -> obj("commands" to if (loaded.isCompleted) listOf(obj("name" to "inspect")) else emptyList())
                else -> null
            }
        }
        openPrimary("pi", ACP_SESSION)
        val controller = requireNotNull(runtime.controller.value)
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.historyHydrated && it.catalog is Loadable.Empty } }
        assertFalse(loaded.isCompleted)
        controller.editDraft("/")
        val ready = withTimeout(TEST_TIMEOUT) { controller.state.first { it.catalog is Loadable.Ready } }
        assertEquals(listOf("/inspect"), (ready.catalog as Loadable.Ready).value.commands.map { it.command })
        controller.createThread()
        controller.editDraft("/")
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.isDraftSession && it.catalog is Loadable.Ready } }
        val calls = connection.channel(PRIMARY).calls
        assertEquals(listOf(ACP_SESSION), calls.filter { it.endpoint == "session/load" }.map { it.args.text("sessionId") })
        assertFalse(calls.any { it.endpoint == "session/prompt" })
        assertTrue(calls.count { it.endpoint == "session/new" } <= 1)
    }
}
