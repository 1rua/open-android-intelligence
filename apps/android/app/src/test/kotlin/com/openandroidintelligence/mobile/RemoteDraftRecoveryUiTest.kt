package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.openandroidintelligence.conversation.composer.UnifiedComposerTags
import com.openandroidintelligence.conversation.data.remote.DRAFT_PERMISSION_UNAVAILABLE_CODE
import com.openandroidintelligence.conversation.data.remote.hasFailedDraftPermission
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.workbench.PermissionPresetSheetContent
import com.openandroidintelligence.conversation.workbench.SessionQuickControlBar
import com.openandroidintelligence.conversation.workbench.SessionQuickControlTags
import com.openandroidintelligence.conversation.workbench.WorkbenchScreen
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ACP_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.agent
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.child
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.todos
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 从工作台触发真实首发错误，在界面上确认当前草稿的恢复操作和断线边界。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w320dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RemoteDraftRecoveryUiTest : RemoteRuntimeRedesignTestSupport() {
    @get:Rule val compose = createComposeRule()
    private val path = "/work/retry"
    private val preset = "workspace-write"
    private val created = "draft-created"
    private val message = "待恢复的原稿"
    private val sent = CompletableDeferred<Unit>()
    private val action = UiR.string.conv_draft_permission_recovery_action
    @Test fun `新建页只读选项且首发创建后回显新会话真实权限`() = runBlocking {
        val remoteDefault = "read-only"
        connection.chatReply = { method, args ->
            when {
                method == "session/create" -> obj("sessionId" to created)
                method == "session/projections" && args.child("request").text("sessionId") == created ->
                    obj("values" to obj("permissions" to obj("currentValue" to remoteDefault,
                        "options" to listOf(obj("value" to remoteDefault, "name" to "电脑只读")))))
                method == "session/prompt" -> obj("accepted" to true, "generationId" to "turn").also { sent.complete(Unit) }
                else -> null
            }
        }
        openPrimary()
        val controller = requireNotNull(runtime.controller.value)
        val channel = connection.channel(PRIMARY)
        controller.createThread()
        val draft = awaitQuick { it.snapshot.permission?.options?.isNotEmpty() == true }
        assertNull(draft.snapshot.permission?.currentPreset)
        assertFalse(channel.calls.any { it.endpoint == "session/create" })
        controller.editDraft("首发创建新会话")
        controller.sendDraft()
        withTimeout(TEST_TIMEOUT) { sent.await() }
        awaitQuick { it.snapshot.permission?.currentPreset == remoteDefault }
        assertEquals(1, channel.calls.count { it.endpoint == "session/create" })
        assertEquals(created, channel.calls.single { it.endpoint == "session/prompt" }.args.child("request").text("sessionId"))
        assertEquals(local(created), controller.state.value.activeThreadId)
    }
    private suspend fun openAcp() {
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.opencode.v1")
        openPrimary("opencode", ACP_SESSION)
    }
    private fun preparedAcp() = obj("sessionId" to created, "modes" to obj("currentModeId" to preset,
        "availableModes" to listOf(obj("id" to preset, "name" to "工作区"))))
    @Test fun 草稿权限读取失败只在当前页展示脱敏错误() = runBlocking {
        openAcp()
        connection.chatReply = { method, args ->
            when {
                method == "session/new" -> obj("sessionId" to created)
                method == "dsh/sessionModes" && args.text("sessionId") == created ->
                    throw RemoteRpcException("权限提供者错误 /private/directory")
                else -> null
            }
        }
        val controller = requireNotNull(runtime.controller.value)
        controller.createThread()
        awaitQuick { it.permissionError != null }
        assertNull(runtime.quickControlState.value.snapshot.permission)
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = true) {
                SessionQuickControlBar(
                    rememberQuickControlUiState(runtime.quickControlState.collectAsState().value),
                    rememberQuickControlCallbacks(runtime),
                )
            }
        }
        label(UiR.string.conv_quick_control_permission_read_failed).assertIsDisplayed()
        compose.onNodeWithText("/private/directory", substring = true).assertDoesNotExist()
        controller.openThread(local(ACP_SESSION))
        awaitQuick { it.conversationId == local(ACP_SESSION) && it.snapshot.permission != null }
        label(UiR.string.conv_quick_control_permission_read_failed).assertDoesNotExist()
    }
    @Test fun 重复进入同一份有内容的草稿不重复创建会话() = runBlocking {
        val requested = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        openAcp()
        connection.chatReply = { method, _ ->
            when (method) {
                "session/new" -> {
                    requested.complete(Unit)
                    release.await()
                    preparedAcp()
                }
                "session/prompt" -> obj("accepted" to true, "generationId" to "turn").also { sent.complete(Unit) }
                else -> null
            }
        }
        val controller = requireNotNull(runtime.controller.value)
        try {
            controller.createThread()
            withTimeout(TEST_TIMEOUT) { requested.await() }
            controller.editDraft(message)
            controller.createThread()
            assertEquals(message, controller.state.value.draft)
        } finally {
            release.complete(Unit)
        }
        awaitQuick { it.snapshot.permission?.currentPreset == preset }
        controller.sendDraft()
        withTimeout(TEST_TIMEOUT) { sent.await() }
        val calls = connection.channel(PRIMARY).calls
        assertEquals(1, calls.count { it.endpoint == "session/new" })
        assertEquals(created, calls.single { it.endpoint == "session/prompt" }.args.text("sessionId"))
    }
    @Test fun 提前创建结果未知时编辑原草稿重发不会另建或派发正文() = runBlocking {
        openAcp()
        connection.chatReply = { method, _ ->
            if (method == "session/new") throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN)
            null
        }
        val controller = requireNotNull(runtime.controller.value)
        controller.createThread()
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.notice?.contains("RPC_TIMEOUT") == true } }
        controller.editDraft("编辑后重发")
        controller.sendDraft()
        withTimeout(TEST_TIMEOUT) {
            controller.state.first { !it.creatingThread && it.notice?.contains("OUTCOME_UNKNOWN") == true }
        }
        val calls = connection.channel(PRIMARY).calls
        assertEquals(1, calls.count { it.endpoint == "session/new" })
        assertTrue(calls.none { it.endpoint == "session/prompt" || it.endpoint == "session/set_mode" })
    }

    @Test fun 首发检查点加密落盘后重开应用仍使用已创建的会话() = runBlocking {
        openAcp()
        connection.chatReply = { method, _ -> if (method == "session/new") preparedAcp() else null }
        requireNotNull(runtime.controller.value).createThread()
        awaitQuick { it.snapshot.permission?.currentPreset == preset }
        requireNotNull(runtime.repository?.captureDraftCreationSettings("restart-first")).invoke()
        assertEquals(1, connection.channel(PRIMARY).calls.count { it.endpoint == "session/new" })
        restartRuntime()
        connection.chatReply = { method, _ ->
            when (method) {
                "session/new" -> error("恢复已确认的首发会话不得查询新会话")
                "session/prompt" -> obj("accepted" to true, "generationId" to "turn").also { sent.complete(Unit) }
                else -> null
            }
        }
        openAcp()
        val restored = requireNotNull(runtime.repository)
        val scope = requireNotNull(runtime.ownerConversationScope)
        val recovered = restored.createIsolatedConversation(scope, "restart-first")
        assertEquals(local(created), recovered.id.value)
        restored.submitMessage(recovered.id.value, OutgoingMessage(ClientMessageId("restored-first"), message))
        withTimeout(TEST_TIMEOUT) { sent.await() }
        val prompt = connection.channel(PRIMARY).calls.single { it.endpoint == "session/prompt" }
        assertEquals(created, prompt.args.text("sessionId"))
    }
    private fun label(id: Int) = compose.onNodeWithText(context.getString(id))

    private fun awaitLabel(id: Int) {
        compose.waitUntil(TEST_TIMEOUT) {
            compose.onAllNodesWithText(context.getString(id)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private suspend fun showWorkspaceRecovery(register: suspend () -> Unit = {}): WorkbenchController {
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        connection.chatReply = { method, args ->
            when (method) {
                "dsh/workspaceList" -> Json.of(listOf(obj("path" to "/pi"), obj("path" to path)))
                "dsh/workspaceCreate" -> obj("path" to path).also { register() }
                "dsh/sessionList" -> if (args.text("path") == path) obj("items" to emptyList<Any>()) else null
                "session/new" -> throw RemoteRpcException("CURSOR_PATH_NOT_ALLOWED")
                else -> null
            }
        }
        openPrimary("pi", ACP_SESSION)
        runtime.hydrateWorkspaces().finish()
        val workspaces = runtime.workspaceContext.value.workspaces
        runtime.createSessionInWorkspace(workspaces.single { it.path == path }).finish()
        requireNotNull(runtime.controller.value).editDraft("目标原稿")
        runtime.createSessionInWorkspace(workspaces.single { it.path == "/pi" }).finish()
        val controller = requireNotNull(runtime.controller.value)
        controller.editDraft(message)
        controller.sendDraft()
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.notice?.contains("PATH_NOT_ALLOWED") == true } }
        compose.setContent { OpenAndroidIntelligenceTheme(reduceMotion = true) { DraftWorkspaceRecoveryDialog(runtime, controller) } }
        label(UiR.string.conv_workspace_change).assertIsDisplayed()
        return controller
    }

    @Test @Config(qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
    fun 新建页点击三个真实控件并且首发沿用同一会话() = runBlocking {
        val id = "fresh"
        connection.chatReply = { method, args ->
            when (method) {
                "session/create" -> obj("sessionId" to id)
                "session/modelCatalog" -> obj(
                    "default" to obj("provider" to "host", "model" to "first", "reasoningEffort" to "low"),
                    "groups" to listOf(obj("id" to "host", "models" to listOf(
                        obj("id" to "first", "name" to "甲", "reasoning" to effortMenu()),
                        obj("id" to "second", "name" to "乙", "reasoning" to effortMenu()),
                    ))),
                )
                "session/selectModel" -> obj("selected" to args.child("request"))
                "session/prompt" -> obj("accepted" to true, "generationId" to "turn").also { sent.complete(Unit) }
                else -> null
            }
        }
        openPrimary()
        val controller = requireNotNull(runtime.controller.value)
        controller.createThread()
        awaitQuick { it.snapshot.permission?.options?.isNotEmpty() == true }
        withTimeout(TEST_TIMEOUT) { runtime.workspaceContext.first { it.models?.selected?.key?.modelId == "first" } }
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = true) {
                WorkbenchScreen(controller, "gw", {}, {}, {}, {}, {}, onLogout = {},
                    modelSelector = rememberComposerModelSelector(runtime.workspaceContext.collectAsState().value, runtime),
                    quickControlState = rememberQuickControlUiState(runtime.quickControlState.collectAsState().value),
                    quickControlCallbacks = rememberQuickControlCallbacks(runtime))
            }
        }
        compose.onNodeWithTag("chat-composer-input").performClick()
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).assertTextContains("甲").performClick()
        compose.onNodeWithTag(UnifiedComposerTags.modelOption("host/second")).performClick()
        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertTextContains("低").performClick()
        compose.onNodeWithTag(UnifiedComposerTags.effortOption("high")).performClick()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL)
            .assertTextContains(context.getString(UiR.string.conv_quick_control_permission_default_label)).performClick()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("danger-full-access")).performClick()
        awaitQuick { it.snapshot.permission?.currentPreset == "danger-full-access" }
        compose.onNode(hasContentDescription(context.getString(UiR.string.conv_quick_control_close)) and
            hasAnyAncestor(hasTestTag(SessionQuickControlTags.PERMISSION_SHEET))).performClick()
        compose.onNodeWithTag("chat-composer-input").performTextInput(message)
        compose.onNodeWithTag("chat-composer-send").performClick()
        withTimeout(TEST_TIMEOUT) { sent.await() }
        assertPickerFirstSend(id, connection.channel(PRIMARY).calls)
    }

    private fun assertPickerFirstSend(id: String, calls: List<RpcCall>) {
        assertEquals(1, calls.count { it.endpoint == "session/create" })
        val selection = calls.single { it.endpoint == "session/selectModel" }.args.child("request")
        assertEquals(id, selection.text("sessionId"))
        assertEquals("second", selection.text("model"))
        assertEquals("high", selection.text("reasoningEffort"))
        assertEquals("/permission danger-full-access", calls.single { it.endpoint == "commands/execute" }.args.text("line"))
        assertEquals(id, calls.single { it.endpoint == "session/prompt" }.args.child("request").text("sessionId"))
    }

    private fun effortMenu() = obj("defaultEffort" to "low", "efforts" to listOf(
        obj("id" to "low", "name" to "低"), obj("id" to "high", "name" to "高"),
    ))

    @Test fun 空工作区欢迎页直接首发被拒后也能选择新目录且不自动发送() = runBlocking {
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        connection.chatReply = { method, _ ->
            when (method) {
                "dsh/workspaceList" -> Json.of(listOf(obj("path" to "/pi"), obj("path" to path)))
                "dsh/sessionList" -> obj("items" to emptyList<Any>())
                "dsh/workspaceCreate" -> obj("path" to path)
                "session/new" -> throw RemoteRpcException("CURSOR_PATH_NOT_ALLOWED")
                else -> null
            }
        }
        runtime.restoreSessionIfAvailable().finish()
        runtime.selectAgent(agent(PRIMARY, "pi")).finish()
        val controller = requireNotNull(runtime.controller.value)
        assertNull(controller.state.value.activeThreadId)
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.isDraftSession } }
        controller.editDraft(message)
        controller.sendDraft()
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.notice?.contains("PATH_NOT_ALLOWED") == true } }
        compose.setContent { OpenAndroidIntelligenceTheme(reduceMotion = true) { DraftWorkspaceRecoveryDialog(runtime, controller) } }
        label(UiR.string.conv_workspace_change).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextReplacement(path)
        label(UiR.string.conv_workspace_use).performClick()
        compose.waitUntil(TEST_TIMEOUT) { runtime.workspaceContext.value.activeWorkspace?.workspaceId == path }
        val target = requireNotNull(runtime.controller.value)
        withTimeout(TEST_TIMEOUT) { target.state.first { it.isDraftSession && it.isOnline } }
        assertEquals(message, target.state.value.draft)
        assertFalse(connection.channel(PRIMARY).calls.any { it.endpoint == "session/prompt" })
    }

    @Test fun 目标草稿冲突只在弹窗提示且取消后不会污染连接状态() = runBlocking {
        val controller = showWorkspaceRecovery()
        compose.onNode(hasSetTextAction()).performTextReplacement(path)
        label(UiR.string.conv_workspace_use).performClick()
        awaitLabel(UiR.string.conv_workspace_draft_conflict)
        label(UiR.string.common_action_cancel).performClick()
        label(UiR.string.conv_workspace_change).assertDoesNotExist()
        assertSame(controller, runtime.controller.value)
        assertEquals(message, controller.state.value.draft)
        assertNull(runtime.agentConnection.value.errorCode)
    }

    @Test fun 目录登记等待电脑回应时显示不定进度并禁用重复提交(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        showWorkspaceRecovery { started.complete(Unit); release.await() }
        val progress = compose.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate),
        )
        try {
            compose.onNode(hasSetTextAction()).performTextReplacement(path)
            label(UiR.string.conv_workspace_use).performClick()
            compose.waitUntil(TEST_TIMEOUT) { started.isCompleted }
            label(UiR.string.conv_workspace_use).assertIsNotEnabled()
            progress.assertIsDisplayed()
            label(UiR.string.conv_workspace_registering).assertIsDisplayed()
        } finally {
            release.complete(Unit)
        }
        awaitLabel(UiR.string.conv_workspace_draft_conflict)
        progress.assertDoesNotExist()
        label(UiR.string.conv_workspace_registering).assertDoesNotExist()
        label(UiR.string.conv_workspace_use).assertIsEnabled()
    }

    @Test fun 断网后收起换目录弹窗并保留未发送原稿() = runBlocking {
        val controller = showWorkspaceRecovery()
        compose.runOnIdle { runtime.onNetworkLost() }
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        label(UiR.string.conv_workspace_change).assertDoesNotExist()
        assertEquals(message, controller.state.value.draft)
        assertFalse(connection.channel(PRIMARY).calls.any { it.endpoint == "dsh/workspaceCreate" })
    }

    @Test fun 控制流删除整项权限后仍能看到切换被拒的原因(): Unit = runBlocking {
        openPrimary()
        awaitQuick { it.snapshot.permission?.options?.any { option -> option.value == "danger-full-access" } == true }
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        connection.chatReply = { method, _ ->
            if (method == "commands/execute") {
                waiting.complete(Unit)
                resume.await()
                obj("result" to obj("kind" to "error", "text" to "MODE_DENIED"))
            } else null
        }
        val selection = runtime.selectPermissionPreset("danger-full-access")
        try {
            withTimeout(TEST_TIMEOUT) { waiting.await() }
            val channel = connection.channel(PRIMARY)
            val changes = listOf(obj("key" to "permissions", "val" to null), obj("key" to "todos", "val" to todos("已撤回")))
            val event = obj("type" to "projection", "sessionId" to MAIN_SESSION, "changes" to changes)
            channel.awaitControls().forEach { channel.emitFrame(it, event) }
            awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "已撤回" }
        } finally {
            resume.complete(Unit)
        }
        selection.finish()
        assertNull(runtime.quickControlState.value.snapshot.permission)
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = true) {
                val state = rememberQuickControlUiState(runtime.quickControlState.collectAsState().value)
                SessionQuickControlBar(state, rememberQuickControlCallbacks(runtime))
            }
        }
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).assertDoesNotExist()
        compose.onNodeWithText("MODE_DENIED", substring = true).assertIsDisplayed()
    }
    private suspend fun showPermissionRecovery(): WorkbenchController {
        connection.chatReply = { method, _ ->
            when (method) {
                "session/create" -> obj("sessionId" to "created")
                "session/prompt" -> obj("accepted" to true, "generationId" to "turn").also { sent.complete(Unit) }
                else -> null
            }
        }
        openPrimary()
        val controller = requireNotNull(runtime.controller.value)
        awaitQuick { it.snapshot.permission?.options?.any { item -> item.value == "danger-full-access" } == true }
        controller.createThread()
        awaitQuick { it.snapshot.permission?.options?.isNotEmpty() == true }
        runtime.selectPermissionPreset("danger-full-access").finish()
        // 新会话仅提供两项权限，已无法应用草稿预选。
        connection.harnessPermissionProjection = { current ->
            obj("currentValue" to current, "options" to listOf(
                obj("value" to "workspace-write", "name" to "Workspace"),
                obj("value" to "read-only", "name" to "Read only"),
            ))
        }
        controller.editDraft(message)
        controller.sendDraft()
        awaitRejectedPreset(controller)
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = true) {
                Column {
                    RemoteWorkbenchDraftPermissionRecovery(runtime, controller)
                    runtime.quickControlState.collectAsState().value.snapshot.permission?.let {
                        PermissionPresetSheetContent(it, rememberQuickControlCallbacks(runtime), {})
                    }
                }
            }
        }
        awaitLabel(action)
        assertFalse(sent.isCompleted)
        return controller
    }
    private suspend fun awaitRejectedPreset(controller: WorkbenchController) {
        withTimeout(TEST_TIMEOUT) {
            controller.state.first { state ->
                state.hasRecoverableSubmissions && (state.timeline as? Loadable.Ready)?.value.orEmpty()
                    .any { it.submissionFailureCode == "REMOTE_SUBMISSION_NOT_SENT" }
            }
        }
        val failure = (controller.state.value.timeline as Loadable.Ready).value
            .firstNotNullOfOrNull { it.failure?.takeIf { cause -> cause.details == "danger-full-access" } }
        assertEquals(DRAFT_PERMISSION_UNAVAILABLE_CODE, failure?.code)
        controller.flushPendingPersistence()
        awaitQuick { it.conversationId == local("created") && it.snapshot.permission?.options?.any { option -> option.value == "read-only" } == true }
        val repository = requireNotNull(runtime.repository)
        assertTrue(runtime.ownsDraftRecovery(controller, repository))
        assertTrue(repository.hasFailedDraftPermission(local("created"), "danger-full-access"))
        assertEquals(local("created"), runtime.activeThreadRef?.get())
    }
    private suspend fun retryAndAwaitReceipt(controller: WorkbenchController) {
        controller.retryPendingSubmissions()
        // 收到提示词请求后还需要等手机确认送达，再结束工作台生命周期。
        withTimeout(TEST_TIMEOUT) {
            sent.await()
            controller.state.first { state ->
                (state.timeline as? Loadable.Ready)?.value.orEmpty()
                    .any { it.text == message && it.messageStatus == AgentMessageStatus.DELIVERED }
            }
        }
        controller.flushPendingPersistence()
    }

    @Test fun 手选权限获确认后收起旧预选横幅等待手动重试() = runBlocking {
        val controller = showPermissionRecovery()
        compose.onNodeWithText("Read only").performClick()
        awaitQuick { it.snapshot.permission?.currentPreset == "read-only" }
        label(action).assertDoesNotExist()
        assertFalse(sent.isCompleted)
        retryAndAwaitReceipt(controller)
        assertEquals(1, connection.channel(PRIMARY).calls.count { it.endpoint == "session/prompt" })
    }

    @Test fun 撤销权限保存失败可再确认且成功后只在手动重试时发送() = runBlocking {
        val controller = showPermissionRecovery()
        val confirm = UiR.string.conv_draft_permission_recovery_confirm
        label(action).performClick()
        keyCreationHook = { throw java.security.ProviderException("KEYSTORE_UNAVAILABLE") }
        try {
            label(confirm).performClick()
            awaitLabel(UiR.string.conv_draft_permission_recovery_failed)
            label(confirm).assertIsEnabled()
        } finally {
            keyCreationHook = {}
        }
        label(confirm).performClick()
        compose.waitUntil(TEST_TIMEOUT) { compose.onAllNodesWithText(context.getString(action)).fetchSemanticsNodes().isEmpty() }
        assertFalse(sent.isCompleted)
        retryAndAwaitReceipt(controller)
        val calls = connection.channel(PRIMARY).calls
        assertFalse(calls.any { it.endpoint == "commands/execute" })
        assertEquals(1, calls.count { it.endpoint == "session/prompt" })
    }
}
