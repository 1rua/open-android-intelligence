package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.workbench.WorkbenchScreen
import com.openandroidintelligence.conversation.workbench.WorkspaceConversationBrowser
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.RemoteDataConnectionClosure
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.ByteArrayInputStream
import java.time.Duration
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h900dp-160dpi")
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteWorkbenchRecoveryUiTest : RemoteWorkspaceUiFixture() {
    @Test
    fun `在线刷新会话与工作区目录时保持当前通道`() {
        runBlocking {
            withTimeout(5_000) {
                runtime.restoreSessionIfAvailable().join()
                runtime.selectAgent(AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))).join()
                runtime.hydrateWorkspaces(force = true).join()
            }
        }
        val controller = requireNotNull(runtime.controller.value)
        val channel = account.channels.single()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false) {
                val agent by runtime.agentConnection.collectAsState()
                val workspace by runtime.workspaceContext.collectAsState()
                val workbench by controller.state.collectAsState()
                WorkspaceConversationBrowser(
                    workspaceMenu = rememberWorkspaceMenu(agent, workspace, workbench.threads, workbench.browserOrganization, runtime),
                    activeThreadId = workbench.activeThreadId,
                    onOpenThread = {},
                    onCreateThread = {},
                    onRefresh = controller::refreshThreads,
                )
            }
        }
        compose.waitUntil(5_000) { controller.state.value.threads is Loadable.Ready }
        account.primaryThreadTitle = "刷新后的会话"
        account.primaryWorkspacePath = "/repo/refreshed"

        compose.onNodeWithContentDescription(context.getString(UiR.string.conv_browser_refresh_cd)).performClick()

        compose.waitUntil(5_000) {
            val threads = controller.state.value.threads as? Loadable.Ready
            threads?.value?.any { it.title == "刷新后的会话" } == true &&
                runtime.workspaceContext.value.workspaces.any { it.path == "/repo/refreshed" }
        }
        assertEquals("刷新列表应沿用健康的数据通道", listOf(channel), account.channels.toList())
        assertFalse(channel.closed)
        assertSame(controller, runtime.controller.value)
        assertTrue(controller.state.value.isOnline)
    }

    @Test
    @Config(application = OpenAndroidIntelligenceApplication::class)
    fun `后台真实断线前五秒工作台保持静默超时后展示原因`() {
        runBlocking {
            withTimeout(5_000) {
                runtime.restoreSessionIfAvailable().join()
                runtime.selectAgent(AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))).join()
            }
        }
        val controller = requireNotNull(runtime.controller.value)
        val old = account.channels.single()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                val agent by runtime.agentConnection.collectAsState()
                val workspace by runtime.workspaceContext.collectAsState()
                RemoteActiveWorkbenchSection(
                    app = context as OpenAndroidIntelligenceApplication,
                    runtime = runtime, current = controller, agentConn = agent, workspaceCtx = workspace, dark = false,
                    picks = remember { ConversationAttachmentPickers({}, {}, {}, { false }, {}) },
                    voiceInput = remember { RemoteVoiceInputController(null, {}, {}, {}) },
                    workbenchSettingsOpen = false, onSettingsOpenChange = {},
                )
            }
        }
        val banner = context.getString(UiR.string.conn_status_offline_mode_hint)
        compose.onNodeWithTag("chat-workbench-root").assertExists()
        val gate = CompletableDeferred<Unit>()
        account.beforeConnect = { gate.await() }
        try {
            runtime.onAppBackgrounded()
            runBlocking {
                old.close()
                account.dataConnectionClosures.emit(RemoteDataConnectionClosure(old.scope, "HEARTBEAT_TIMEOUT"))
            }
            compose.waitUntil(5_000) { runtime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE }
            // 静默只影响显示，发送资格已经按真实断线关闭。
            assertFalse(controller.state.value.isOnline)
            compose.onNodeWithText(banner).assertDoesNotExist()
            compose.onNodeWithText(context.getString(UiR.string.conn_stream_label_reconnecting), substring = true).assertDoesNotExist()
            compose.onNodeWithText(context.getString(UiR.string.conn_stream_label_failed), substring = true).assertDoesNotExist()

            ShadowSystemClock.advanceBy(Duration.ofMillis(5_100L))
            compose.mainClock.advanceTimeBy(5_100L)
            compose.waitForIdle()
            compose.onNodeWithText(banner).assertIsDisplayed()
            compose.onNodeWithText(context.getString(UiR.string.conv_state_timeout)).assertIsDisplayed()
            assertSame(controller, runtime.controller.value)
        } finally {
            gate.complete(Unit)
            account.beforeConnect = {}
        }
    }

    @Test
    fun `真实仓储下甲带准备中附件切走且乙暂停创建时甲走独立建会话不偷乙预选`() = runTest {
        val harness = RealHarnessHarness(this, "iso_late_attachment")
        val upload = MutableStateFlow(AttachmentDraftState(AttachmentDraftId("img_late"), AttachmentState.LOCAL_PREPARING))
        val controller = harness.newController(fixedAttachmentCoordinator("img_late", upload))
        try {
            runCurrent()
            controller.startDraftThread()
            controller.addAttachment(sampleImage("a.png"))
            runCurrent()
            controller.editDraft("甲带图")
            val clientA = requireNotNull(controller.enqueueDraft())
            runCurrent()
            assertEquals(0, harness.createdSessions.size)

            // 切走新建乙，选择 workspace-write，并暂停乙的 session/create。
            val secondGate = CompletableDeferred<Unit>()
            harness.pauseNextCreate = secondGate
            controller.startDraftThread()
            harness.selectDraftPermission("workspace-write")
            controller.editDraft("乙文字")
            val clientB = requireNotNull(controller.enqueueDraft())
            runCurrent()
            assertEquals("乙创建未触发，state=${controller.state.value.notice} composer=${controller.state.value.composer} perm=${harness.repository.metadata.draftPermission}", 1, harness.createCalls.get())

            // 乙创建仍挂起时，甲图片校验完成：甲必须走 createIsolatedConversation 独立建会话且不得偷乙预选。
            upload.value = AttachmentDraftState(AttachmentDraftId("img_late"), AttachmentState.VERIFIED, progress = 1f)
            runCurrent()
            val sessionA = harness.createdSessions.first { it != harness.pausedSessionId }
            assertTrue("乙暂停期间甲应已独立建成会话", harness.createdSessions.size >= 1)
            assertTrue("甲不得偷走乙的权限预选", harness.permissionCommands.none { it.first == sessionA })

            secondGate.complete(Unit)
            runCurrent()
            val sessionB = harness.pausedSessionId!!
            assertTrue(harness.permissionCommands.any { it == (sessionB to "/permission workspace-write") })
            assertEquals(2, harness.prompts.size)
            assertTrue(harness.prompts.any { it.first == sessionA && it.second == clientA })
            assertTrue(harness.prompts.any { it.first == sessionB && it.second == clientB })
            controller.closeAndAwait()
        } finally {
            harness.close()
        }
    }

    @Test
    fun `甲离页后创建结果未知时重试保留原只读权限且不另建会话或影响乙`() = runTest {
        val harness = RealHarnessHarness(this, "readonly_timeout_retry")
        val controller = harness.newController(null)
        try {
            runCurrent()
            val gate = CompletableDeferred<Unit>()
            harness.pauseNextCreate = gate
            harness.failNextCreate = RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN)
            controller.startDraftThread()
            harness.selectDraftPermission("read-only")
            controller.editDraft("甲只读首发")
            val clientA = requireNotNull(controller.enqueueDraft())
            runCurrent()

            // 切走新建乙并选择其他权限，再放行甲遭遇 RPC_TIMEOUT。
            controller.startDraftThread()
            harness.selectDraftPermission("workspace-write")
            controller.editDraft("乙草稿内容")
            gate.complete(Unit)
            runCurrent()

            assertEquals(clientA, controller.state.value.failedDraftCreations.single().clientMessageId)
            val creationId = requireNotNull(harness.mirror.load()?.failedDraftCreations?.single()?.creationClientId)
            assertEquals("乙的预选不得被甲覆盖", "workspace-write", harness.repository.metadata.draftPermission?.currentPreset)

            // 电脑可能已建好甲。原创建号只用于找回预选，不能据此再向电脑发起一次创建。
            controller.retryFailedDraftCreation(clientA)
            runCurrent()
            assertEquals("乙草稿内容", controller.state.value.draft)
            assertEquals("workspace-write", harness.repository.metadata.draftPermission?.currentPreset)
            val failed = controller.state.value.failedDraftCreations.single()
            assertEquals(clientA to "甲只读首发", failed.clientMessageId to failed.text)
            assertEquals("OUTCOME_UNKNOWN", failed.errorCode)
            assertFalse(failed.retrying)
            assertEquals(creationId, harness.mirror.load()?.failedDraftCreations?.single()?.creationClientId)
            val selection = requireNotNull(harness.savedSelections["creation:$creationId"])
            assertTrue(selection.preparedOutcomeUnknown)
            assertEquals("read-only", selection.permission)
            assertEquals(1, harness.createCalls.get())
            assertTrue(harness.createdSessions.isEmpty() && harness.events.isEmpty())
            controller.closeAndAwait()
        } finally {
            harness.close()
        }
    }

    @Test
    fun `真实仓储下甲选readOnly带准备中图片首发且乙不碰权限暂停创建时乙不收readOnly而甲先发readOnly`() = runTest {
        val harness = RealHarnessHarness(this, "r2_1_readonly_late_img")
        val upload = MutableStateFlow(AttachmentDraftState(AttachmentDraftId("img_r21"), AttachmentState.LOCAL_PREPARING))
        val controller = harness.newController(fixedAttachmentCoordinator("img_r21", upload))
        try {
            runCurrent()
            controller.startDraftThread()
            harness.selectDraftPermission("read-only")
            controller.addAttachment(sampleImage("r21.png"))
            runCurrent()
            controller.editDraft("甲只读带图")
            val clientA = requireNotNull(controller.enqueueDraft())
            runCurrent()
            // 新建乙不修改权限并暂停乙的 session/create。
            val betaGate = CompletableDeferred<Unit>()
            harness.pauseNextCreate = betaGate
            controller.startDraftThread()
            controller.editDraft("乙纯文字无权限")
            val clientB = requireNotNull(controller.enqueueDraft())
            runCurrent()
            assertEquals(1, harness.createCalls.get())
            // 放行甲的图片校验并放行乙。
            upload.value = AttachmentDraftState(AttachmentDraftId("img_r21"), AttachmentState.VERIFIED, progress = 1f)
            runCurrent()
            val sessionA = harness.createdSessions.first { it != harness.pausedSessionId }
            betaGate.complete(Unit)
            runCurrent()
            val sessionB = harness.pausedSessionId!!
            assertTrue("乙绝不能收到 /permission read-only，实际：${harness.events}", harness.permissionCommands.none { it.first == sessionB && it.second == "/permission read-only" })
            assertTrue("乙必须收到乙正文，实际：${harness.events}", harness.prompts.any { it == (sessionB to clientB) })
            val permA = harness.events.indexOfFirst { it == "perm:$sessionA:/permission read-only" }
            val promptA = harness.events.indexOfFirst { it == "prompt:$sessionA:$clientA" }
            assertTrue("甲必须先发 /permission read-only 再发图文，实际：${harness.events}", permA in 0 until promptA)
            controller.closeAndAwait()
        } finally { harness.close() }
    }

    @Test
    fun `真实仓储下甲选readOnly首发遇明确拒绝CREATE_REJECTED后重试仍先发readOnly且乙不受影响`() = runTest {
        val harness = RealHarnessHarness(this, "r2_2_readonly_rejected")
        val controller = harness.newController(null)
        try {
            runCurrent()
            val gate = CompletableDeferred<Unit>()
            harness.pauseNextCreate = gate
            harness.failNextCreate = RemoteRpcException("CREATE_REJECTED", RemoteDeliveryOutcome.REJECTED)
            controller.startDraftThread()
            harness.selectDraftPermission("read-only")
            controller.editDraft("甲只读被拒")
            val clientA = requireNotNull(controller.enqueueDraft())
            runCurrent()
            // 切走新建乙，再让甲的创建明确拒绝。
            controller.startDraftThread()
            controller.editDraft("乙正常草稿")
            gate.complete(Unit)
            runCurrent()
            assertEquals(clientA, controller.state.value.failedDraftCreations.single().clientMessageId)
            controller.retryFailedDraftCreation(clientA)
            runCurrent()
            assertEquals("乙正常草稿", controller.state.value.draft)
            assertEquals(2, harness.createCalls.get())
            val sessionA = harness.createdSessions.single()
            val permIdx = harness.events.indexOfFirst { it == "perm:$sessionA:/permission read-only" }
            val promptIdx = harness.events.indexOfFirst { it == "prompt:$sessionA:$clientA" }
            assertTrue("重试甲须先发 /permission read-only 再发正文，实际：${harness.events}", permIdx in 0 until promptIdx)
            controller.closeAndAwait()
        } finally { harness.close() }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `真实Pi归档把已读完AB拆成A和B后重开会话尾段B直接完整显示且无重播`() {
        val sid = "11111111-2222-4333-8444-666666666666"
        val threadId = RemoteLocalIds.encode(sid)
        val partA = "第一段已读正文。"
        val partB = "第二段补充长正文内容确保若从零重播首帧必然不完整。"
        val scope = ConversationScope("pi-split", "endpoint", "account", "install")
        val pi = PiSplitChannel(sid)
        val ep = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(pi.scope.origin), "account", "host", BackendId("pi"), "/ws")
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repo = RemoteConversationRepository(AcpSessionCarrier(pi, "pi"), RemoteWorkspace(AgentEndpoint(ep, "ws"), "/ws"), uiScope, { threadId })
        val progressMap = mutableMapOf<String, ConversationReadingProgress>()
        val controller = WorkbenchController(uiScope, repo, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }, { scope }, restoreLastThread = false, replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
            readingProgressStore = ConversationReadingProgressStore(scope, read = { progressMap[it] }, write = { id, value -> progressMap[id] = value; value }, dispatcher = Dispatchers.Main.immediate))
        try {
            compose.setContent { OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false) {
                WorkbenchScreen(controller, "gw", {}, {}, {}, {}, {}, onLogout = {})
            } }
            compose.runOnIdle { controller.openThread(threadId) }
            compose.waitUntil(5_000) { pi.streamId != null }
            runBlocking { pi.emitLiveReply("问题", partA + partB) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText(partA + partB).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(partA + partB).assertIsDisplayed()
            compose.waitUntil(5_000) { runBlocking { controller.loadReadingProgress(threadId) }?.marks?.singleOrNull()?.offset == (partA + partB).length }
            val liveClient = (controller.state.value.timeline as Loadable.Ready).value.single { !it.isUser }.clientMessageId
            assertNotNull("实时回答须携带 clientMessageId", liveClient)
            compose.runOnIdle { controller.openThread("other-thread") }
            compose.waitForIdle()
            pi.setArchivedSplit("问题", partA, partB)
            compose.runOnIdle { controller.openThread(threadId) }
            compose.waitForIdle()
            val saved = runBlocking { controller.loadReadingProgress(threadId) }?.marks.orEmpty()
            assertEquals("重开前应保存实时占位完整已读位置: $saved", (partA + partB).length, saved.firstOrNull { it.placeholder }?.offset)
            compose.runOnIdle { controller.retryTimeline() }
            compose.waitUntil(5_000) { (controller.state.value.timeline as? Loadable.Ready)?.value?.any { it.text == partB } == true }
            val archived = (controller.state.value.timeline as Loadable.Ready).value.filter { !it.isUser }
            assertEquals(listOf(liveClient, liveClient), archived.map { it.clientMessageId })
            compose.onNodeWithText(partB).assertIsDisplayed()
            assertEquals(partB.length, runBlocking { controller.loadReadingProgress(threadId) }?.marks?.firstOrNull { !it.placeholder && it.key == archived.last().key }?.offset)
        } finally { controller.close(); uiScope.cancel() }
    }

    private fun sampleImage(name: String) = LocalAttachmentSelection(name, "image/png", AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1, 2, 3)) })

    private fun fixedAttachmentCoordinator(id: String, upload: Flow<AttachmentDraftState>) = object : AttachmentDraftCoordinator {
        val draft = AttachmentDraft(AttachmentDraftId(id), "$id.png", "image/png", 3L, "sha256:" + "0".repeat(64), AttachmentState.LOCAL_PREPARING)
        override suspend fun prepare(selection: LocalAttachmentSelection) = draft
        override suspend fun armSubmission(draftId: String, revision: Long) = PendingSubmissionIntent(SubmitIntentId("i_$draftId"), ClientMessageId("c_$draftId"), revision, "")
        override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)
        override fun observe(draftId: String) = upload
        override fun retry(draftId: String) = Unit
        override suspend fun discard(draftId: String) = Unit
        override suspend fun releaseAfterSubmit(draftId: String) = Unit
        override fun remoteAttachmentId(draftId: String) = "remote_$draftId"
    }

    private class PiSplitChannel(private val sid: String) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "pi-conn", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>(extraBufferCapacity = 32)
        var streamId: String? = null
        private var history: JsonValue = Json.of(mapOf("events" to emptyList<Any>(), "running" to false))
        fun setArchivedSplit(question: String, a: String, b: String) {
            fun ev(seq: Int, type: String, data: Map<String, Any>, op: String? = null) = mapOf("type" to "event", "event" to
                (mapOf("type" to type, "seq" to seq, "time" to 0, "data" to data) + (op?.let { mapOf("surfaceOp" to it) } ?: emptyMap())))
            fun msg(seq: Int, role: String, text: String): Map<String, Any> {
                val src = if (role == "user") mapOf("kind" to "user") else mapOf("kind" to "model", "provider" to "pi", "model" to "")
                val body = mapOf("id" to "pi-history:$sid:$seq", "role" to role, "source" to src, "content" to listOf(mapOf("type" to "text", "text" to text)))
                return ev(seq, "$role/message", if (role == "user") body else mapOf("turn" to 1, "message" to body), "append")
            }
            history = Json.of(mapOf("events" to listOf(ev(0, "turn/start", mapOf("turn" to 1)), msg(1, "user", question),
                msg(2, "assistant", a), msg(3, "assistant", b), ev(4, "turn/end", mapOf("turn" to 1, "reason" to mapOf("kind" to "completed")))), "running" to false))
        }
        suspend fun emitLiveReply(question: String, text: String) {
            val id = requireNotNull(streamId)
            suspend fun send(kind: String, vararg fields: Pair<String, Any>) = events.emit(RemoteRpcEvent("agent.acp.frame",
                Json.of(mapOf("streamId" to id, "frame" to mapOf("method" to "session/update",
                    "params" to mapOf("sessionId" to sid, "update" to (mapOf("sessionUpdate" to kind) + fields)))))))
            send("user_message_chunk", "content" to mapOf("type" to "text", "text" to question, "source" to mapOf("kind" to "user")))
            send("agent_message_chunk", "content" to mapOf("type" to "text", "text" to text))
            send("prompt_completed", "stopReason" to "end_turn")
        }
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue = when (method) {
            "agent.acp.call" -> when (JsonFields.string(params, "method")) {
                "dsh/workspaceList" -> Json.of(listOf(mapOf("path" to "/ws")))
                "dsh/sessionList" -> Json.of(mapOf("items" to listOf(mapOf("conversationId" to sid, "cwd" to "/ws", "title" to "Pi"))))
                else -> Json.of(emptyMap<String, Any>())
            }
            "agent.acp.stream.open" -> Json.of(emptyMap<String, Any>()).also { streamId = JsonFields.string(params, "streamId") }
            "agent.acp.transfer.commit" -> Json.of(mapOf("kind" to "inline", "response" to history))
            else -> Json.of(emptyMap<String, Any>())
        }
        override suspend fun close() = Unit
    }

    private inner class RealHarnessHarness(private val test: TestScope, profile: String) {
        private val scope = ConversationScope(profile, "endpoint", "account", "install")
        private val key = object : AesGcmKeyProvider {
            override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 77 }, "AES")
            override fun delete() = Unit
        }
        val events = mutableListOf<String>()
        val createdSessions = mutableListOf<String>()
        val permissionCommands = mutableListOf<Pair<String, String>>()
        val prompts = mutableListOf<Pair<String, String>>()
        val createCalls = java.util.concurrent.atomic.AtomicInteger(0)
        var pausedSessionId: String? = null
        var pauseNextCreate: CompletableDeferred<Unit>? = null
        var failNextCreate: Throwable? = null
        val savedSelections = mutableMapOf<String, RemoteDraftSettings.Selection>()
        val draftSettings = RemoteDraftSettings(object : RemoteDraftSettings.Storage {
            override suspend fun load() = savedSelections.toMap()
            override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) {
                savedSelections.clear(); savedSelections.putAll(records)
            }
        })
        private val channel = object : RemoteRpcChannel {
            override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "h-conn-$profile", 1)
            override val capabilities = setOf("harness.remote.v3")
            override val events = emptyFlow<RemoteRpcEvent>()
            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
                if (method != "harness.remote.call") return Json.of(emptyMap<String, Any>())
                val endpoint = JsonFields.string(params, "endpoint")
                val args = JsonFields.obj(JsonFields.field(JsonFields.obj(JsonFields.field(params, "payload")), "args"))
                return Json.of(mapOf("ok" to true, "value" to handleHarness(endpoint, args)))
            }
            private suspend fun handleHarness(endpoint: String?, args: JsonValue.JObject?): Any = when (endpoint) {
                "session/list" -> mapOf("items" to emptyList<Any>())
                "session/create" -> {
                    val idx = createCalls.incrementAndGet()
                    val sid = "hs-$idx"
                    val gate = pauseNextCreate.also { pauseNextCreate = null }
                    if (gate != null) { pausedSessionId = sid; gate.await() }
                    failNextCreate?.let { failNextCreate = null; throw it }
                    createdSessions += sid
                    mapOf("sessionId" to sid, "title" to "会话$idx", "createdAt" to idx.toLong(), "updatedAt" to idx.toLong())
                }
                // 模拟电脑确认新会话的可写目录，重开后仍须从远端核验预选。
                "permissionPresets/catalog" -> mapOf("options" to listOf(mapOf("value" to "read-only"), mapOf("value" to "workspace-write")))
                "commands/execute" -> {
                    val sid = JsonFields.string(args, "agentId")!!
                    val line = JsonFields.string(args, "line")!!
                    permissionCommands += sid to line
                    this@RealHarnessHarness.events += "perm:$sid:$line"
                    mapOf("result" to mapOf("kind" to "success", "currentValue" to line.removePrefix("/permission ")))
                }
                "session/projections" -> mapOf("kind" to "sequenced", "asOfSeq" to 1, "values" to emptyMap<String, Any>())
                "session/prompt" -> {
                    val req = JsonFields.obj(JsonFields.field(args, "request"))
                    val sid = JsonFields.string(req, "sessionId")!!
                    val rid = JsonFields.string(req, "requestId")!!
                    prompts += sid to rid
                    this@RealHarnessHarness.events += "prompt:$sid:$rid"
                    mapOf("accepted" to true)
                }
                else -> emptyMap<String, Any>()
            }
            override suspend fun close() = Unit
        }
        val carrier = HarnessSessionCarrier(channel)
        private val ep = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), "account", "host", BackendId("harness"), "ws")
        val repository = RemoteConversationRepository(
            carrier = carrier,
            workspace = RemoteWorkspace(AgentEndpoint(ep, "工作区"), "/ws"),
            parentScope = test.backgroundScope,
            activeConversationId = { null },
            attachmentContent = { _, _ -> listOf(Json.of(mapOf("type" to "text", "text" to "[img]")) as JsonValue.JObject) },
            draftSettings = draftSettings,
        )
        val mirror = EncryptedConversationMirror(context, scope, key, UnconfinedTestDispatcher(test.testScheduler))

        init {
            repository.metadata.rememberPermission(
                SessionPermissionState(
                    options = listOf(PermissionPresetOption("read-only", "只读"), PermissionPresetOption("workspace-write", "读写")),
                    supported = true,
                ),
            )
        }

        fun selectDraftPermission(preset: String) = repository.metadata.selectDraftPermission(preset)

        fun newController(coord: AttachmentDraftCoordinator?): WorkbenchController {
            val wrapped = object : ConversationRepository by repository, GenerationTracker by repository,
                EventCommitBarrier by repository, MessageOutcomeQuery by repository, DraftCreationSource {
                override fun enterDraft(discardPrevious: Boolean) = repository.metadata.enterDraft(discardPrevious)
                override fun reserveDraftCreation(stillOwnsDraft: () -> Boolean) =
                    repository.reserveDraftCreation(stillOwnsDraft = stillOwnsDraft)
            }
            val dispatcher = UnconfinedTestDispatcher(test.testScheduler)
            return WorkbenchController(test, wrapped, object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            }, { scope }, attachmentCoordinator = coord, persistence = mirror, persistenceDispatcher = dispatcher,
                lazyDraftCreation = true, restoreLastThread = false, replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
        }

        suspend fun close() {
            repository.close()
            mirror.closeStore()
        }
    }
}
