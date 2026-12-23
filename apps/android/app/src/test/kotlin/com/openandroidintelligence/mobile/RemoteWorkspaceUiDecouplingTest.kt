package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h900dp-160dpi")
class RemoteWorkspaceUiDecouplingTest : RemoteWorkspaceUiFixture() {
    @Test
    fun `登录页已登录态只展示主机与可用Agent绝不暴露工作区选择`() {
        runBlocking {
            withTimeout(10_000) { runtime.login(origin, accountId, "测试密码").join() }
        }

        showSignedInLogin()

        val host1 = compose.onNodeWithTag("remote-host-item:host-1")
        val host2 = compose.onNodeWithTag("remote-host-item:host-2")
        compose.onNodeWithText(context.getString(UiR.string.remote_available_agents)).assertExists()
        host1.performScrollTo().performClick()
        compose.waitUntil(5_000) { !runtime.agentConnection.value.busy && runtime.agentConnection.value.agents.isNotEmpty() }
        compose.onNodeWithTag("remote-agent-item:harness").assertTextContains("DSH")
        compose.onNodeWithText("主力电脑 · DSH").assertDoesNotExist()
        host1.assertIsSelected()
        host2.assertIsNotSelected()

        host2.performScrollTo().performClick()
        compose.waitUntil(5_000) {
            !runtime.agentConnection.value.busy && runtime.agentConnection.value.agents.any { it.key.hostId == "host-2" }
        }
        host2.assertIsSelected()
        host1.assertIsNotSelected()
        compose.onNodeWithTag("remote-agent-item:harness").assertDoesNotExist()
        compose.onNodeWithTag("remote-agent-item:codex").assertTextContains("Codex")
        assertNoWorkspacePicker()
    }

    @Test
    fun `登录页保留唯一在线Host的自动发现与选中`() {
        account.availableHosts = account.availableHosts.take(1)
        runBlocking {
            withTimeout(10_000) { runtime.restoreSessionIfAvailable().join() }
        }

        showSignedInLogin()

        compose.waitUntil(5_000) { !runtime.agentConnection.value.busy && runtime.agentConnection.value.agents.isNotEmpty() }
        compose.onNodeWithTag("remote-host-item:host-1").assertIsSelected()
        compose.onNodeWithTag("remote-agent-item:harness").assertTextContains("DSH")
        assertEquals(listOf("host-1"), account.channels.map { it.scope.hostDeviceId })
    }

    @Test
    fun `登录页唯一在线Host已有缓存时直接展示Agent而不重新发现`() {
        account.availableHosts = account.availableHosts.take(1)
        runBlocking {
            withTimeout(10_000) {
                runtime.restoreSessionIfAvailable().join()
                runtime.discover(account.availableHosts.single()).join()
                runtime.closeRuntimeWithoutClearingCacheForTest()
                runtime = newRuntime()
                runtime.restoreSessionIfAvailable().join()
            }
        }

        showSignedInLogin()

        compose.onNodeWithTag("remote-host-item:host-1").assertIsSelected()
        compose.onNodeWithTag("remote-agent-item:harness").assertTextContains("DSH")
        assertEquals("重建页面应直接复用已保存的 Agent 记录", 1, account.channels.size)
        assertNull(runtime.agentConnection.value.browsedHostId)
    }

    @Test
    fun `换账号后忽略旧账号对同名Host的迟到发现结果`() = runBlocking {
        val discoveryStarted = CompletableDeferred<Unit>()
        val releaseDiscovery = CompletableDeferred<Unit>()
        account.beforeConnect = {
            discoveryStarted.complete(Unit)
            releaseDiscovery.await()
        }
        withTimeout(10_000) {
            runtime.restoreSessionIfAvailable().join()
            val host = account.availableHosts.first()
            val oldDiscovery = runtime.discover(host)
            try {
                discoveryStarted.await()
                runtime.login(origin, "next-account", "测试密码").join()
                assertEquals("next-account", runtime.agentConnection.value.account?.accountId)
            } finally {
                releaseDiscovery.complete(Unit)
            }
            oldDiscovery.join()
            assertTrue(runtime.agentConnection.value.agents.isEmpty())
            assertNull(runtime.agentConnection.value.selectedHostId)
            runtime.discover(host).join()
            val agents = runtime.agentConnection.value.agentsForHost(host.deviceId)
            assertEquals(setOf("next-account"), agents.map { it.key.accountId }.toSet())
        }
    }

