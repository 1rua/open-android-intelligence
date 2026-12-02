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

    @Test
    fun `顶栏移除副标题与信号缝线且底栏移除附件库与退出登录并将设置右置`() {
        var settingsClicks = 0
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
                        onOpenSettings = { settingsClicks++ },
                        onCloseDrawer = {},
                        showClose = true,
                        accountName = "alice",
                        agentName = "DSH",
                        streamHealth = StreamHealth.LIVE,
                        online = true,
                        agentMenu = DrawerAgentMenuState(
                            activeAgentLabel = "DSH",
                            agents = listOf(
                                DrawerAgentOption("dsh", "DSH", online = true, selected = true),
                                DrawerAgentOption("codex", "Codex", online = true, selected = false),
                            ),
                            onSelectAgent = {},
                        ),
                    )
                }
            }
        }

        // 顶栏精简：保留主标题与关闭按钮，移除左侧信号缝线装饰与副标题 "Agent Gateway"
        val titleRowBounds = compose.onNodeWithTag("drawer-header-title-row")
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val brandTitleBounds = compose.onNodeWithText("Open Android Intelligence")
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        assertEquals(
            "移除 SignalStitch 竖线装饰后，主标题应直接贴齐标题行左缘",
            titleRowBounds.left,
            brandTitleBounds.left,
            1f,
        )
        compose.onNodeWithContentDescription("关闭抽屉").assertIsDisplayed()
        compose.onNodeWithText("Agent Gateway").assertDoesNotExist()

        // 抽屉不再渲染附件库和退出登录
        compose.onNodeWithText("附件库").assertDoesNotExist()
        compose.onNodeWithText("退出登录").assertDoesNotExist()

        // 设置按钮位于底栏右侧，且与左侧 Agent 选择器不重叠
        val agentBounds = compose.onNodeWithTag("drawer-agent-switcher")
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val settingsBounds = compose.onNodeWithTag("drawer-settings-button")
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "设置按钮应位于后端 Agent 选择器右侧: agentRight=${agentBounds.right}, settingsLeft=${settingsBounds.left}",
            settingsBounds.left >= agentBounds.right - 1f,
        )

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
                        onOpenSettings = {},
                        onCloseDrawer = {},
                        accountName = "alice",
                        agentName = "djbd-cachyos · DSH · main",
                        streamHealth = StreamHealth.LIVE,
                        online = true,
                        transportRoute = RemoteTransportRoute.P2P,
                        hostMenu = DrawerHostMenuState(
                            activeHostName = "djbd-cachyos",
                            hosts = hosts,
                            switchingHostId = switchingHostId,
                            onRefreshHosts = { refreshCount++ },
                            onSelectHost = { id ->
                                selectedHosts += id
                                switchingHostId = id
                            },
                        ),
                    )
                }
            }
        }

        // 第 2 行展示 Host 名而非域名；第 3 行去重 Host 前缀并展示真实传输方式
        compose.onNodeWithTag("drawer-host-switcher").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("drawer-host-chevron", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("djbd-cachyos").assertIsDisplayed()
        compose.onNodeWithText("dsh.r2049.cn").assertDoesNotExist()
        compose.onNodeWithContentDescription("DSH · main P2P").assertIsDisplayed()
        compose.onNodeWithTag("drawer-host-menu").assertDoesNotExist()

        // 点击展开 Host 列表并触发刷新
        compose.onNodeWithTag("drawer-host-switcher").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("drawer-host-menu").assertIsDisplayed()
        compose.onNodeWithTag("drawer-host-refresh").performClick()
        compose.runOnIdle { assertEquals(1, refreshCount) }

        // 离线 Host 不可点，在线目标 Host 点击后触发回调、收起列表并进入切换中禁用态
        compose.onNodeWithTag("drawer-host-option:h3").assertIsNotEnabled()
        compose.onNodeWithTag("drawer-host-option:h2").assertIsEnabled().performClick()
        compose.waitForIdle()

        compose.runOnIdle { assertEquals(listOf("h2"), selectedHosts) }
        compose.onNodeWithTag("drawer-host-menu").assertDoesNotExist()
        compose.onNodeWithTag("drawer-host-switching-indicator").assertIsDisplayed()
        compose.onNodeWithTag("drawer-host-chevron", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("drawer-host-switcher").assertIsNotEnabled()
    }

    @Test
    fun `底栏后端Agent选择器完整覆盖多Agent与切换中与单Agent与离线无数据四态`() {
        val selectedAgents = mutableListOf<String>()
        var online by mutableStateOf(true)
        var agentMenu by mutableStateOf<DrawerAgentMenuState?>(
            DrawerAgentMenuState(
                activeAgentLabel = "DSH",
                agents = listOf(
                    DrawerAgentOption("dsh", "DSH", online = true, selected = true),
                    DrawerAgentOption("codex", "Codex", online = true, selected = false),
                    DrawerAgentOption("claude", "Claude", online = false, selected = false),
                ),
                onSelectAgent = { id -> selectedAgents += id },
            ),
        )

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
                        onOpenSettings = {},
                        onCloseDrawer = {},
                        accountName = "alice",
                        online = online,
                        streamHealth = StreamHealth.LIVE,
                        agentMenu = agentMenu,
                    )
                }
            }
        }

        // 态 1：多 Agent（≥2）可展开并切换，离线项禁用，选中后收起
        compose.onNodeWithTag("drawer-agent-switcher").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("drawer-agent-chevron", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("drawer-agent-switcher").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("drawer-agent-menu").assertIsDisplayed()
        compose.onNodeWithTag("drawer-agent-option:claude").assertIsNotEnabled()
        compose.onNodeWithTag("drawer-agent-option:codex").assertIsEnabled().performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(listOf("codex"), selectedAgents) }
        compose.onNodeWithTag("drawer-agent-menu").assertDoesNotExist()

        // 态 2：切换中（spinner 显示且禁用点击）
        compose.runOnIdle {
            agentMenu = agentMenu?.copy(switchingAgentId = "codex")
        }
        compose.waitForIdle()
        compose.onNodeWithTag("drawer-agent-switching-indicator").assertIsDisplayed()
        compose.onNodeWithTag("drawer-agent-switcher").assertIsNotEnabled()
        compose.onNodeWithTag("drawer-agent-chevron", useUnmergedTree = true).assertDoesNotExist()

        // 态 3：单 Agent（展示当前名、隐藏展开箭头、不误导可切换）
        compose.runOnIdle {
            agentMenu = DrawerAgentMenuState(
                activeAgentLabel = "DSH",
                agents = listOf(DrawerAgentOption("dsh", "DSH", online = true, selected = true)),
                onSelectAgent = { id -> selectedAgents += id },
            )
        }
        compose.waitForIdle()
        compose.onNodeWithText("DSH").assertIsDisplayed()
        compose.onNodeWithTag("drawer-agent-chevron", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("drawer-agent-switcher").assertIsNotEnabled()

        // 态 4a：离线（禁用态，不展开）
        compose.runOnIdle {
            online = false
            agentMenu = DrawerAgentMenuState(
                activeAgentLabel = "DSH",
                agents = listOf(
                    DrawerAgentOption("dsh", "DSH", online = true, selected = true),
                    DrawerAgentOption("codex", "Codex", online = true, selected = false),
                ),
                enabled = false,
                onSelectAgent = { id -> selectedAgents += id },
            )
        }
        compose.waitForIdle()
        compose.onNodeWithTag("drawer-agent-switcher").assertIsNotEnabled()
        compose.onNodeWithTag("drawer-agent-chevron", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("drawer-agent-menu").assertDoesNotExist()

        // 态 4b：在线但无数据（展示诚实空占位文案，不造假选项）
        compose.runOnIdle {
            online = true
            agentMenu = DrawerAgentMenuState(
                activeAgentLabel = null,
                agents = emptyList(),
                enabled = true,
                onSelectAgent = { id -> selectedAgents += id },
            )
        }
        compose.waitForIdle()
        val expectedEmptyLabel = InstrumentationRegistry.getInstrumentation().targetContext
            .resources.getString(UiR.string.drawer_agent_empty)
        compose.onNodeWithText(expectedEmptyLabel).assertIsDisplayed()
        compose.onNodeWithTag("drawer-agent-switcher").assertIsNotEnabled()
        compose.onNodeWithTag("drawer-agent-chevron", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `顶栏与抽屉连接状态文案正确映射四类真实路由与兜底态`() {
        assertEquals("LAN", transportRouteLabel(RemoteTransportRoute.LAN))
        assertEquals("P2P", transportRouteLabel(RemoteTransportRoute.P2P))
        assertEquals("TURN", transportRouteLabel(RemoteTransportRoute.TURN))
        assertEquals("Relay", transportRouteLabel(RemoteTransportRoute.RELAY))

        // LIVE + 路由 -> 真实连接方式；LIVE + null -> 兜底原“已连接”
        assertEquals("LAN", connectionLabel(StreamHealth.LIVE, RemoteTransportRoute.LAN))
        assertEquals("P2P", connectionLabel(StreamHealth.LIVE, RemoteTransportRoute.P2P))
        assertEquals("TURN", connectionLabel(StreamHealth.LIVE, RemoteTransportRoute.TURN))
        assertEquals("Relay", connectionLabel(StreamHealth.LIVE, RemoteTransportRoute.RELAY))
        assertEquals("已连接", connectionLabel(StreamHealth.LIVE, null))
        assertEquals("已连接", connectionLabel(StreamHealth.LIVE))

        // 非 LIVE 态严格保持原有文案，不被 transportRoute 污染
        assertEquals("实时通道未建立", connectionLabel(StreamHealth.IDLE, RemoteTransportRoute.LAN))
        assertEquals("正在连接…", connectionLabel(StreamHealth.CONNECTING, RemoteTransportRoute.P2P))
        assertEquals("重连中…", connectionLabel(StreamHealth.RECONNECTING, RemoteTransportRoute.TURN))
        assertEquals("通道已断开", connectionLabel(StreamHealth.FAILED, RemoteTransportRoute.RELAY))

        // 抽屉账号连接状态映射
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
}
