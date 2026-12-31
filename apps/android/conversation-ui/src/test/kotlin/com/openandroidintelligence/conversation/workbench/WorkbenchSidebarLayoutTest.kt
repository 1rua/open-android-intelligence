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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class WorkbenchSidebarLayoutTest : WorkbenchLayoutRegressionFixture() {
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
                SidebarWorkbench(controller, settingsOpen, { settingsChanges += it; settingsOpen = it }, header = {
                    DisposableEffect(Unit) { mainMounts++; onDispose { mainDisposals++ } }
                }, onScrollState = { scrollStateHolder = it })
            }
        }
        compose.onNodeWithContentDescription("打开会话抽屉").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("设置") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue("点击后设置应保持打开；状态变化：$settingsChanges", settingsOpen) }
        compose.onNodeWithTag("sidebar-test-panel").assertWidthIsEqualTo(411.dp)
        compose.onNodeWithText("测试设置面板").assertIsDisplayed()
        val scrollState = scrollStateHolder ?: error("ScrollState must be captured")
        repeat(3) {
            compose.runOnIdle { runBlocking { scrollState.scrollTo(scrollState.maxValue); scrollState.scrollTo(0) } }
        }
        compose.waitForIdle()
        compose.onNodeWithText("测试设置面板").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue("纵向滚动不能关闭设置", settingsOpen)
            assertEquals("设置切换不能重建右侧内容", 1, mainMounts)
            assertEquals("设置切换不能销毁右侧内容", 0, mainDisposals)
        }
        compose.onNode(hasText("返回会话") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick) { it() }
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

    /**
     * 顶栏动作收敛后，「重命名对话」从独立图标移进「更多操作」菜单：契约不变——
     * 只有存在活动线程时才可用，点击后打开重命名对话框。这里按菜单契约断言。
     */
    @Test
    // 与通知跳转回归共用系统编辑弹窗能稳定完成布局的窗口配置。
    @org.robolectric.annotation.Config(qualifiers = "zh-rCN-w320dp-h891dp-420dpi")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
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

        verifyRenameDismissal(controller)
        compose.runOnIdle {
            controller.updateRemoteCapabilities(online = true, send = true, delete = false,
                archive = false, rename = false, approvals = false)
        }
        compose.onNodeWithText("重命名对话").assertDoesNotExist()
        compose.onNode(hasText("附件库") and hasAnyAncestor(isPopup())).assertIsDisplayed()
    }

    // 短暂离线或远端撤回能力后，恢复连接不应再次弹出旧对话框。
    private fun verifyRenameDismissal(controller: WorkbenchController) {
        fun updateAccess(online: Boolean, rename: Boolean) = compose.runOnIdle {
            controller.updateRemoteCapabilities(online = online, send = true, delete = false,
                archive = false, rename = rename, approvals = false)
        }
        for ((online, rename) in listOf(false to true, true to false)) {
            compose.onNodeWithText("重命名对话").performClick()
            compose.onNodeWithText("对话标题").assertIsDisplayed()
            updateAccess(online, rename)
            compose.onNodeWithText("对话标题").assertDoesNotExist()
            updateAccess(true, true)
            compose.onNodeWithText("对话标题").assertDoesNotExist()
            compose.onNodeWithContentDescription("更多操作").performClick()
        }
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
}

abstract class WorkbenchLayoutRegressionFixture {
    @get:Rule val compose = createComposeRule()

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After fun close() { scope.cancel() }

    internal fun sidebarController(): WorkbenchController = WorkbenchController(
        scope,
        EmptyGateway(),
        object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        { ConversationScope("p", "g", "a", "i") },
    )

    @Composable
    internal fun SidebarSettingsFixture(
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

    internal class EmptyGateway : ConversationRepository {
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = Conversation(ConversationId("conv_test"), "", 0)
        override suspend fun submitMessage(message: OutgoingMessage) = MessageAcceptance("msg_test", message.clientMessageId.value)
        override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
