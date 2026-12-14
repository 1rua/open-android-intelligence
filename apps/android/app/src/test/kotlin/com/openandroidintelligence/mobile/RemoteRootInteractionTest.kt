package com.openandroidintelligence.mobile

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.remote.runtime.RemoteHostConnectionState
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.mobile.assistant.AssistantHandoffResult
import com.openandroidintelligence.mobile.assistant.AssistantHandoffTarget
import com.openandroidintelligence.mobile.plugins.thirdPartyOnlyHost
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 执行根页面实际使用的副作用、抽屉与设置页；网络边界使用可控回调，不接真实账号。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h900dp-160dpi")
class RemoteRootInteractionTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `气泡长会话的首批完整历史直接显示最新回复`() {
        BubbleTimelineScenario(compose).use { it.assertColdOpenShowsLatest() }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `气泡加载时显示本次发送且完整历史到达后直接显示最新回复`() {
        BubbleTimelineScenario(compose).use { it.assertProvisionalSendAndFullHistory() }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `气泡后续回复跟随最新但用户回看旧消息时保持位置`() {
        BubbleTimelineScenario(compose).use { it.assertFollowLatestPreservesReadingPosition() }
    }

    @Test fun 账号控制面上线无需工作区且忙碌和离线镜像不覆盖真实连接状态() {
        var workbench by mutableStateOf<WorkbenchUiState?>(null)
        var client by mutableStateOf(RemoteAccountConnectionState.CONNECTED)
        var busy by mutableStateOf(false)
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = true) {
                Surface(Modifier.fillMaxSize()) {
                    RemoteLoginScreen(busy, remoteWorkbenchConnected(workbench, client, busy), false,
                        "https://remote.example", null, {}, { _, _, _ -> }, {}, {})
                }
            }
        }
        compose.onNodeWithText("已连接").assertIsDisplayed()
        compose.runOnIdle { workbench = WorkbenchUiState(isOnline = false) }
        compose.onNodeWithText("已连接").assertIsDisplayed()
        compose.runOnIdle { workbench = WorkbenchUiState(isOnline = true); busy = true }
        compose.onNodeWithText("已连接").assertIsDisplayed()
        compose.runOnIdle { busy = false; client = RemoteAccountConnectionState.CONNECTING }
        compose.onNodeWithText("未连接").assertIsDisplayed()
        compose.runOnIdle { client = RemoteAccountConnectionState.CONNECTED }
        compose.onNodeWithText("已连接").assertIsDisplayed()
        compose.runOnIdle { workbench = null }
        compose.onNodeWithText("已连接").assertIsDisplayed()
        compose.runOnIdle { client = RemoteAccountConnectionState.DISCONNECTED }
        compose.onNodeWithText("未连接").assertIsDisplayed()
    }

    @Test fun microphoneDenialOnlyOpensTheSystemPermissionPageAfterItsSnackbarAction() {
        lateinit var activity: ComponentActivity
        compose.setContent {
            activity = LocalContext.current as ComponentActivity
            val snackbar = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()
            MaterialTheme {
                Column {
                    Button(onClick = { scope.launch { showRemoteAudioPermissionDenied(activity, snackbar) } }) {
                        Text("触发权限拒绝")
                    }
                    SnackbarHost(snackbar)
                }
            }
        }
        compose.onNodeWithText("触发权限拒绝").performClick()
        compose.onNodeWithText(context.getString(UiR.string.perm_audio_required)).assertIsDisplayed()
        compose.runOnIdle { assertNull(shadowOf(activity).nextStartedActivity) }
        compose.onNodeWithText(context.getString(UiR.string.common_action_go_to_settings)).performClick()
        compose.runOnIdle {
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
            assertEquals(Uri.fromParts("package", activity.packageName, null), intent.data)
        }
    }

    @Test fun replyAndAssistantOnlyCloseTheActualDrawerAfterTheConsumerAccepts() {
        val reply = mutableStateOf<ReplyNotificationTarget?>(null)
        val handoff = mutableStateOf<AssistantHandoffKey?>(null)
        var open by mutableStateOf(true)
        var accepted = false
        var opened = 0
        var replyCalls = 0
        var handoffCalls = 0
        val rejections = mutableListOf<String>()
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = true) {
                RemotePendingConversationNavigation(null, reply, handoff,
                    openReply = { replyCalls++; accepted },
                    consumeHandoff = {
                        handoffCalls++
                        if (accepted) AssistantHandoffResult.Accepted(AssistantHandoffTarget("profile", "account", null, null))
                        else AssistantHandoffResult.Rejected("交接拒绝")
                    },
                    onOpened = { opened++; open = false },
                    onHandoffRejected = rejections::add)
                PlatformSettingsDrawer(open, { open = false },
                    settingsContent = { _, _ -> Text("设置面板") }) { Text("会话内容") }
            }
        }
        compose.onNodeWithText("设置面板").assertIsDisplayed()
        compose.runOnIdle { reply.value = ReplyNotificationTarget("profile", "account", "failed") }
        compose.runOnIdle { assertNotNull(reply.value); assertTrue(open); assertEquals(0, opened) }
        compose.onNodeWithText("设置面板").assertIsDisplayed()
        compose.runOnIdle { accepted = true; reply.value = ReplyNotificationTarget("profile", "account", "accepted") }
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertDoesNotExist()
        compose.runOnIdle { assertNull(reply.value); assertEquals(1, opened); open = true; accepted = false; handoff.value = AssistantHandoffKey("session", "failed") }
        compose.onNodeWithText("设置面板").assertIsDisplayed()
        compose.runOnIdle { assertNull(handoff.value); assertEquals(listOf("交接拒绝"), rejections); assertTrue(open); assertEquals(1, opened) }
        compose.runOnIdle { accepted = true; handoff.value = AssistantHandoffKey("session", "accepted") }
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertDoesNotExist()
        compose.runOnIdle {
            assertNull(handoff.value)
            assertEquals(2, opened)
            assertEquals(2, replyCalls)
            assertEquals(2, handoffCalls)
        }
    }

    @Test fun sharedAttachmentWaitsForHydratedHistoryThenClosesTheActualDrawerOnce() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val threads = CompletableDeferred<ConversationPage>()
        val controller = controller(scope, threads)
        val shares = SharedConversationAttachments(SavedStateHandle())
        val uri = Uri.parse("content://shared/photo")
        shares.receive(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uri))
        var open by mutableStateOf(true)
        var imports = 0
        try {
            compose.setContent {
                OpenAndroidIntelligenceTheme(reduceMotion = true) {
                    ReceivePendingConversationShares(shares, controller, { uris ->
                        assertEquals(listOf(uri), uris)
                        assertTrue(controller.state.value.historyHydrated)
                        true
                    }) { imports++; open = false }
                    PlatformSettingsDrawer(open, { open = false },
                        settingsContent = { _, _ -> Text("设置面板") }) { Text("会话内容") }
                }
            }
            compose.onNodeWithText("设置面板").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(0, imports)
                assertEquals(listOf(uri.toString()), shares.pending.value)
                threads.complete(ConversationPage(listOf(ConversationSummary(ConversationId("thread-a"), "测试会话", 1)), null))
            }
            compose.onNodeWithTag("phone-fullscreen-settings-container").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(1, imports)
                assertTrue(shares.pending.value.isEmpty())
                controller.openThread("thread-b")
            }
            compose.runOnIdle { assertEquals(1, imports) }
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun connectionSettingsLogoutRequiresConfirmationAndCancellationPreservesTheAccount() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val audit = AndroidAuditStore(InMemoryAuditSink())
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
        val trust = DeveloperTrustMode()
        val host = thirdPartyOnlyHost(context, grants, trust, NativePluginLoader(trust), "logout-ui-test")
        val account = TestAccount()
        val runtime = RemoteRuntime(context, scope, host, grants, accountFactory = { account })
        try {
            compose.setContent {
                LaunchedEffect(runtime) { runtime.restoreSessionIfAvailable().join() }
                OpenAndroidIntelligenceTheme(reduceMotion = true) {
                    RemoteConnectionSettingsScreen(runtime, SettingsPresentation.SCREEN, {}, {})
                }
            }
            compose.onNodeWithText("退出登录").performScrollTo().performClick()
            compose.onNodeWithText("退出当前账号？").assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, account.logouts); assertNotNull(runtime.state.value.account) }
            compose.onNodeWithText("取消").performClick()
            compose.runOnIdle { assertEquals(0, account.logouts); assertNotNull(runtime.state.value.account) }
            compose.onNodeWithText("退出登录").performScrollTo().performClick()
            compose.onNode(hasText("退出登录") and hasAnyAncestor(isDialog())).performClick()
            compose.runOnIdle { assertEquals(1, account.logouts); assertNull(runtime.state.value.account) }
        } finally { scope.cancel() }
    }

    private fun controller(scope: CoroutineScope, threads: CompletableDeferred<ConversationPage>) = WorkbenchController(scope,
        object : ConversationRepository {
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = threads.await()
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation = error("不创建会话")
            override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("不发送消息")
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance = error("不发送消息")
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        }, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
        }, { ConversationScope("profile", "gateway", "account", "install") },
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))

    private class TestAccount : RemoteAccountConnection {
        override val account = MutableStateFlow<RemoteActiveAccount?>(null)
        override val state = MutableStateFlow(RemoteAccountConnectionState.READY)
        override val hostState = MutableStateFlow(RemoteHostConnectionState.STOPPED)
        var logouts = 0
        override suspend fun login(origin: String, email: String, password: String): RemoteLoginResult = error("不执行真实登录")
        override suspend fun restore() = RemoteActiveAccount("https://ui-logout.example", "ui-account", 1).also { account.value = it }
        override suspend fun listHosts() = emptyList<RemoteHostDevice>()
        override suspend fun connect(hostDeviceId: String): RemoteRpcChannel = error("不建立网络连接")
        override fun authenticatedPeer(connectionId: String): AuthenticatedRemotePeer = error("不建立网络连接")
        override suspend fun logout() { logouts++; account.value = null; state.value = RemoteAccountConnectionState.SIGNED_OUT }
    }
}

