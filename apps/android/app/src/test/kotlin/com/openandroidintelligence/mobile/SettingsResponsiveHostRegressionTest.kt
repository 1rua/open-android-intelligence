package com.openandroidintelligence.mobile

import android.app.Application
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 实际宿主的窗口断点回归；不把源码契约检查当作 Compose 行为证明。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w1200dp-h900dp-160dpi")
class SettingsResponsiveHostRegressionTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @After fun close() { scope.cancel() }

    @Test fun wideSettingsShowACategoryListBesideTheDetailAndKeepTheSelectedRouteWhileFolding() {
        val environment = settingsEnvironment()
        var width by mutableStateOf(1000.dp)
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(true)) {
                MaterialTheme {
                    Box(Modifier.size(width, 700.dp)) {
                        SettingsScreen(environment, onBack = {})
                    }
                }
            }
        }
        compose.onNodeWithText("外观与交互").performScrollTo().performClick()
        val list = compose.onNodeWithText("连接与账号").assertIsDisplayed()
        val detail = compose.onNodeWithText("系统动态取色").assertIsDisplayed()
        assertTrue(list.fetchSemanticsNode().boundsInRoot.right < detail.fetchSemanticsNode().boundsInRoot.left)
        compose.runOnIdle { width = 839.dp }
        list.assertDoesNotExist()
        detail.assertIsDisplayed()
        compose.runOnIdle { width = 840.dp }
        list.assertIsDisplayed()
        detail.assertIsDisplayed()
        compose.onNodeWithText("安全与隐私").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(com.openandroidintelligence.ui.resources.R.string.settings_audit_title)).performScrollTo().assertIsDisplayed()
    }

    @Test fun workbenchSettingsKeepTwoSafePanesAt840dp() = checkDetailInsets(workbench = true)

    @Test fun loginSettingsKeepTwoSafePanesAt840dp() = checkDetailInsets(workbench = false)

    private fun checkDetailInsets(workbench: Boolean) {
        val environment = settingsEnvironment()
        val controller = testWorkbenchController()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(true)) {
                MaterialTheme {
                    Box(Modifier.size(840.dp, 700.dp)) {
                        if (workbench) {
                            WorkbenchSettingsHost { presentation ->
                                com.openandroidintelligence.conversation.workbench.WorkbenchScreen(
                                    controller = controller, gatewayLabel = "https://gateway.example.com",
                                    onOpenSettings = {}, onLogout = {}, onPickCamera = {}, onPickGallery = {},
                                    onPickDocument = {}, onVoiceInput = {}, settingsOpen = true,
                                    settingsPanel = { close -> SettingsScreen(environment, close, presentation = presentation) },
                                )
                            }
                        } else {
                            PlatformSettingsDrawer(true, {}, environment) {}
                        }
                    }
                }
            }
        }
        compose.runOnIdle {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(36, 0, 48, 0))
                .build()
            ViewCompat.dispatchApplyWindowInsets(view, insets)
        }
        compose.onNodeWithText("外观与交互").performScrollTo().performClick()
        val list = compose.onNodeWithText("连接与账号").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val detail = compose.onNodeWithText("系统动态取色").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("分类与详情应并排", list.right < detail.left)
        assertTrue("分类不得被左侧系统栏遮挡，当前边界为 $list", list.left >= 36f)
        assertTrue("详情不得被右侧系统栏遮挡，当前边界为 $detail", detail.right <= 840f - 48f)
    }

    @Test fun wideLoginBackPopsDetailBeforePreviewingAndClosingTheDrawer() {
        val environment = settingsEnvironment()
        lateinit var dispatcher: OnBackPressedDispatcher
        var open by mutableStateOf(true)
        var dismissals = 0
        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(false)) {
                MaterialTheme {
                    PlatformSettingsDrawer(
                        open, { dismissals++; open = false }, environment,
                    ) { Text("登录页面") }
                }
            }
        }
        compose.onNodeWithText("外观与交互").performScrollTo().performClick()
        compose.onNodeWithTag("settings-categories").assertIsDisplayed()
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.onNodeWithTag("settings-categories").assertDoesNotExist()
        compose.runOnIdle { assertTrue(open); assertEquals(0, dismissals) }
        fun bounds() = compose.onNodeWithTag("settings-navigation").fetchSemanticsNode().boundsInRoot
        val overview = bounds()
        fun preview() = compose.runOnIdle {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 120f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(38f, 120f, 0.6f, BackEventCompat.EDGE_LEFT))
        }
        preview()
        assertTrue("设置总览跟随返回手势预览", bounds().height < overview.height)
        compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        assertEquals(overview, bounds())
        compose.runOnIdle { assertTrue(open); assertEquals(0, dismissals) }
        preview()
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.runOnIdle { assertFalse(open); assertEquals(1, dismissals) }
    }

    @Test fun workbenchUsesHostWidthAt840dpEvenThoughTheSettingsSlotIs320dp() {
        val runtime: LocalSettingsRuntime? = null
        val controller = testWorkbenchController()
        var hostWidth by mutableStateOf(839.dp)
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(true)) {
                MaterialTheme {
                    Box(Modifier.size(hostWidth, 700.dp)) {
                        WorkbenchSettingsHost { presentation ->
                        com.openandroidintelligence.conversation.workbench.WorkbenchScreen(
                            controller = controller,
                            gatewayLabel = "https://gateway.example.com",
                            onOpenSettings = {}, onLogout = {}, onPickCamera = {}, onPickGallery = {},
                            onPickDocument = {}, onVoiceInput = {},
                            settingsOpen = true,
                            settingsPanel = { _ ->
                                Box(Modifier.fillMaxSize().testTag("workbench-settings-slot")) {
                                    Text(presentation.name)
                                }
                            },
                        ) }
                    }
                }
            }
        }
        compose.onNodeWithText(SettingsPresentation.SCREEN.name).assertIsDisplayed()
        compose.onNodeWithTag("workbench-settings-slot").assertWidthIsEqualTo(839.dp)
        for (width in listOf(840.dp, 1000.dp)) {
            compose.runOnIdle { hostWidth = width }
            compose.onNodeWithText(SettingsPresentation.SIDEBAR.name).assertIsDisplayed()
            compose.onNodeWithTag("workbench-settings-slot").assertWidthIsEqualTo(320.dp)
        }
        compose.runOnIdle { hostWidth = 839.dp }
        compose.onNodeWithText(SettingsPresentation.SCREEN.name).assertIsDisplayed()
        compose.onNodeWithTag("workbench-settings-slot").assertWidthIsEqualTo(839.dp)
    }

    @Test fun workbenchSettingsSubpageBackReturnsToOverviewAfterFoldingAcross840dp() {
        val environment = settingsEnvironment()
        val controller = testWorkbenchController()
        var hostWidth by mutableStateOf(840.dp)
        var settingsOpen by mutableStateOf(true)
        lateinit var dispatcher: OnBackPressedDispatcher

        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme {
                    Box(Modifier.size(hostWidth, 700.dp)) {
                        WorkbenchSettingsHost { presentation ->
                            com.openandroidintelligence.conversation.workbench.WorkbenchScreen(
                                controller = controller,
                                gatewayLabel = "https://gateway.example.com",
                                onOpenSettings = { settingsOpen = true },
                                onLogout = {}, onPickCamera = {}, onPickGallery = {},
                                onPickDocument = {}, onVoiceInput = {},
                                settingsOpen = settingsOpen,
                                onSettingsOpenChange = { settingsOpen = it },
                                settingsPanel = { close ->
                                    SettingsScreen(
                                        environment, close, presentation = presentation,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }

        compose.onNodeWithText("外观与交互").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("连接与账号").assertIsDisplayed()
        compose.onNode(hasText("外观与交互") and hasClickAction()).assertIsSelected()
        compose.onNodeWithText("系统动态取色").assertIsDisplayed()

        compose.runOnIdle { hostWidth = 839.dp }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue("从宽屏折叠至手机端时设置面板应保持打开", settingsOpen) }
        compose.onNodeWithText("连接与账号").assertDoesNotExist()
        compose.onNode(hasText("外观与交互") and !hasClickAction()).assertIsDisplayed()

        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue("子页首次返回必须回到总览页，不得被外层预测性返回抢占关闭", settingsOpen) }
        compose.onNodeWithText("连接与账号").assertIsDisplayed()
        compose.onNodeWithText("外观与交互").assertIsDisplayed()

        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.runOnIdle { assertFalse("回到总览页后再次返回才应关闭设置面板", settingsOpen) }
        compose.onNodeWithText("连接与账号").assertDoesNotExist()
        compose.onNodeWithText("外观与交互").assertDoesNotExist()
    }

    @Test fun loginSettingsKeepsTheRealSubpageAcrossCompactExpandedCompact() {
        assertRealSettingsNavigation(839.dp, listOf(840.dp, 839.dp), reduceMotion = false)
    }

    @Test fun loginSettingsKeepsDetailBackPriorityWhenWideningWithMotion() {
        assertRealSettingsNavigation(839.dp, listOf(840.dp), reduceMotion = false)
    }

    @Test fun loginSettingsKeepsTheRealSubpageAcrossExpandedCompactExpandedWithReducedMotion() {
        assertRealSettingsNavigation(840.dp, listOf(839.dp, 840.dp), reduceMotion = true)
    }

    private fun assertRealSettingsNavigation(initialWidth: Dp, widths: List<Dp>, reduceMotion: Boolean) {
        val environment = settingsEnvironment()
        val runtime: LocalSettingsRuntime? = null
        var width by mutableStateOf(initialWidth)
        var open by mutableStateOf(false)
        var dismissals = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion)) {
                MaterialTheme {
                    Box(Modifier.size(width, 700.dp)) {
                        PlatformSettingsDrawer(
                            open = open,
                            onDismiss = { dismissals++; open = false },
                            environment = environment,
                        ) {
                            TextButton(onClick = { open = true }) { Text("打开设置") }
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("打开设置").performClick()
        compose.onNodeWithText("外观与交互").performScrollTo().performClick()
        compose.onNode(hasText("外观与交互") and !hasClickAction()).assertIsDisplayed()
        compose.onNode(hasScrollAction() and !hasAnyAncestor(hasTestTag("settings-categories"))).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 120f) }
        val offset = scrollOffset()
        assertTrue("必须先产生真实滚动状态", offset > 0f)
        for (nextWidth in widths) {
            compose.runOnIdle { width = nextWidth }
            compose.onNode(hasText("外观与交互") and !hasClickAction()).assertIsDisplayed()
            assertEquals("真实设置子页的滚动位置应保留", offset, scrollOffset(), 1f)
            compose.runOnIdle { assertTrue(open); assertEquals(0, dismissals) }
        }
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.runOnIdle { assertTrue("子页返回只能回总览，不能被新宿主的返回处理提前关闭", open) }
        compose.onNodeWithText("外观与交互").assertExists()
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.onNodeWithText("打开设置").assertIsDisplayed()
        compose.runOnIdle { assertFalse(open); assertEquals(1, dismissals) }
        for (nextWidth in widths) {
            compose.runOnIdle { width = nextWidth }
            compose.onNodeWithText("打开设置").assertIsDisplayed()
            compose.onNodeWithText("外观与交互").assertDoesNotExist()
            compose.runOnIdle { assertFalse("关闭后跨断点不能重新打开", open) }
        }
    }

    private fun scrollOffset(): Float = compose.onNode(hasScrollAction() and !hasAnyAncestor(hasTestTag("settings-categories"))).fetchSemanticsNode()
        .config[SemanticsProperties.VerticalScrollAxisRange].value()


    private fun testWorkbenchController() = WorkbenchController(
            scope, EmptyGateway(),
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("test"), emptyList())
            },
            { ConversationScope("profile", "gateway", "account", "installation") },
        )

    private fun settingsEnvironment(): PlatformSettingsEnvironment = nativeTestSettings()

    private class EmptyGateway : ConversationRepository {
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = Conversation(ConversationId("test"), "测试", 0)
        override suspend fun submitMessage(message: OutgoingMessage) = MessageAcceptance("test", message.clientMessageId.value)
        override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
