package com.openandroidintelligence.conversation.workbench

import androidx.compose.ui.Modifier
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.composer.ComposerEffortOption
import com.openandroidintelligence.conversation.composer.ComposerModelOption
import com.openandroidintelligence.conversation.composer.ComposerModelSelectorState
import com.openandroidintelligence.conversation.composer.UnifiedComposerTags
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.components.noticeText
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.LocalWindowMaxWidth
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class WorkbenchLayoutRegressionTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @After fun close() { scope.cancel() }

    @Test fun firstDraftHasAnEnabledSendButtonWithoutAnExistingThread() {
        val controller = WorkbenchController(scope, EmptyGateway(), object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }, { ConversationScope("p", "g", "a", "i") })
        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {})
            }
        }
        compose.runOnIdle { controller.editDraft("1111") }
        compose.onNodeWithContentDescription("发送").assertIsEnabled()
    }

    @Test fun initializingBlankPageDoesNotClaimThatApprovalCardsAreUnsupported() {
        val controller = WorkbenchController(scope, EmptyGateway(), object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }, { ConversationScope("p", "g", "a", "i") }, allowSending = false, restoreLastThread = false)
        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {},
                    connectionHealth = StreamHealth.CONNECTING)
            }
        }
        compose.onNodeWithText("有什么想聊的？").assertIsDisplayed()
        compose.onNodeWithText("正在连接…", substring = true).assertIsDisplayed()
        compose.onNodeWithText("该网关不支持审批卡片，请用 /approve 文本命令回复。").assertDoesNotExist()
        // 空白草稿下右侧为单一动态主按钮（语音输入），不再永久挂载禁用发送按钮
        compose.onNodeWithContentDescription("语音输入").assertIsDisplayed()
        compose.onNodeWithContentDescription("发送").assertDoesNotExist()
        // 填入草稿后切换为发送按钮，且在 allowSending = false 时保持禁用
        compose.runOnIdle { controller.editDraft("待发送测试") }
        compose.onNodeWithContentDescription("发送").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test fun liveCorePreservesNativeConnectionFailuresAndNormalIdleInTheTopBar() {
        verifyLiveCoreAndNativeDisplay(1f)
    }

    @Test fun largeFontUsesTheSameCoreAndNativeConnectionDisplay() {
        verifyLiveCoreAndNativeDisplay(1.8f)
    }

    private fun verifyLiveCoreAndNativeDisplay(fontScale: Float) {
        val nativeHealth = MutableStateFlow(StreamHealth.IDLE)
        var coreHealth by mutableStateOf<StreamHealth?>(StreamHealth.LIVE)
        val controller = WorkbenchController(scope, EmptyGateway(), object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }, { ConversationScope("p", "g", "a", "i") }, streamHealthSource = object : StreamHealthSource {
            override val streamHealth = nativeHealth
        })
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                MaterialTheme {
                    WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {},
                        connectionHealth = coreHealth)
                }
            }
        }
        listOf(
            StreamHealth.IDLE to "已连接",
            StreamHealth.CONNECTING to "正在连接…",
            StreamHealth.LIVE to "已连接",
            StreamHealth.RECONNECTING to "重连中…",
            StreamHealth.FAILED to "通道已断开",
            StreamHealth.LIVE to "已连接",
            StreamHealth.IDLE to "已连接",
        ).forEach { (health, label) ->
            compose.runOnIdle { nativeHealth.value = health }
            compose.onNodeWithText("gateway · $label").assertIsDisplayed()
        }
        listOf(
            StreamHealth.CONNECTING to "正在连接…",
            StreamHealth.RECONNECTING to "重连中…",
            StreamHealth.FAILED to "通道已断开",
        ).forEach { (health, label) ->
            compose.runOnIdle { coreHealth = health; nativeHealth.value = StreamHealth.LIVE }
            compose.onNodeWithText("gateway · $label").assertIsDisplayed()
        }
        compose.runOnIdle { coreHealth = null; nativeHealth.value = StreamHealth.IDLE }
        compose.onNodeWithText("gateway · 实时通道未建立").assertIsDisplayed()
        compose.runOnIdle { coreHealth = StreamHealth.LIVE }
        compose.onNodeWithText("gateway · 已连接").assertIsDisplayed()
        compose.runOnIdle { assertEquals("展示合成不能改变原生流真值", StreamHealth.IDLE, controller.state.value.streamHealth) }
        compose.onNodeWithContentDescription("打开会话抽屉").performClick()
        compose.onNodeWithText("在线").assertIsDisplayed()
        compose.runOnIdle { nativeHealth.value = StreamHealth.RECONNECTING }
        compose.onNodeWithText("重连中…").assertIsDisplayed()
    }

    @Test fun searchFieldGrowsWithFontScaleInsteadOfClippingItsPlaceholder() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.5f)) {
                MaterialTheme {
                    Box(Modifier.size(320.dp, 640.dp)) {
                        ThreadDrawer("gateway", Loadable.Empty, null, {}, {}, {}, {}, {}, onLogout = {})
                    }
                }
            }
        }
        val placeholderHeight = compose.onNodeWithText("搜索会话…", useUnmergedTree = true).textLayoutHeight()
        val field = compose.onNode(hasSetTextAction(), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "搜索框必须容纳完整占位文字：字段高 ${field.height}px，文字高 ${placeholderHeight}px",
            field.height >= placeholderHeight,
        )
        // 旧实现把高度写死为 44dp，比 Material 文本字段的最小高度（56dp）还小，
        // 装饰区内边距被压缩后占位文字就会被裁掉。
        val materialMinimum = with(compose.density) { OutlinedTextFieldDefaults.MinHeight.roundToPx() }
        assertTrue(
            "搜索框不能低于 Material 文本字段最小高度：字段高 ${field.height}px，最小值 ${materialMinimum}px",
            field.height >= materialMinimum,
        )
    }

    @Test
    fun settingsEntryRemainsVisibleInFooterEvenWithManyThreads() {
        val manyThreads = (1..30).map { i ->
            ConversationSummary(ConversationId("id_$i"), "历史会话 $i", 1000L + i)
        }
        var settingsOpened = false
        var drawerClosed = false
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(320.dp, 480.dp)) {
                    ThreadDrawer(
                        gatewayLabel = "user@test",
                        threads = Loadable.Ready(manyThreads),
                        activeThreadId = null,
                        onOpenThread = {},
                        onCreateThread = {},
                        onRefresh = {},
                        onOpenSettings = { settingsOpened = true },
                        onCloseDrawer = { drawerClosed = true },
                        onLogout = {},
                    )
                }
            }
        }

        // 即使有 30 条会话撑满列表，固定页脚中的「设置」也必须常驻可见，无需滚动
        val settingsNode = compose.onNodeWithText("设置")
        settingsNode.assertIsDisplayed()
        settingsNode.performClick()
        assertTrue("点击设置项必须触发 onOpenSettings", settingsOpened)
        assertFalse("切换到设置时不能关闭并重新打开抽屉", drawerClosed)

        // 抽屉页脚重构后已移除退出登录与附件库，仅保留右侧设置常驻可见
        compose.onNodeWithText("退出登录").assertDoesNotExist()
        compose.onNodeWithText("附件库").assertDoesNotExist()
    }

    @Test
    fun phoneSwitchesToSettingsWithoutClosingAndVerticalScrollDoesNotDismiss() {
        val controller = sidebarController()
        var settingsOpen by mutableStateOf(false)
        val settingsChanges = mutableListOf<Boolean>()
        var mainMounts = 0
        var mainDisposals = 0
        var scrollStateHolder: ScrollState? = null
        compose.setContent {
            MaterialTheme {
                SidebarWorkbench(controller, settingsOpen, {
                    settingsChanges += it
                    settingsOpen = it
                }, header = {
                    DisposableEffect(Unit) {
                        mainMounts++
                        onDispose { mainDisposals++ }
                    }
                }, onScrollState = { scrollStateHolder = it })
            }
        }

        compose.onNodeWithContentDescription("打开会话抽屉").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("设置") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue("点击后设置应保持打开；状态变化：$settingsChanges", settingsOpen)
        }
        // 手机端全屏展示：设置面板宽度应占满整个可用屏幕宽度（411dp），不再是 320dp 侧栏
        compose.onNodeWithTag("sidebar-test-panel").assertWidthIsEqualTo(411.dp)
        compose.onNodeWithText("测试设置面板").assertIsDisplayed()
        val scrollState = scrollStateHolder ?: error("ScrollState must be captured")
        repeat(3) {
            compose.runOnIdle {
                runBlocking {
                    scrollState.scrollTo(scrollState.maxValue)
                    scrollState.scrollTo(0)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("测试设置面板").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue("纵向滚动不能关闭设置", settingsOpen)
            assertEquals("设置切换不能重建右侧内容", 1, mainMounts)
            assertEquals("设置切换不能销毁右侧内容", 0, mainDisposals)
        }

        compose.onNode(hasText("返回会话") and hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.onNode(hasText("设置") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("退出登录").assertDoesNotExist()
        compose.onNodeWithText("附件库").assertDoesNotExist()
        compose.runOnIdle { assertFalse("返回会话列表时应退出设置", settingsOpen) }
    }

    @Test
    fun phoneSettingsSemanticsActionKeepsDrawerOpen() {
        val controller = sidebarController()
        var settingsOpen by mutableStateOf(false)
        val settingsChanges = mutableListOf<Boolean>()
        compose.setContent {
            MaterialTheme {
                SidebarWorkbench(controller, settingsOpen, {
                    settingsChanges += it
                    settingsOpen = it
                })
            }
        }

        compose.onNodeWithContentDescription("打开会话抽屉").performClick()
        compose.onNodeWithText("设置").performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.runOnIdle {
            assertTrue("语义点击后设置应保持打开；状态变化：$settingsChanges", settingsOpen)
        }
        compose.onNodeWithTag("sidebar-test-panel").assertWidthIsEqualTo(411.dp)
        compose.onNodeWithText("测试设置面板").assertIsDisplayed()
    }

    @Test
    fun phoneFullscreenSettingsCoversWholeWindowWithoutResidualConversation() {
        val controller = sidebarController()
        var settingsOpen by mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                SidebarWorkbench(
                    controller,
                    settingsOpen,
                    { settingsOpen = it },
                )
            }
        }
        compose.onNodeWithContentDescription("打开会话抽屉").performClick()
        compose.onNode(hasText("设置") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.waitForIdle()

        // 手机端全屏设置：宽度必须为 411dp（全部窗口宽度），占满屏幕
        compose.onNodeWithTag("sidebar-test-panel").assertWidthIsEqualTo(411.dp)
        // 验证设置容器存在且为全屏容器
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertWidthIsEqualTo(411.dp)
        // 返回后退出
        compose.onNode(hasText("返回会话") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.waitForIdle()
        compose.runOnIdle { assertFalse(settingsOpen) }
    }

    @Test
    fun phoneHorizontalDismissClosesSettingsAndSynchronizesItsState() {
        val controller = sidebarController()
        var settingsOpen by mutableStateOf(false)
        compose.setContent {
            MaterialTheme { SidebarWorkbench(controller, settingsOpen, { settingsOpen = it }) }
        }

        compose.onNodeWithContentDescription("打开会话抽屉").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("设置") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.waitForIdle()
        // 点击返回会话退出设置
        compose.onNode(hasText("返回会话") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.runOnIdle { assertFalse("关闭设置后状态也必须关闭", settingsOpen) }
        compose.onNodeWithContentDescription("打开会话抽屉").assertIsDisplayed()
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "w1200dp-h900dp-160dpi")
    fun wideSettingsReplaces320dpSidebarWithoutRebuildingMainContent() {
        val controller = sidebarController()
        var settingsOpen by mutableStateOf(false)
        var mainMounts = 0
        var mainDisposals = 0
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(1000.dp, 800.dp)) {
                    SidebarWorkbench(controller, settingsOpen, { settingsOpen = it }, header = {
                        DisposableEffect(Unit) {
                            mainMounts++
                            onDispose { mainDisposals++ }
                        }
                        Box(Modifier.fillMaxWidth().height(8.dp).testTag("main-content-marker"))
                    })
                }
            }
        }
        compose.runOnIdle { controller.editDraft("保留的草稿") }
        val before = compose.onNodeWithTag("main-content-marker").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("设置").performClick()
        compose.onNodeWithTag("sidebar-test-panel").assertWidthIsEqualTo(320.dp)
        val after = compose.onNodeWithTag("main-content-marker").fetchSemanticsNode().boundsInRoot
        assertEquals("设置不能改变右侧位置", before.left, after.left, 1f)
        assertEquals("设置不能改变右侧宽度", before.width, after.width, 1f)
        compose.runOnIdle {
            assertEquals("保留的草稿", controller.state.value.draft)
            assertEquals("设置切换不能重建会话内容", 1, mainMounts)
            assertEquals("设置切换不能销毁会话内容", 0, mainDisposals)
        }
        compose.onNodeWithText("返回会话").performClick()
        compose.onNode(hasText("设置") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("退出登录").assertDoesNotExist()
        compose.onNodeWithText("附件库").assertDoesNotExist()
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "w1200dp-h900dp-160dpi")
    fun settingsSubpageAndDraftSurviveWindowBreakpointChanges() {
        val controller = sidebarController()
        var settingsOpen by mutableStateOf(false)
        var windowWidth by mutableStateOf(411.dp)
        var mainMounts = 0
        var mainDisposals = 0
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(windowWidth, 800.dp)) {
                    SidebarWorkbench(controller, settingsOpen, { settingsOpen = it }, header = {
                        DisposableEffect(Unit) {
                            mainMounts++
                            onDispose { mainDisposals++ }
                        }
                    })
                }
            }
        }
        compose.runOnIdle { controller.editDraft("跨断点保留") }
        compose.onNodeWithContentDescription("打开会话抽屉").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("设置") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.waitForIdle()
        compose.onNode(hasText("进入设置子页") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.waitForIdle()
        compose.onNodeWithText("设置子页状态").assertIsDisplayed()

        for (width in listOf(1000.dp, 411.dp, 1000.dp, 411.dp)) {
            compose.runOnIdle { windowWidth = width }
            compose.onNodeWithTag("sidebar-test-panel").assertWidthIsEqualTo(if (width >= 840.dp) 320.dp else width)
            compose.onNodeWithText("设置子页状态").assertIsDisplayed()
        }
        compose.onNodeWithText("返回会话").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("设置") and hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.onNodeWithText("设置子页状态").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue("跨断点不能关闭设置", settingsOpen)
            assertEquals("跨断点保留", controller.state.value.draft)
            assertEquals("跨断点不能重建会话内容", 1, mainMounts)
            assertEquals("跨断点不能销毁会话内容", 0, mainDisposals)
        }
    }

    @Test fun failedSendExplainsItselfInsteadOfShowingABareErrorCode() {
        val readable = noticeText("SEND_FAILED:MASTER_KEY_UNAVAILABLE")
        assertTrue("失败提示必须给出可操作说明：$readable", readable.contains("主密钥") && !readable.contains("MASTER_KEY_UNAVAILABLE"))
        assertTrue(noticeText("STEERING_UNAVAILABLE:CAPABILITY").contains("草稿已保留"))
        assertTrue(noticeText("STEERING_UNAVAILABLE:ATTACHMENTS").contains("只接受文本"))
        assertTrue(noticeText("STEERED:CURRENT_TURN").contains("已交给 Agent"))
        assertEquals("已创建新对话", noticeText("已创建新对话"))
    }

    @Test fun remote401ShowsOneCopyableErrorAndRetiresThinking() {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 16)
        var clientId: ClientMessageId? = null
        val thread = ConversationId("conv_failure")
        val gateway = object : ConversationRepository by EmptyGateway() {
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
                Conversation(thread, "", 0)
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
                clientId = message.clientMessageId
                return MessageAcceptance("user", message.clientMessageId.value, "gen_failure")
            }
            override suspend fun submitMessage(conversationId: String, message: OutgoingMessage) = submitMessage(message)
            override fun observeEvents(scope: ConversationScope) = eventFlow
        }
        val controller = WorkbenchController(scope, gateway, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }, { ConversationScope("p", "g", "a", "i") })
        compose.setContent { MaterialTheme { WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {}) } }
        compose.runOnIdle { controller.editDraft("请求"); controller.sendDraft() }
        compose.onNodeWithText("正在思考").assertIsDisplayed()

        val failure = ConversationFailure(ConversationFailureOrigin.REMOTE, "401", "Provider HTTP 401", details = "第一行\n第二行 timeout")
        compose.runOnIdle {
            assertTrue(eventFlow.tryEmit(VerifiedConversationEvent.MessageStatus("failed", 1, thread, "user", requireNotNull(clientId),
                AgentMessageStatus.FAILED, 2, AgentMessageErrorCode.AGENT_REQUEST_FAILED, "gen_failure", failure)))
        }
        compose.onNodeWithText("正在思考").assertDoesNotExist()
        compose.onAllNodesWithText("Provider HTTP 401").assertCountEquals(1)
        compose.onNodeWithText("AGENT_MESSAGE_FAILED", substring = true).assertDoesNotExist()
        compose.onNodeWithText("检查连接", substring = true).assertDoesNotExist()
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val copy = context.getString(com.openandroidintelligence.ui.resources.R.string.conv_failure_copy)
        val details = context.getString(com.openandroidintelligence.ui.resources.R.string.conv_failure_details)
        val full = "Provider HTTP 401\n\n第一行\n第二行 timeout\n\n401"
        compose.onNodeWithText(copy).performClick()
        compose.runOnIdle {
            val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
            assertEquals(full, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
        compose.onNodeWithText(details).performClick()
        compose.onNodeWithTag("conversation-failure-full-text").assertTextEquals(full)
        controller.close()
    }

    @Test
    fun thinkingIndicatorRendersWhenThinkingAndDisappearsWhenStreamingDeltaArrives() {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 16)
        val gateway = object : ConversationRepository {
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
                Conversation(ConversationId("conv_streaming"), "", 0)
            override suspend fun submitMessage(message: OutgoingMessage) =
                MessageAcceptance("msg_user_1", message.clientMessageId.value)
            override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun cancelGeneration(generationId: String, requestId: String) =
                CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        }
        val controller = WorkbenchController(
            scope,
            gateway,
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            { ConversationScope("p", "g", "a", "i") },
        )

        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {})
            }
        }

        // Welcome screen is displayed initially, no thinking indicator
        compose.onNodeWithText("有什么想聊的？").assertIsDisplayed()
        compose.onNodeWithText("正在思考").assertDoesNotExist()

        // Send a draft to enter QUEUED generation state
        compose.runOnIdle {
            controller.editDraft("你好")
            controller.sendDraft()
        }

        // Thinking indicator must be displayed while QUEUED/RUNNING and no assistant streaming yet
        compose.onNodeWithText("正在思考").assertIsDisplayed()
        compose.onAllNodesWithText("你好").onFirst().assertIsDisplayed()

        // Assistant streaming delta arrives
        compose.runOnIdle {
            eventFlow.tryEmit(
                VerifiedConversationEvent.TimelineUpsert(
                    eventId = "evt_1",
                    occurredAt = 1000L,
                    revision = 1L,
                    message = TimelineMessage(
                        id = "msg_asst_1",
                        sender = "assistant",
                        parts = listOf(MessagePart.Text("助理正在回答中")),
                        timestamp = 1000L,
                        state = "STREAMING",
                        conversationId = ConversationId("conv_streaming"),
                    ),
                ),
            )
        }

        // Thinking indicator disappears, streaming indicator and streaming text appear
        compose.onNodeWithText("正在思考").assertDoesNotExist()
        compose.onNodeWithText("正在输出…").assertIsDisplayed()
        compose.onNodeWithText("助理正在回答中", substring = true).assertIsDisplayed()

        // Final completion event arrives
        compose.runOnIdle {
            eventFlow.tryEmit(
                VerifiedConversationEvent.TimelineUpsert(
                    eventId = "evt_2",
                    occurredAt = 1010L,
                    revision = 2L,
                    message = TimelineMessage(
                        id = "msg_asst_1",
                        sender = "assistant",
                        parts = listOf(MessagePart.Text("助理正在回答中，回答完毕。")),
                        timestamp = 1000L,
                        state = "CONFIRMED",
                        conversationId = ConversationId("conv_streaming"),
                    ),
                ),
            )
        }

        // Thinking indicator remains absent, streaming tag is gone, complete message is displayed
        compose.onNodeWithText("正在思考").assertDoesNotExist()
        compose.onNodeWithText("正在输出…").assertDoesNotExist()
        compose.onNodeWithText("助理正在回答中，回答完毕。", substring = true).assertIsDisplayed()
    }

    @Test
    fun thinkingIndicatorDisappearsWhenGenerationIsStopped() {
        var cancellationCalls = 0
        val gateway = object : ConversationRepository, GenerationTracker {
            override val generationId = kotlinx.coroutines.flow.MutableStateFlow<String?>("gen_stop")
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
                Conversation(ConversationId("conv_stop"), "", 0)
            override suspend fun submitMessage(message: OutgoingMessage) =
                MessageAcceptance("msg_user_1", message.clientMessageId.value)
            override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult {
                assertEquals("gen_stop", generationId)
                cancellationCalls++
                this.generationId.value = null
                return CancelGenerationResult(CancelGenerationOutcome.CANCELLED)
            }
        }
        val controller = WorkbenchController(
            scope,
            gateway,
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            { ConversationScope("p", "g", "a", "i") },
        )

        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {})
            }
        }

        compose.runOnIdle {
            controller.editDraft("正在提问")
            controller.sendDraft()
        }
        compose.onNodeWithText("正在思考").assertIsDisplayed()

        compose.runOnIdle {
            controller.stopGeneration()
        }
        compose.runOnIdle {
            assertEquals(1, cancellationCalls)
            assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        }
        compose.onNodeWithText("正在思考").assertDoesNotExist()
    }

    /**
     * 顶栏动作收敛后，「重命名对话」从独立图标移进「更多操作」菜单：契约不变——
     * 只有存在活动线程时才可用，点击后打开重命名对话框。这里按菜单契约断言。
     */
    @Test
    fun renameEntryIsEnabledInOverflowOnlyWhenAnActiveThreadExists() {
        val gateway = object : ConversationRepository {
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
                ConversationPage(emptyList(), null)
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
                Conversation(ConversationId("conv_rename"), "原始标题", 0)
            override suspend fun submitMessage(message: OutgoingMessage) = MessageAcceptance("msg_test", message.clientMessageId.value)
            override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
            override suspend fun updateTitle(conversationId: String, title: String): Boolean = true
        }
        val controller = WorkbenchController(
            scope,
            gateway,
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            { ConversationScope("p", "g", "a", "i") },
        )

        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {})
            }
        }

        // 没有活动线程时菜单项存在但不可用：动作在，语义明确，不假装能改。
        compose.onNodeWithContentDescription("更多操作").performClick()
        compose.onNodeWithText("重命名对话").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("浮动助理").assertDoesNotExist()
        compose.onNodeWithContentDescription("更多操作").performClick()

        // 打开会话。
        compose.runOnIdle {
            controller.openThread("conv_rename")
        }

        // 有活动线程后同一个菜单项变为可用，点击即打开重命名对话框。
        compose.onNodeWithContentDescription("更多操作").performClick()
        compose.onNodeWithText("重命名对话").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("浮动助理").assertDoesNotExist()
    }

    @Test
    // 附件库使用独立弹层窗口，点击坐标需要原生图形模式，与附件选择回归保持一致。
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun overflowKeepsAttachmentLibraryAndSettingsActionsWithoutFloatingAssistant() {
        val controller = sidebarController()
        var settingsOpened = false
        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(controller, "gateway", { settingsOpened = true }, {}, {}, {}, {}, onLogout = {})
            }
        }

        compose.onNodeWithContentDescription("更多操作").performClick()
        compose.onNodeWithText("浮动助理").assertDoesNotExist()
        compose.onNode(hasText("设置") and hasAnyAncestor(isPopup())).assertIsDisplayed().assertIsEnabled()
        compose.onNode(hasText("附件库") and hasAnyAncestor(isPopup())).assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithText("还没有选择附件").assertIsDisplayed()
        compose.onNodeWithContentDescription("关闭附件库").performClick()
        compose.onNodeWithContentDescription("关闭附件库").assertDoesNotExist()

        compose.onNodeWithContentDescription("更多操作").performClick()
        compose.onNode(hasText("设置") and hasAnyAncestor(isPopup())).performClick()
        compose.runOnIdle { assertTrue(settingsOpened) }
    }

    private fun sidebarController(): WorkbenchController = WorkbenchController(
        scope,
        EmptyGateway(),
        object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        { ConversationScope("p", "g", "a", "i") },
    )

    @Composable
    private fun SidebarWorkbench(
        controller: WorkbenchController,
        settingsOpen: Boolean,
        onSettingsChange: (Boolean) -> Unit,
        header: @Composable () -> Unit = {},
        onPanelPosition: (Float) -> Unit = {},
        onScrollState: ((ScrollState) -> Unit)? = null,
    ) {
        WorkbenchScreen(
            controller = controller,
            gatewayLabel = "gateway",
            onOpenSettings = { onSettingsChange(true) },
            onPickCamera = {},
            onPickGallery = {},
            onPickDocument = {},
            onVoiceInput = {},
            onLogout = {},
            header = header,
            settingsOpen = settingsOpen,
            onSettingsOpenChange = onSettingsChange,
            settingsPanel = { onClose -> SidebarSettingsFixture(onClose, onPanelPosition, onScrollState) },
        )
    }

    @Composable
    private fun SidebarSettingsFixture(
        onClose: () -> Unit,
        onPanelPosition: (Float) -> Unit,
        onScrollState: ((ScrollState) -> Unit)? = null,
    ) {
        var subpageOpen by rememberSaveable { mutableStateOf(false) }
        val scrollState = rememberScrollState()
        LaunchedEffect(scrollState) { onScrollState?.invoke(scrollState) }
        Column(
            Modifier.fillMaxSize().testTag("sidebar-test-panel")
                .onGloballyPositioned { onPanelPosition(it.positionInRoot().x) },
        ) {
            Text("测试设置面板")
            if (subpageOpen) {
                Text("设置子页状态")
            } else {
                TextButton(onClick = { subpageOpen = true }) { Text("进入设置子页") }
            }
            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .testTag("sidebar-test-scroll")
                    .verticalScroll(scrollState),
            ) {
                repeat(40) { Text("设置条目 $it") }
            }
            TextButton(onClick = onClose) { Text("返回会话") }
        }
    }

    private fun SemanticsNodeInteraction.textLayoutHeight(): Int {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().size.height
    }

    private class EmptyGateway : ConversationRepository {
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = Conversation(ConversationId("conv_test"), "", 0)
        override suspend fun submitMessage(message: OutgoingMessage) = MessageAcceptance("msg_test", message.clientMessageId.value)
        override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }

    @Test
    fun workbenchRespectsOwnNarrowConstraintsAndPreservesStateAcrossOverrideToggle() {
        val controller = sidebarController()
        var widthOverride by mutableStateOf<androidx.compose.ui.unit.Dp?>(null)
        compose.setContent {
            MaterialTheme {
                // 外层故意提供宽屏 LocalWindowMaxWidth，但自身容器仅 411dp 且未传入 availableWidthOverride
                CompositionLocalProvider(LocalWindowMaxWidth provides 1000.dp) {
                    Box(Modifier.size(411.dp, 800.dp)) {
                        WorkbenchScreen(
                            controller = controller,
                            gatewayLabel = "gateway",
                            onOpenSettings = {},
                            onPickCamera = {},
                            onPickGallery = {},
                            onPickDocument = {},
                            onVoiceInput = {},
                            onLogout = {},
                            settingsOpen = true,
                            onSettingsOpenChange = {},
                            settingsPanel = { onClose -> SidebarSettingsFixture(onClose, {}) },
                            availableWidthOverride = widthOverride,
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        // 未传 override 时应按自身 411dp 渲染手机全屏设置覆盖层，不得被外层 1000.dp 误切为宽屏侧栏
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertIsDisplayed()

        // 切入设置子页后动态切换 availableWidthOverride，设置子页状态不得重置丢失
        compose.onNodeWithText("进入设置子页").performClick()
        compose.onNodeWithText("设置子页状态").assertIsDisplayed()

        compose.runOnIdle { widthOverride = 411.dp }
        compose.waitForIdle()
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertIsDisplayed()
        compose.onNodeWithText("设置子页状态").assertIsDisplayed()

        compose.runOnIdle { widthOverride = null }
        compose.waitForIdle()
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertIsDisplayed()
        compose.onNodeWithText("设置子页状态").assertIsDisplayed()
    }

    @Test
    fun transportRouteDisplaysRealRouteAndFallsBackCleanlyInTopBarAndDrawer() {
        val controller = sidebarController()
        var route by mutableStateOf<RemoteTransportRoute?>(RemoteTransportRoute.LAN)
        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(
                    controller = controller,
                    gatewayLabel = "gateway",
                    onOpenSettings = {},
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = {},
                    onLogout = {},
                    connectionHealth = StreamHealth.LIVE,
                    transportRoute = route,
                )
            }
        }

        // 顶栏依次展示 LAN / P2P / TURN / Relay，null 时回退“已连接”
        listOf(
            RemoteTransportRoute.LAN to "LAN",
            RemoteTransportRoute.P2P to "P2P",
            RemoteTransportRoute.TURN to "TURN",
            RemoteTransportRoute.RELAY to "Relay",
            null to "已连接",
        ).forEach { (nextRoute, expectedLabel) ->
            compose.runOnIdle { route = nextRoute }
            compose.onNodeWithText("gateway · $expectedLabel").assertIsDisplayed()
        }

        // 打开抽屉校验真实连接方式与兜底“在线”
        compose.onNodeWithContentDescription("打开会话抽屉").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("在线").assertIsDisplayed()
        listOf(
            RemoteTransportRoute.LAN to "LAN",
            RemoteTransportRoute.P2P to "P2P",
            RemoteTransportRoute.TURN to "TURN",
            RemoteTransportRoute.RELAY to "Relay",
        ).forEach { (nextRoute, expectedLabel) ->
            compose.runOnIdle { route = nextRoute }
            compose.onNodeWithText(expectedLabel).assertIsDisplayed()
        }
        compose.runOnIdle { route = null }
        compose.onNodeWithText("在线").assertIsDisplayed()
        controller.close()
    }

    @Test
    fun modelSelectorMountsInExpandedComposerAndPendingBatchStripIsRemoved() {
        val selectedModels = mutableListOf<String>()
        val selectedEfforts = mutableListOf<String>()
        val submitGate = CompletableDeferred<Unit>()
        val heldGateway = object : ConversationRepository by EmptyGateway() {
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
                submitGate.await()
                return MessageAcceptance("msg_srv", message.clientMessageId.value)
            }
            override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance =
                submitMessage(message)
            override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance {
                submitGate.await()
                return BatchAcceptance(batch.batchId)
            }
        }
        val controller = WorkbenchController(
            scope = scope,
            repository = heldGateway,
            catalogRepository = object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            scopeFactory = { ConversationScope("p", "g", "a", "i") },
            debouncePolicy = DebouncePolicy(delay = kotlin.time.Duration.parse("3s")),
        )
        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(
                    controller = controller,
                    gatewayLabel = "gateway",
                    onOpenSettings = {},
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = {},
                    onLogout = {},
                    modelSelector = ComposerModelSelectorState(
                        currentModelLabel = "GPT-5.4",
                        models = listOf(
                            ComposerModelOption("gpt-5.4", "GPT-5.4"),
                            ComposerModelOption("o4-mini", "o4-mini"),
                        ),
                        currentEffortLabel = "高",
                        efforts = listOf(
                            ComposerEffortOption("medium", "中"),
                            ComposerEffortOption("high", "高"),
                        ),
                        onSelectModel = { selectedModels += it },
                        onSelectEffort = { selectedEfforts += it },
                    ),
                )
            }
        }

        // 防抖收集批次时保留 pendingBatch 逻辑，但不再渲染“等待合并”提示条
        compose.runOnIdle { controller.openThread("conv_batch") }
        compose.waitForIdle()
        compose.runOnIdle {
            controller.editDraft("第一句")
            controller.sendDraft()
        }
        compose.waitForIdle()
        assertTrue("核心防抖批次收集应保持工作", controller.state.value.pendingBatch.isNotEmpty())
        compose.onNodeWithText("条待合并", substring = true).assertDoesNotExist()
        compose.onNodeWithText("等待合并", substring = true).assertDoesNotExist()

        // 获焦展开底部输入栏后，模型与思考强度选择器挂载于底部工具栏并响应切换
        compose.onNodeWithTag("chat-composer-input").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("o4-mini").assertIsDisplayed().performClick()
        assertEquals(listOf("o4-mini"), selectedModels)

        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("中").assertIsDisplayed().performClick()
        assertEquals(listOf("medium"), selectedEfforts)
        submitGate.cancel()
        controller.close()
    }

    @Test
    fun quickControlBarMountsAboveComposerWithoutObstructingSlashCommandMenu() {
        val controller = WorkbenchController(
            scope = scope,
            repository = EmptyGateway(),
            catalogRepository = object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(
                        CatalogVersion("v1"),
                        listOf(
                            AgentCommand("help", "查看帮助", ""),
                            AgentCommand("new", "新建会话", ""),
                        ),
                    )
            },
            scopeFactory = { ConversationScope("p", "g", "a", "i") },
        )
        val quickState = SessionQuickControlUiState(
            snapshot = SessionQuickControlSnapshot(
                tasks = listOf(
                    SessionTaskItem("t1", "编译检查", SessionTaskStatus.IN_PROGRESS),
                    SessionTaskItem("t2", "单元测试", SessionTaskStatus.PENDING),
                ),
                jobs = listOf(
                    BackgroundJobItem(id = "j1", label = "gradle test", status = BackgroundJobStatus.RUNNING),
                ),
                permission = SessionPermissionState(
                    supported = true,
                    currentPreset = "ask",
                    options = listOf(
                        PermissionPresetOption("ask", "每次询问"),
                        PermissionPresetOption("auto", "自动批准"),
                    ),
                ),
            ),
        )
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(411.dp, 891.dp)) {
                    WorkbenchScreen(
                        controller = controller,
                        gatewayLabel = "gateway",
                        onOpenSettings = {},
                        onPickCamera = {},
                        onPickGallery = {},
                        onPickDocument = {},
                        onVoiceInput = {},
                        onLogout = {},
                        quickControlState = quickState,
                    )
                }
            }
        }

        compose.runOnIdle {
            controller.openThread("conv_quick")
            controller.editDraft("/")
        }
        compose.waitForIdle()

        val quickBarBounds = compose.onNodeWithTag(SessionQuickControlTags.BAR)
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val commandItemBounds = compose.onNodeWithText("/help")
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val composerBounds = compose.onNodeWithTag("chat-composer-input")
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot

        assertTrue(
            "快捷状态栏应位于输入框上方：quickBottom=${quickBarBounds.bottom}, composerTop=${composerBounds.top}",
            quickBarBounds.bottom <= composerBounds.top + 2f,
        )
        assertTrue(
            "斜杠命令浮层应位于快捷状态栏上方且不被遮挡：commandBottom=${commandItemBounds.bottom}, quickTop=${quickBarBounds.top}",
            commandItemBounds.bottom <= quickBarBounds.top + 2f,
        )
        controller.close()
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun turnFileChangesUpdatedEventConvergesProvisionalGenerationOpensDiffAndIsolatesThreads() {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 32)
        val convA = ConversationId("conv_diff_a")
        val convB = ConversationId("conv_diff_b")
        val gateway = object : ConversationRepository by EmptyGateway() {
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
                ConversationPage(
                    listOf(
                        ConversationSummary(convA, "会话 A", 2000L),
                        ConversationSummary(convB, "会话 B", 1000L),
                    ),
                    null,
                )
            override fun observeEvents(scope: ConversationScope) = eventFlow
        }
        val controller = WorkbenchController(
            scope = scope,
            repository = gateway,
            catalogRepository = object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            scopeFactory = { ConversationScope("p", "g", "a", "i") },
        )

        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(
                    controller = controller,
                    gatewayLabel = "gateway",
                    onOpenSettings = {},
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = {},
                    onLogout = {},
                )
            }
        }

        compose.runOnIdle { controller.openThread(convA.value) }
        compose.waitForIdle()

        val authoritativeSummary = TurnFileChangeSummary(
            files = listOf(
                FileChangeEntry(
                    path = "src/Main.kt",
                    kind = FileChangeKind.MODIFY,
                    addedLines = 3,
                    removedLines = 1,
                    unifiedDiff = "--- a/src/Main.kt\n+++ b/src/Main.kt\n@@ -1,2 +1,4 @@\n-old()\n+new1()\n+new2()\n+new3()",
                    sourceStepId = "call_1",
                ),
            ),
            totalAddedLines = 3,
            totalRemovedLines = 1,
            authoritativeTurnDiff = true,
        )
        compose.runOnIdle {
            // 先推临时 generation 的工具执行与文件变动，再升级到真实 generation
            assertTrue(
                eventFlow.tryEmit(
                    VerifiedConversationEvent.ExecutionStepsUpdated(
                        eventId = "evt_step_prov",
                        occurredAt = 100L,
                        conversationId = convA,
                        generationId = "request:prov_1",
                        executionRevision = 1L,
                        steps = listOf(
                            NativeExecutionStep(
                                stepId = "call_1",
                                eventId = "step_evt_1",
                                toolName = "edit_file",
                                arguments = """{"path":"src/Main.kt"}""",
                                output = "ok",
                                status = NativeExecutionStatus.COMPLETED,
                            ),
                        ),
                    ),
                ),
            )
            assertTrue(
                eventFlow.tryEmit(
                    VerifiedConversationEvent.TurnFileChangesUpdated(
                        eventId = "evt_diff_prov",
                        occurredAt = 105L,
                        conversationId = convA,
                        generationId = "request:prov_1",
                        summary = authoritativeSummary,
                    ),
                ),
            )
            assertTrue(
                eventFlow.tryEmit(
                    VerifiedConversationEvent.ExecutionStepsUpdated(
                        eventId = "evt_step_real",
                        occurredAt = 110L,
                        conversationId = convA,
                        generationId = "gen_real_1",
                        executionRevision = 2L,
                        steps = listOf(
                            NativeExecutionStep(
                                stepId = "call_1",
                                eventId = "step_evt_2",
                                toolName = "edit_file",
                                arguments = """{"path":"src/Main.kt"}""",
                                output = "ok",
                                status = NativeExecutionStatus.COMPLETED,
                            ),
                        ),
                    ),
                ),
            )
            assertTrue(
                eventFlow.tryEmit(
                    VerifiedConversationEvent.TimelineUpsert(
                        eventId = "evt_reply_1",
                        occurredAt = 120L,
                        revision = 1L,
                        message = TimelineMessage(
                            id = "msg_reply_1",
                            sender = "assistant",
                            parts = listOf(MessagePart.Text("已完成代码更新。")),
                            timestamp = 120L,
                            state = "CONFIRMED",
                            conversationId = convA,
                            generationId = "gen_real_1",
                        ),
                    ),
                ),
            )
        }
        compose.waitForIdle()

        // 临时 generationId 应已收敛到真实 generationId
        val projected = controller.state.value.turnFileChangesByGeneration
        assertTrue("应收敛到真实 generationId：$projected", projected.containsKey("gen_real_1"))
        assertFalse("旧临时 generationId 应已迁移清理：$projected", projected.containsKey("request:prov_1"))

        // 时间线中展示 TurnFileChangesCard，点击打开 ModalBottomSheet Diff 查看器
        compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(0)).assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(FileDiffSheetTags.MODAL_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains("src/Main.kt")

        // 切换到会话 B：状态投影隔离清空，Diff 面板自动收起
        compose.runOnIdle { controller.openThread(convB.value) }
        compose.waitForIdle()
        assertTrue("切换会话后当前轮次文件变动映射应隔离为空", controller.state.value.turnFileChangesByGeneration.isEmpty())
        compose.onNodeWithTag(FileDiffSheetTags.MODAL_SHEET).assertDoesNotExist()
        controller.close()
    }
}