private class BubbleTimelineScenario(private val compose: ComposeContentTestRule) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val releaseOlderPage = CompletableDeferred<Unit>()
    private val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 4)

    override fun close() { scope.cancel() }

    fun assertColdOpenShowsLatest() {
        openBubble()
        compose.onNodeWithText("最新历史回复").assertDoesNotExist()
        assertOpeningHistoryStartsAtLatest()
    }

    fun assertProvisionalSendAndFullHistory() {
        val controller = openBubble()
        compose.runOnIdle {
            controller.editDraft("打开期间发送的消息")
            controller.sendDraft()
        }
        compose.onNodeWithText("打开期间发送的消息").assertIsDisplayed()
        compose.onNodeWithText("最新历史回复").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            assertEquals(1, controller.state.value.openingSubmissionRows.size)
        }

        assertOpeningHistoryStartsAtLatest()
        compose.runOnIdle { assertTrue(controller.state.value.openingSubmissionRows.isEmpty()) }
        timeline().performScrollToNode(hasText("打开期间发送的消息"))
        compose.onAllNodesWithText("打开期间发送的消息").assertCountEquals(1)
        compose.onNodeWithText("打开期间发送的消息").assertIsDisplayed()
    }

    fun assertFollowLatestPreservesReadingPosition() {
        openBubble()
        compose.runOnIdle { releaseOlderPage.complete(Unit) }
        compose.onNodeWithText("最新历史回复").assertIsDisplayed()
        publishReply("live-one", "第一条实时回复", 310)
        compose.onNodeWithText("第一条实时回复").assertIsDisplayed()

        timeline().performTouchInput { swipeDown(durationMillis = 450) }
        compose.onNodeWithText("第一条实时回复").assertIsNotDisplayed()
        val readingPosition = verticalScrollPosition()
        publishReply("live-two", "暂停期间的实时回复", 320)
        compose.onNodeWithText("暂停期间的实时回复").assertIsNotDisplayed()
        assertEquals(readingPosition, verticalScrollPosition(), 0.001f)

        timeline().performScrollToNode(hasText("暂停期间的实时回复"))
        compose.onNodeWithText("暂停期间的实时回复").assertIsDisplayed()
        // 滚到文字可见时仍可能有复制按钮和底部间距，继续滑至真实列表末端后恢复跟随。
        timeline().performTouchInput { swipeUp(durationMillis = 450) }
        publishReply("live-three", "恢复跟随后收到的回复", 330)
        compose.onNodeWithText("恢复跟随后收到的回复").assertIsDisplayed()
    }

    private fun assertOpeningHistoryStartsAtLatest() {
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { releaseOlderPage.complete(Unit) }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("最新历史回复").assertIsDisplayed()
            compose.onNodeWithText("最早的历史消息").assertIsNotDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun timeline() = compose.onNodeWithTag("chat-timeline")

    private fun verticalScrollPosition() =
        timeline().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

    private fun publishReply(id: String, text: String, timestamp: Long) {
        compose.runOnIdle {
            assertTrue(events.tryEmit(VerifiedConversationEvent.TimelineUpsert(
                eventId = id, occurredAt = timestamp, revision = 1,
                message = message(id, text, timestamp, "assistant"),
            )))
        }
    }

    private fun openBubble(): WorkbenchController {
        val history = (1..30).map { index ->
            val text = if (index == 1) "最早的历史消息" else "历史消息 $index"
            message("history-$index", text, index * 6L, "user")
        }
        val latest = message("latest", "最新历史回复", 300, "assistant")
        val repository = object : ConversationRepository {
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
                ConversationPage(emptyList(), null)
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
                if (page.cursor == null) return TimelinePage(listOf(latest), "older")
                releaseOlderPage.await()
                return TimelinePage(history, null)
            }
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
                error("此测试只打开现有会话")
            override suspend fun submitMessage(message: OutgoingMessage) =
                MessageAcceptance("submitted", message.clientMessageId.value)
            override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun cancelGeneration(generationId: String, requestId: String) =
                CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        }
        val controller = WorkbenchController(
            scope, repository,
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            { ConversationScope("profile", "gateway", "account", "installation") },
            clock = { 80L },
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, 450.dp)) {
                    BubbleChat(
                        controller, status = null,
                        pickers = ConversationAttachmentPickers({}, {}, {}, { false }, {}),
                        modifier = Modifier, onClose = {}, onLogout = {}, settings = { _, _, _ -> },
                    )
                }
            }
        }
        compose.runOnIdle { controller.openThread("thread") }
        return controller
    }

    private fun message(id: String, text: String, timestamp: Long, sender: String) = TimelineMessage(
        id = id,
        sender = sender,
        parts = listOf(MessagePart.Text(text)),
        timestamp = timestamp,
        conversationId = ConversationId("thread"),
    )
}
