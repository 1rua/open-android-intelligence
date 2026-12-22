package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.workbench.WorkspaceConversationBrowser
import com.openandroidintelligence.gateway.remote.runtime.RemoteDataConnectionClosure
import com.openandroidintelligence.ui.resources.R as UiR
import java.time.Duration
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h900dp-160dpi")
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
}