    @Test
    fun `换账号时旧Host的恢复失败不会把新账号标记为离线`() = runBlocking {
        val restoringOldHost = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Unit>()
        val oldAgent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))
        withTimeout(10_000) {
            runtime.restoreSessionIfAvailable().join()
            runtime.selectAgent(oldAgent).join()
            assertEquals(AgentConnectionPhase.CONNECTED, runtime.agentConnection.value.phase)
            account.beforeConnect = { hostId ->
                if (hostId == "host-1") {
                    restoringOldHost.complete(Unit)
                    releaseRecovery.await()
                    throw RemoteRpcException("CONNECTION_FAILED")
                }
            }
            val discovery = runtime.discover(account.availableHosts[1])
            try {
                restoringOldHost.await()
                runtime.login(origin, "next-account", "测试密码").join()
            } finally {
                releaseRecovery.complete(Unit)
            }
            discovery.join()
            val next = runtime.agentConnection.value
            assertEquals("next-account", next.account?.accountId)
            assertEquals(AgentConnectionPhase.DISCONNECTED, next.phase)
            assertFalse(next.offlineConfirmed)
            assertNull(next.errorCode)
            assertNull(runtime.controller.value)
        }
    }

    private fun showSignedInLogin() {
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    RemoteLoginScreen(
                        busy = false,
                        connected = true,
                        signedIn = true,
                        initialOrigin = origin,
                        error = null,
                        onOpenSettings = {},
                        onLogin = { _, _, _ -> },
                        onScanPairing = {},
                        onOAuthLogin = {},
                        endpointContent = { RemoteLoginAgentSelector(runtime) },
                    )
                }
            }
        }
    }

    @Test
    fun `设置页发现新Host时立即替换列表并在选择Agent前保留原会话`() {
        val allowHost2Discovery = CompletableDeferred<Unit>()
        account.beforeConnect = { hostId -> if (hostId == "host-2") allowHost2Discovery.await() }
        val initialAgent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))
        restoreAndSelect(initialAgent)
        assertEquals(AgentConnectionPhase.CONNECTED, runtime.agentConnection.value.phase)
        val initialController = runtime.controller.value

        showConnectionSettings()
        val host1 = compose.onNodeWithTag("remote-host-item:host-1")
        val host2 = compose.onNodeWithTag("remote-host-item:host-2")
        val harness = compose.onNodeWithTag("remote-agent-item:harness")
        val codex = compose.onNodeWithTag("remote-agent-item:codex")
        val group = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))
        host1.assertIsSelected().assert(group)
        harness.assertExists().assert(group)
        compose.onNodeWithTag("remote-refresh-hosts").assert(!group)
        assertNoWorkspacePicker()
        try {
            host2.performScrollTo().performClick()
            harness.assertDoesNotExist()
            host2.assertIsSelected()
            host1.assertIsNotSelected()
            assertEquals(initialAgent, runtime.agentConnection.value.activeAgent)
            assertSame(initialController, runtime.controller.value)
        } finally {
            allowHost2Discovery.complete(Unit)
        }

        compose.waitUntil(5_000) {
            !runtime.agentConnection.value.busy && runtime.agentConnection.value.agents.any { it.key.hostId == "host-2" }
        }
        host2.assertIsSelected()
        assertEquals(initialAgent, runtime.agentConnection.value.activeAgent)
        assertEquals(AgentConnectionPhase.CONNECTED, runtime.agentConnection.value.phase)
        assertSame(initialController, runtime.controller.value)
        assertEquals(true, initialController?.state?.value?.isOnline)
        compose.onAllNodesWithTag("remote-agent-item:codex").assertCountEquals(1)
        harness.assertDoesNotExist()
        codex.assertTextContains("Codex").assert(group)
        compose.onNodeWithText("工作站 · Codex").assertDoesNotExist()
        codex.performScrollTo().performClick()
        compose.waitUntil(5_000) {
            runtime.agentConnection.value.activeAgent?.hostId == "host-2" &&
                runtime.agentConnection.value.activeAgent?.backendId?.value == "codex" &&
                runtime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED
        }
        assertNull(runtime.agentConnection.value.errorCode)
    }

    private fun restoreAndSelect(agent: AgentKey) = runBlocking {
        withTimeout(10_000) {
            runtime.restoreSessionIfAvailable().join()
            runtime.selectAgent(agent).join()
        }
    }

    private fun showConnectionSettings() = compose.setContent {
        OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false) {
            RemoteConnectionSettingsScreen(runtime, SettingsPresentation.SCREEN, onBack = {}, onOpenDiagnostics = {})
        }
    }

    private fun assertNoWorkspacePicker() {
        compose.onNodeWithText("当前 Agent 工作区").assertDoesNotExist()
        compose.onNodeWithText("工作区一", substring = true).assertDoesNotExist()
        compose.onNodeWithText("工作区二", substring = true).assertDoesNotExist()
        compose.onNodeWithText("/repo/one", substring = true).assertDoesNotExist()
        compose.onNodeWithText("/repo/two", substring = true).assertDoesNotExist()
    }

    @Test
    fun `离线横幅就地重连期间显示原位加载并防重复点击`() {
        var offline by mutableStateOf(true)
        var reconnecting by mutableStateOf(true)
        var retries = 0

        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false) {
                RemoteWorkbenchNotices(
                    offline = offline,
                    error = null,
                    onRetry = { retries++ },
                    onDismiss = {},
                    reconnecting = reconnecting,
                    offlineReason = "TOKEN_EXPIRED",
                )
            }
        }

        compose.onNodeWithText(context.getString(UiR.string.conn_status_reconnecting_in_place)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(UiR.string.conn_status_renewing_credentials)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(UiR.string.conn_action_reconnect)).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(UiR.string.conn_action_reconnect)).performClick()
        compose.runOnIdle { assertEquals("重连进行中必须防重复点击", 0, retries) }

        compose.runOnIdle { reconnecting = false }
        compose.onNodeWithText(context.getString(UiR.string.conn_status_offline_mode_hint)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(UiR.string.conn_status_renewing_credentials)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(UiR.string.conn_status_credentials_pending)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(UiR.string.conn_toast_session_revoked)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(UiR.string.conn_action_reconnect)).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, retries); offline = false }
        compose.onNodeWithText(context.getString(UiR.string.conn_status_offline_mode_hint)).assertDoesNotExist()
    }

    @Test
    fun `凭据撤销时展示重新登录说明且宽限期不弹出离线横幅`() {
        var signedIn by mutableStateOf(false)
        var error by mutableStateOf<String?>("DEVICE_REVOKED")
        var offlineBannerVisible by mutableStateOf(false)

        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    if (!signedIn) {
                        RemoteLoginScreen(
                            busy = false,
                            connected = false,
                            signedIn = false,
                            initialOrigin = origin,
                            error = error,
                            onOpenSettings = {},
                            onLogin = { _, _, _ -> },
                            onScanPairing = {},
                            onOAuthLogin = {},
                        )
                    } else {
                        RemoteWorkbenchNotices(
                            offline = offlineBannerVisible,
                            error = null,
                            onRetry = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }

        // 凭据被明确撤销：停留在登录页，呈现清晰中文说明与登录表单
        compose.onNodeWithText(context.getString(UiR.string.conn_toast_session_revoked)).assertIsDisplayed()
        compose.onNodeWithTag("remote-login-card").assertIsDisplayed()

        // 宽限期内：不显示离线横幅
        compose.runOnIdle { signedIn = true; error = null; offlineBannerVisible = false }
        compose.onNodeWithText(context.getString(UiR.string.conn_status_offline_mode_hint)).assertDoesNotExist()
    }

    @Test
    fun `错误横幅与CONNECTED和冷启动宽限期强互斥且连接恢复后瞬时销毁错误卡片`() {
        var agentConn by mutableStateOf(
            AgentConnectionState(
                phase = AgentConnectionPhase.CONNECTING,
                offlineConfirmed = false,
                errorCode = "REMOTE_CONNECTION_FAILED",
            ),
        )
        var sessionReady by mutableStateOf(true)
        var forceOfflineBanner by mutableStateOf<Boolean?>(null)
        var directNoticeError by mutableStateOf<String?>(null)
        var ghostBannerText = ""
        val offlineHintText = context.getString(UiR.string.conn_status_offline_mode_hint)

        compose.setContent {
            ghostBannerText = remoteConnectionFailureText("REMOTE_CONNECTION_FAILED")
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false) {
                val offlineBannerVisible = forceOfflineBanner ?: (
                    agentConn.offlineConfirmed &&
                        (agentConn.phase == AgentConnectionPhase.OFFLINE || agentConn.phase == AgentConnectionPhase.RECONNECTING)
                    )
                val bannerError = resolveWorkbenchBannerError(
                    agentConn = agentConn,
                    offlineBannerVisible = offlineBannerVisible,
                    dismissedError = false,
                    sessionReady = sessionReady,
                )
                RemoteWorkbenchNotices(
                    offline = offlineBannerVisible,
                    error = directNoticeError ?: bannerError,
                    onRetry = {},
                    onDismiss = {},
                    reconnecting = agentConn.reconnectingInPlace,
                    phase = agentConn.phase,
                    sessionReady = sessionReady,
                )
            }
        }

        // 1. 冷启动 CONNECTING 期间即便存在瞬态 errorCode 也绝不暴露错误横幅或离线黄条
        compose.onNodeWithText(ghostBannerText).assertDoesNotExist()
        compose.onNodeWithText(offlineHintText).assertDoesNotExist()

        // 2. 断网后宽限期（RECONNECTING 且未确认离线）不提前暴露错误横幅与离线黄条
        compose.runOnIdle {
            agentConn = agentConn.copy(
                phase = AgentConnectionPhase.RECONNECTING,
                offlineConfirmed = false,
                errorCode = "REMOTE_CONNECTION_FAILED",
            )
        }
        compose.onNodeWithText(ghostBannerText).assertDoesNotExist()
        compose.onNodeWithText(offlineHintText).assertDoesNotExist()

        // 3. 确认离线态仅显示正常离线模式提示黄条，且工作台真实恢复前误报红卡受状态控制
        compose.runOnIdle {
            agentConn = agentConn.copy(
                phase = AgentConnectionPhase.OFFLINE,
                offlineConfirmed = true,
                errorCode = "REMOTE_CONNECTION_FAILED",
            )
        }
        compose.onNodeWithText(offlineHintText).assertIsDisplayed()
        compose.onNodeWithText(ghostBannerText).assertDoesNotExist()

        // 4. 若处于明确非离线失败态，先展示错误卡片；一旦进入 CONNECTED（哪怕滞留 errorCode），瞬时销毁错误卡片
        compose.runOnIdle {
            forceOfflineBanner = false
            sessionReady = false
            agentConn = agentConn.copy(
                phase = AgentConnectionPhase.OFFLINE,
                offlineConfirmed = false,
                errorCode = "REMOTE_CONNECTION_FAILED",
            )
        }
        compose.onNodeWithText(ghostBannerText).assertIsDisplayed()

        compose.runOnIdle {
            agentConn = agentConn.copy(
                phase = AgentConnectionPhase.CONNECTED,
                offlineConfirmed = false,
                errorCode = "REMOTE_CONNECTION_FAILED",
            )
        }
        compose.onNodeWithText(ghostBannerText).assertDoesNotExist()

        // 5. 会话就绪态下仅保留 CONNECTED/OFFLINE/AUTH_REVOKED 真实语义，非离线残余错误卡同样不渲染
        compose.runOnIdle {
            sessionReady = true
            agentConn = agentConn.copy(
                phase = AgentConnectionPhase.DISCONNECTED,
                offlineConfirmed = false,
                errorCode = "REMOTE_CONNECTION_FAILED",
            )
        }
        compose.onNodeWithText(ghostBannerText).assertDoesNotExist()

        // 6. 直调 RemoteWorkbenchNotices 时即便传入非空 error，在 CONNECTED 或 RECONNECTING+offline=false 宽限期也必须拦截错误卡片
        compose.runOnIdle {
            sessionReady = false
            forceOfflineBanner = false
            directNoticeError = "REMOTE_CONNECTION_FAILED"
            agentConn = agentConn.copy(
                phase = AgentConnectionPhase.RECONNECTING,
                offlineConfirmed = false,
                errorCode = "REMOTE_CONNECTION_FAILED",
            )
        }
        compose.onNodeWithText(ghostBannerText).assertDoesNotExist()
        compose.runOnIdle {
            agentConn = agentConn.copy(phase = AgentConnectionPhase.CONNECTED)
        }
        compose.onNodeWithText(ghostBannerText).assertDoesNotExist()
    }
}
