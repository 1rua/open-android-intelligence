package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.openandroidintelligence.conversation.components.connectionLabel
import com.openandroidintelligence.conversation.components.transportRouteLabel
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThreadDrawerSwitcherTest {
    @get:Rule val compose = createComposeRule()

    private fun mountDrawer(
        onOpenSettings: () -> Unit = {},
        agentName: String? = null,
        onlineProvider: () -> Boolean = { true },
        transportRoute: RemoteTransportRoute? = null,
        hostMenuProvider: () -> DrawerHostMenuState? = { null },
        agentMenuProvider: () -> DrawerAgentMenuState? = { null },
    ) {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(320.dp, 800.dp)) {
                    ThreadDrawer(
                        gatewayLabel = "https://dsh.r2049.cn",
                        threads = Loadable.Empty,
                        activeThreadId = null,
                        onOpenThread = {},
                        onCreateThread = {},
                        onRefresh = {},
                        onOpenSettings = onOpenSettings,
                        onCloseDrawer = {},
                        showClose = true,
                        accountName = "alice",
                        agentName = agentName,
                        streamHealth = StreamHealth.LIVE,
                        online = onlineProvider(),
                        transportRoute = transportRoute,
                        hostMenu = hostMenuProvider(),
                        agentMenu = agentMenuProvider(),
                    )
                }
            }
        }
    }

    @Test
    fun `顶栏移除副标题与信号缝线且底栏移除附件库与退出登录并将设置右置`() {
        var settingsClicks = 0
        val menu = DrawerAgentMenuState(
            activeAgentLabel = "DSH",
            agents = listOf(
                DrawerAgentOption("dsh", "DSH", online = true, selected = true),
                DrawerAgentOption("codex", "Codex", online = true, selected = false),
            ),
            onSelectAgent = {},
        )
        mountDrawer(onOpenSettings = { settingsClicks++ }, agentName = "DSH", agentMenuProvider = { menu })

        val titleRowBounds = compose.onNodeWithTag("drawer-header-title-row").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val brandTitleBounds = compose.onNodeWithText("Open Android Intelligence").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("主标题应贴齐标题行左缘", titleRowBounds.left, brandTitleBounds.left, 1f)
        compose.onNodeWithContentDescription("关闭抽屉").assertIsDisplayed()
        compose.onNodeWithText("Agent Gateway").assertDoesNotExist()
        compose.onNodeWithText("附件库").assertDoesNotExist()
        compose.onNodeWithText("退出登录").assertDoesNotExist()

        val agentBounds = compose.onNodeWithTag("drawer-agent-switcher").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val settingsBounds = compose.onNodeWithTag("drawer-settings-button").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("设置按钮应位于 Agent 选择器右侧", settingsBounds.left >= agentBounds.right - 1f)

        compose.onNodeWithText("设置").performClick()
        compose.runOnIdle { assertEquals(1, settingsClicks) }
    }

    @Test
    fun `Host按钮点击平滑展开列表支持刷新与切换并在切换中展示加载且禁用重复点击`() {
        val selectedHosts = mutableListOf<String>()
        var refreshCount = 0
        var switchingHostId by mutableStateOf<String?>(null)
        val hosts = listOf(
            DrawerHostOption("h1", "djbd-cachyos", online = true, selected = true),
            DrawerHostOption("h2", "studio-mac", online = true, selected = false),
            DrawerHostOption("h3", "offline-box", online = false, selected = false),
        )
        mountDrawer(
            agentName = "djbd-cachyos · DSH · main",
            transportRoute = RemoteTransportRoute.P2P,
            hostMenuProvider = {
                DrawerHostMenuState(
                    activeHostName = "djbd-cachyos",
                    hosts = hosts,
                    switchingHostId = switchingHostId,
                    onRefreshHosts = { refreshCount++ },
                    onSelectHost = { id ->
                        selectedHosts += id
                        switchingHostId = id
                    },
                )
            },
        )

        compose.onNodeWithTag("drawer-host-switcher").assertHeightIsAtLeast(48.dp).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("drawer-host-chevron", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("djbd-cachyos").assertIsDisplayed()
        compose.onNodeWithText("dsh.r2049.cn").assertDoesNotExist()
        compose.onNodeWithContentDescription("DSH · main P2P").assertIsDisplayed()

        compose.onNodeWithTag("drawer-host-switcher").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("drawer-host-menu").assertIsDisplayed()
        compose.onNodeWithTag("drawer-host-refresh").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals(1, refreshCount) }

        compose.onNodeWithTag("drawer-host-option:h3").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertIsNotEnabled()
        compose.onNodeWithTag("drawer-host-option:h2").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertIsEnabled().performClick()
        compose.waitForIdle()

        compose.runOnIdle { assertEquals(listOf("h2"), selectedHosts) }
        compose.onNodeWithTag("drawer-host-menu").assertDoesNotExist()
        compose.onNodeWithTag("drawer-host-switching-indicator").assertIsDisplayed()
        compose.onNodeWithTag("drawer-host-switcher").assertIsNotEnabled()
    }

    @Test
    fun `底栏后端Agent选择器完整覆盖多Agent与切换中态`() {
        val selectedAgents = mutableListOf<String>()
        var agentMenu by mutableStateOf<DrawerAgentMenuState?>(multiAgentMenu { selectedAgents += it })
        mountDrawer(agentMenuProvider = { agentMenu })

        compose.onNodeWithTag("drawer-agent-switcher").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("drawer-agent-chevron", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("drawer-agent-switcher").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("drawer-agent-menu").assertIsDisplayed()
        compose.onNodeWithTag("drawer-agent-option:claude").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertIsNotEnabled()
        compose.onNodeWithTag("drawer-agent-option:codex").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertIsEnabled().performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(listOf("codex"), selectedAgents) }
        compose.onNodeWithTag("drawer-agent-menu").assertDoesNotExist()

        compose.runOnIdle { agentMenu = agentMenu?.copy(switchingAgentId = "codex") }
        compose.waitForIdle()
        compose.onNodeWithTag("drawer-agent-switching-indicator").assertIsDisplayed()
        compose.onNodeWithTag("drawer-agent-switcher").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertIsNotEnabled()
        compose.onNodeWithTag("drawer-agent-chevron", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun 当前工作台掉线仍能切换在线电脑或同电脑其他可用后端() {
        val selected = mutableListOf<String>()
        val menu = multiAgentMenu { selected += it }
        val computers = DrawerHostMenuState(
            activeHostName = "旧电脑",
            hosts = listOf(
                DrawerHostOption("old", "旧电脑", true, true),
                DrawerHostOption("other", "备用电脑", true, false),
            ),
            onSelectHost = { selected += it },
        )
        mountDrawer(onlineProvider = { false }, hostMenuProvider = { computers }, agentMenuProvider = { menu })
        compose.onNodeWithTag("drawer-agent-switcher").assertIsEnabled().performClick()
        compose.onNodeWithTag("drawer-agent-option:claude").assertIsNotEnabled()
        compose.onNodeWithTag("drawer-agent-option:codex").assertIsEnabled().performClick()
        compose.onNodeWithTag("drawer-host-switcher").assertIsEnabled().performClick()
        compose.onNodeWithTag("drawer-host-option:other").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("codex", "other"), selected) }
    }

    @Test
    fun 当前后端在线时仍可查看其他离线后端() {
        val menu = DrawerAgentMenuState(
            activeAgentLabel = "DSH",
            agents = listOf(
                DrawerAgentOption("dsh", "DSH", online = true, selected = true),
                DrawerAgentOption("codex", "Codex", online = false, selected = false),
            ),
            onSelectAgent = {},
        )
        mountDrawer(agentMenuProvider = { menu })
        compose.onNodeWithTag("drawer-agent-switcher").assertIsEnabled().performClick()
        compose.onNodeWithTag("drawer-agent-option:codex").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun `底栏后端Agent选择器完整覆盖单Agent与离线与无数据三态`() {
        var online by mutableStateOf(true)
        var agentMenu by mutableStateOf<DrawerAgentMenuState?>(
            DrawerAgentMenuState("DSH", listOf(DrawerAgentOption("dsh", "DSH", true, true)), onSelectAgent = {}),
        )
        mountDrawer(onlineProvider = { online }, agentMenuProvider = { agentMenu })

        // 单 Agent 展示当前名且隐藏箭头
        compose.onNodeWithText("DSH").assertIsDisplayed()
        compose.onNodeWithTag("drawer-agent-chevron", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("drawer-agent-switcher").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertIsNotEnabled()

        // 离线态禁用且不展开
        compose.runOnIdle {
            online = false
            agentMenu = multiAgentMenu {}.copy(enabled = false)
        }
        compose.waitForIdle()
        compose.onNodeWithTag("drawer-agent-switcher").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertIsNotEnabled()
        compose.onNodeWithTag("drawer-agent-menu").assertDoesNotExist()

        // 在线但无数据展示诚实空态文案
        compose.runOnIdle {
            online = true
            agentMenu = DrawerAgentMenuState(null, emptyList(), enabled = true, onSelectAgent = {})
        }
        compose.waitForIdle()
        val expectedEmptyLabel = InstrumentationRegistry.getInstrumentation().targetContext
            .resources.getString(UiR.string.drawer_agent_empty)
        compose.onNodeWithText(expectedEmptyLabel).assertIsDisplayed()
        compose.onNodeWithTag("drawer-agent-switcher").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertIsNotEnabled()
    }

    @Test
    fun `顶栏与抽屉连接状态文案正确映射四类真实路由与兜底态`() {
        assertEquals("LAN", transportRouteLabel(RemoteTransportRoute.LAN))
        assertEquals("P2P", transportRouteLabel(RemoteTransportRoute.P2P))
        assertEquals("TURN", transportRouteLabel(RemoteTransportRoute.TURN))
        assertEquals("Relay", transportRouteLabel(RemoteTransportRoute.RELAY))

        assertEquals("LAN", connectionLabel(StreamHealth.LIVE, RemoteTransportRoute.LAN))
        assertEquals("P2P", connectionLabel(StreamHealth.LIVE, RemoteTransportRoute.P2P))
        assertEquals("TURN", connectionLabel(StreamHealth.LIVE, RemoteTransportRoute.TURN))
        assertEquals("Relay", connectionLabel(StreamHealth.LIVE, RemoteTransportRoute.RELAY))
        assertEquals("已连接", connectionLabel(StreamHealth.LIVE, null))
        assertEquals("已连接", connectionLabel(StreamHealth.LIVE))

        assertEquals("实时通道未建立", connectionLabel(StreamHealth.IDLE, RemoteTransportRoute.LAN))
        assertEquals("正在连接…", connectionLabel(StreamHealth.CONNECTING, RemoteTransportRoute.P2P))
        assertEquals("重连中…", connectionLabel(StreamHealth.RECONNECTING, RemoteTransportRoute.TURN))
        assertEquals("通道已断开", connectionLabel(StreamHealth.FAILED, RemoteTransportRoute.RELAY))

        assertEquals("LAN", accountConnectionLabel(null, true, StreamHealth.LIVE, RemoteTransportRoute.LAN))
        assertEquals("P2P", accountConnectionLabel(null, true, StreamHealth.LIVE, RemoteTransportRoute.P2P))
        assertEquals("TURN", accountConnectionLabel(null, true, StreamHealth.LIVE, RemoteTransportRoute.TURN))
        assertEquals("Relay", accountConnectionLabel(null, true, StreamHealth.LIVE, RemoteTransportRoute.RELAY))
        assertEquals("在线", accountConnectionLabel(null, true, StreamHealth.LIVE, null))
        assertEquals("离线", accountConnectionLabel(null, false, StreamHealth.LIVE, RemoteTransportRoute.LAN))
        assertEquals("DSH TURN", accountConnectionLabel("DSH", true, StreamHealth.LIVE, RemoteTransportRoute.TURN))
        assertEquals("DSH 在线", accountConnectionLabel("DSH", true, StreamHealth.LIVE, null))
        assertEquals("DSH 离线", accountConnectionLabel("DSH", false, StreamHealth.LIVE, RemoteTransportRoute.TURN))
        assertEquals("DSH 正在连接…", accountConnectionLabel("DSH", true, StreamHealth.CONNECTING, RemoteTransportRoute.LAN))
    }

    private fun multiAgentMenu(onSelect: (String) -> Unit) = DrawerAgentMenuState(
        activeAgentLabel = "DSH",
        agents = listOf(
            DrawerAgentOption("dsh", "DSH", online = true, selected = true),
            DrawerAgentOption("codex", "Codex", online = true, selected = false),
            DrawerAgentOption("claude", "Claude", online = false, selected = false),
        ),
        onSelectAgent = onSelect,
    )
}
