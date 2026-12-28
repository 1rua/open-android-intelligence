package com.openandroidintelligence.mobile

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.data.remote.CodexSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.BatchAcceptance
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.workbench.WorkbenchScreen
import com.openandroidintelligence.ui.resources.R as UiR
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * 验证打开设置页时主线程不被通知 IPC、抽屉双协程竞态与 Play 变体冷加载阻塞。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h900dp-160dpi")
class SettingsMainThreadPerformanceTest {
    @get:Rule
    val compose = createComposeRule()

    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun tearDown() {
        testScope.cancel()
    }

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun 后台发布通知被系统挂起时切回前台无需等待且可读取对账状态() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val timedOut = AtomicBoolean(false)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val armed = AtomicBoolean(false)
        val blocked = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? {
                // API 34 先读取权限、清理实时通知，第三次调用开始发布运行中会话。
                if (name == Context.NOTIFICATION_SERVICE && armed.get() && calls.incrementAndGet() == 3) {
                    entered.countDown()
                    timedOut.set(!release.await(5, TimeUnit.SECONDS))
                }
                return super.getSystemService(name)
            }
        }
        val runtime = RemoteRuntime(blocked, testScope)
        val host = E2ERpcChannel(setOf("codex.appserver.v1"))
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), host.scope.accountId,
            host.scope.hostDeviceId, BackendId("codex"), "work")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "work"), "/work")
        val repository = RemoteConversationRepository(CodexSessionCarrier(host), workspace, testScope, { null })
        runtime.repository = repository
        val notifications = runtime.nativeConversationNotifications
        val target = ReplyNotificationTarget("profile", "account", "thread")
        notifications.bind(target.profileId, target.accountId)
        notifications.update(NativeConversationSession(target, "turn", status = NativeConversationStatus.RUNNING,
            updatedAt = System.currentTimeMillis()), terminal = false)
        try {
            armed.set(true)
            runtime.onAppBackgrounded()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(Looper.getMainLooper().thread, Thread.currentThread())
            runtime.onAppForegrounded()
            assertFalse(timedOut.get())
            notifications.hasPendingReconciliation()
            assertFalse(timedOut.get())
        } finally {
            release.countDown()
            runtime.repository = null
            kotlinx.coroutines.runBlocking { repository.close() }
        }
    }

    @Test
    fun 进程恢复及退回后台都在后台查询通知服务并更新权限() {
        val calls = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val recording = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.NOTIFICATION_SERVICE) calls += Thread.currentThread()
                return super.getSystemService(name)
            }
        }
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val app = Shadows.shadowOf(context)
        app.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val runtime = RemoteRuntime(recording, testScope)
        val visibility = RemoteAppVisibility(recording, owner.lifecycle, { visible ->
            if (visible) runtime.onAppForegrounded() else runtime.onAppBackgrounded()
        }, runtime::onAppStarting)
        visibility.start()
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        calls.clear()
        app.denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        assertTrue(visibility.visible.value)
        compose.waitUntil(3_000) { !runtime.replyNotifications.allowed.value && calls.size >= 2 }
        assertEquals(0, calls.count { it === Looper.getMainLooper().thread })

        calls.clear()
        app.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        assertFalse(visibility.visible.value)
        compose.waitUntil(3_000) { runtime.replyNotifications.allowed.value && calls.size >= 2 }
        assertEquals(0, calls.count { it === Looper.getMainLooper().thread })
    }

    @Test
    fun refreshReplyNotificationPermissionRunsOffCallingMainThread() {
        val environment = nativeTestSettings()
        Shadows.shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val notifications = ReplyNotificationSettings(context)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val callerThread = Thread.currentThread()
        val refreshThread = AtomicReference<Thread?>()
        val ranSynchronously = AtomicBoolean(false)

        val local = LocalSettingsRuntime(
            replyNotifications = notifications,
            refreshNotifications = {
                refreshThread.set(Thread.currentThread())
                if (Thread.currentThread() === callerThread) {
                    ranSynchronously.set(true)
                }
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
            },
            reloadMessageProcessing = {},
            refreshThreads = {},
        )
        val viewModel = SettingsViewModel(environment, local, externalScope = testScope)

        Shadows.shadowOf(context).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        viewModel.refreshReplyNotificationPermission()
        assertFalse("刷新通知权限不得在主线程同步执行", ranSynchronously.get())
        release.countDown()

        assertTrue("刷新通知权限应在后台 IO 线程完成", entered.await(3, TimeUnit.SECONDS))
        assertTrue("刷新回调必须运行在非主线程", refreshThread.get() !== callerThread)
        assertTrue("刷新回调不得运行在 Android Main Looper 线程", refreshThread.get() !== Looper.getMainLooper().thread)

        // 等待后台线程完成并驱动 Main Looper 消费 combine().stateIn(Dispatchers.Main.immediate) 更新
        val deadline = System.currentTimeMillis() + 3000L
        while (viewModel.uiState.value.isNotificationsGranted && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertFalse("异步刷新后应更新权限状态为未授权", viewModel.uiState.value.isNotificationsGranted)
        assertTrue("系统拒绝权限不应清空用户偏好开关", notifications.enabled.value)
    }

    @Test
    fun drawerSettingsClickAnimatesDrawerClosedWithoutInstantFlash() {
        val settingsOpenState = mutableStateOf(false)
        mountDrawerSettingsWorkbench(settingsOpenState, reduceMotion = false)

        val openMenuDesc = context.getString(UiR.string.conv_workbench_cd_open_drawer)
        compose.onNodeWithContentDescription(openMenuDesc).performClick()
        compose.waitForIdle()
        val openDrawerRight = compose.onNodeWithTag("workbench-drawer", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.right
        assertTrue("点击设置前抽屉必须处于展开态: right=$openDrawerRight", openDrawerRight > 100f)

        compose.mainClock.autoAdvance = false
        compose.onNodeWithText(context.getString(UiR.string.conv_drawer_nav_settings)).performClick()
        assertDrawerSlidesClosedSmoothly(openDrawerRight)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertTrue("点击设置按钮后应打开设置覆盖层", settingsOpenState.value)
    }

    @Test
    fun drawerSettingsClickSnapsDrawerClosedWhenReduceMotionEnabled() {
        val settingsOpenState = mutableStateOf(false)
        mountDrawerSettingsWorkbench(settingsOpenState, reduceMotion = true)

        val openMenuDesc = context.getString(UiR.string.conv_workbench_cd_open_drawer)
        compose.onNodeWithContentDescription(openMenuDesc).performClick()
        compose.waitForIdle()
        val openDrawerRight = compose.onNodeWithTag("workbench-drawer", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.right
        assertTrue("点击设置前抽屉必须处于展开态: right=$openDrawerRight", openDrawerRight > 100f)

        compose.mainClock.autoAdvance = false
        compose.onNodeWithText(context.getString(UiR.string.conv_drawer_nav_settings)).performClick()
        assertDrawerSnappedWithoutMidCloseAnimation(openDrawerRight)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertTrue("减少动画模式下点击设置按钮后应打开设置覆盖层", settingsOpenState.value)
    }

    private fun mountDrawerSettingsWorkbench(
        settingsOpenState: MutableState<Boolean>,
        reduceMotion: Boolean,
    ) {
        val controller = WorkbenchController(
            testScope,
            EmptyGateway(),
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("test"), emptyList())
            },
            { ConversationScope("profile", "gateway", "account", "installation") },
        )
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = reduceMotion) {
                Box(Modifier.size(411.dp, 900.dp)) {
                    WorkbenchScreen(
                        controller = controller,
                        gatewayLabel = "https://gateway.example.com",
                        onOpenSettings = { settingsOpenState.value = true },
                        onLogout = {},
                        onPickCamera = {},
                        onPickGallery = {},
                        onPickDocument = {},
                        onVoiceInput = {},
                        settingsOpen = settingsOpenState.value,
                        onSettingsOpenChange = { settingsOpenState.value = it },
                        settingsPanel = { Text("SettingsPanelPlaceholder") },
                    )
                }
            }
        }
    }

    private fun assertDrawerSlidesClosedSmoothly(openDrawerRight: Float) {
        val fullWidthPx = with(compose.density) { 411.dp.toPx() }
        // 全开覆盖层静止时底层背景叠加 28% 视差与 0.96 缩放，关闭态抽屉右缘会落在 32% 屏宽以内。
        val closedParallaxUpperBound = fullWidthPx * 0.32f
        val openTolerance = openDrawerRight - 1f
        val rights = mutableListOf<Float?>()
        repeat(40) {
            compose.mainClock.advanceTimeBy(16)
            val node = compose.onAllNodes(hasTestTag("workbench-drawer"), useUnmergedTree = true)
                .fetchSemanticsNodes().firstOrNull()
            rights += node?.boundsInRoot?.right
        }
        val midFrames = rights.filterNotNull().filter { it > closedParallaxUpperBound && it < openTolerance }
        val lastRight = rights.last()
        assertTrue("正常动态下抽屉应从右往左平滑离场而非瞬间闪没: samples=$rights", midFrames.isNotEmpty())
        assertTrue("离场动画中抽屉右缘应持续向左收拢: midFrames=$midFrames", midFrames.last() <= midFrames.first())
        assertTrue("离场动画结束后抽屉应收起: lastRight=$lastRight, samples=$rights", lastRight == null || lastRight <= closedParallaxUpperBound)
    }

    private fun assertDrawerSnappedWithoutMidCloseAnimation(openDrawerRight: Float) {
        val fullWidthPx = with(compose.density) { 411.dp.toPx() }
        val closedParallaxUpperBound = fullWidthPx * 0.32f
        val openTolerance = openDrawerRight - 1f
        var sawMidCloseDrawerFrame = false
        var sawClosedDrawerFrame = false
        var midFrameDetail = ""
        repeat(6) { frame ->
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(16)
            val node = compose.onAllNodes(hasTestTag("workbench-drawer"), useUnmergedTree = true)
                .fetchSemanticsNodes().firstOrNull()
            val right = node?.boundsInRoot?.right
            if (right == null || right <= closedParallaxUpperBound) {
                sawClosedDrawerFrame = true
            } else if (right < openTolerance) {
                sawMidCloseDrawerFrame = true
                midFrameDetail = "frame=$frame, bounds=${node.boundsInRoot}, openRight=$openDrawerRight"
            }
        }
        assertTrue("减少动画模式下点击设置按钮后抽屉应在初始帧内收起", sawClosedDrawerFrame)
        assertFalse("减少动画模式下不应触发抽屉离场动画中间帧: $midFrameDetail", sawMidCloseDrawerFrame)
    }

    @Test
    fun settingsOverviewRendersCategorySymbolsCleanly() {
        val environment = nativeTestSettings()
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = false) {
                Box(Modifier.size(411.dp, 900.dp)) {
                    SettingsScreen(
                        environment = environment,
                        onBack = {},
                        presentation = SettingsPresentation.SCREEN,
                    )
                }
            }
        }
        compose.waitForIdle()
        val appearanceLabel = context.getString(UiR.string.settings_title_appearance)
        compose.onNodeWithText(appearanceLabel).assertExists()
    }

    @Test
    fun playVariantPrewarmsPhoneSettingsInBackgroundWithoutBlockingCaller() {
        val callerThread = Thread.currentThread()
        val warmed = CountDownLatch(1)
        val warmupThread = AtomicReference<Thread?>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            prewarmPhoneSettingsForVariant(
                scope = scope,
                allowPhoneControl = false,
                warmUp = {
                    warmupThread.set(Thread.currentThread())
                    warmed.countDown()
                },
            )
            assertTrue("Play 变体应异步预热 PhoneSettings", warmed.await(3, TimeUnit.SECONDS))
            assertTrue("Play 变体预热必须运行在后台线程", warmupThread.get() !== callerThread)

            var fullWarmed = false
            prewarmPhoneSettingsForVariant(
                scope = scope,
                allowPhoneControl = true,
                warmUp = { fullWarmed = true },
            )
            Thread.sleep(50)
            assertEquals("Full 变体无需重复触发 Play 专用预热", false, fullWarmed)
        } finally {
            scope.cancel()
        }
    }

    private class EmptyGateway : ConversationRepository {
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
            ConversationPage(emptyList(), null)

        override suspend fun timeline(conversationId: String, page: PageRequest) =
            TimelinePage(emptyList(), null)

        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            Conversation(ConversationId("test"), "测试", 0)

        override suspend fun submitMessage(message: OutgoingMessage) =
            MessageAcceptance("test", message.clientMessageId.value)

        override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
