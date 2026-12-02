package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class WorkspaceConversationBrowserTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun close() {
        scope.cancel()
    }

    private fun buildController(): WorkbenchController = WorkbenchController(
        scope = scope,
        repository = StubConversationRepository(),
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        scopeFactory = { ConversationScope("p", "g", "a", "i") },
        supportsConversationManagement = true,
        supportsConversationRename = true,
        supportsConversationArchive = true,
    )

    private fun sampleGroups(): List<WorkspaceConversationGroup> = listOf(
        WorkspaceConversationGroup(
            workspaceKey = "ws-one",
            title = "核心仓库",
            subtitle = "/repo/core",
            isActive = true,
            threads = Loadable.Ready(
                listOf(
                    ConversationSummary(ConversationId("t1"), "工作区一对话", 1000L, false),
                )
            ),
        ),
        WorkspaceConversationGroup(
            workspaceKey = "ws-two",
            title = "文档仓库",
            subtitle = "/repo/docs",
            isActive = false,
            threads = Loadable.Ready(
                listOf(
                    ConversationSummary(ConversationId("t2"), "工作区二对话", 2000L, false),
                )
            ),
        ),
    )

    @Test
    fun `刷新会话按钮存在强制恢复回调时只执行完整恢复`() {
        var forceRefreshCount = 0
        var catalogRefreshCount = 0
        var currentListRefreshCount = 0
        val menu = WorkspaceMenuState(
            agentTitle = "主力电脑 · DSH",
            groups = sampleGroups(),
            onRefreshCatalog = { catalogRefreshCount++ },
            onForceRefresh = { forceRefreshCount++ },
        )

        compose.setContent {
            MaterialTheme {
                WorkspaceConversationBrowser(
                    workspaceMenu = menu,
                    activeThreadId = null,
                    onOpenThread = {},
                    onCreateThread = {},
                    onRefresh = { currentListRefreshCount++ },
                )
            }
        }

        compose.onNodeWithContentDescription("刷新会话").performClick()

        assertEquals(1, forceRefreshCount)
        assertEquals(0, catalogRefreshCount)
        assertEquals(0, currentListRefreshCount)
    }

    @Test
    fun `刷新会话按钮缺少强制恢复回调时保持目录与列表刷新语义`() {
        var catalogRefreshCount = 0
        var currentListRefreshCount = 0
        val menu = WorkspaceMenuState(
            agentTitle = "主力电脑 · DSH",
            groups = sampleGroups(),
            onRefreshCatalog = { catalogRefreshCount++ },
        )

        compose.setContent {
            MaterialTheme {
                WorkspaceConversationBrowser(
                    workspaceMenu = menu,
                    activeThreadId = null,
                    onOpenThread = {},
                    onCreateThread = {},
                    onRefresh = { currentListRefreshCount++ },
                )
            }
        }

        compose.onNodeWithContentDescription("刷新会话").performClick()

        assertEquals(1, catalogRefreshCount)
        assertEquals(1, currentListRefreshCount)
    }

    @Test
    fun `打开抽屉自动触发工作区水合并按工作区分组展示且移除文件夹管理`() {
        val controller = buildController()
        var hydrateCount = 0
        val menu = WorkspaceMenuState(
            agentTitle = "主力电脑 · DSH",
            groups = sampleGroups(),
            onHydrate = { hydrateCount++ },
        )

        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(
                    controller = controller,
                    gatewayLabel = "https://remote.example",
                    onOpenSettings = {},
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = {},
                    onLogout = {},
                    workspaceMenu = menu,
                )
            }
        }

        // 打开抽屉后自动触发水合
        compose.onNodeWithContentDescription("打开会话抽屉").performClick()
        compose.waitForIdle()
        assertTrue("打开抽屉时应自动触发 onHydrate()", hydrateCount >= 1)

        // 同时展示多个工作区及其下属会话
        compose.onNodeWithTag("workspace-group-header:ws-one").assertIsDisplayed()
        compose.onNodeWithTag("workspace-group-header:ws-two").assertIsDisplayed()
        compose.onNodeWithText("工作区一对话").assertIsDisplayed()
        compose.onNodeWithText("工作区二对话").assertIsDisplayed()

        // 彻底移除文件夹创建/管理/移动入口
        compose.onNodeWithContentDescription("管理文件夹").assertDoesNotExist()
        compose.onNodeWithText("新建文件夹").assertDoesNotExist()
        compose.onNodeWithText("移动到文件夹").assertDoesNotExist()
    }

    @Test
    fun `点击工作区头部可折叠与展开其下会话列表`() {
        val menu = WorkspaceMenuState(
            agentTitle = "主力电脑 · DSH",
            groups = sampleGroups(),
        )

        compose.setContent {
            MaterialTheme {
                ThreadDrawer(
                    gatewayLabel = "https://remote.example",
                    threads = Loadable.Empty,
                    activeThreadId = "t1",
                    onOpenThread = {},
                    onCreateThread = {},
                    onRefresh = {},
                    onOpenSettings = {},
                    onCloseDrawer = {},
                    onLogout = {},
                    managementSupported = true,
                    online = true,
                    workspaceMenu = menu,
                )
            }
        }

        compose.onNodeWithText("工作区二对话").assertIsDisplayed()
        compose.onNodeWithTag("workspace-group-header:ws-two").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("工作区二对话").assertDoesNotExist()

        compose.onNodeWithTag("workspace-group-header:ws-two").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("工作区二对话").assertIsDisplayed()
    }

    @Test
    fun `点击非当前工作区会话与工作区新建按钮正确触发对应回调`() {
        val opened = mutableListOf<Pair<String, String>>()
        val created = mutableListOf<String>()
        var closedDrawer = 0
        val menu = WorkspaceMenuState(
            agentTitle = "主力电脑 · DSH",
            groups = sampleGroups(),
            onOpenWorkspaceThread = { ws, threadId -> opened += ws to threadId },
            onCreateWorkspaceThread = { ws -> created += ws },
        )

        compose.setContent {
            MaterialTheme {
                ThreadDrawer(
                    gatewayLabel = "https://remote.example",
                    threads = Loadable.Empty,
                    activeThreadId = "t1",
                    onOpenThread = {},
                    onCreateThread = {},
                    onRefresh = {},
                    onOpenSettings = {},
                    onCloseDrawer = { closedDrawer++ },
                    onLogout = {},
                    managementSupported = true,
                    online = true,
                    workspaceMenu = menu,
                )
            }
        }

        compose.onNodeWithTag("workspace-thread:ws-two:t2").performClick()
        compose.onNodeWithTag("workspace-group-create:ws-two").performClick()
        compose.runOnIdle {
            assertEquals(listOf("ws-two" to "t2"), opened)
            assertEquals(listOf("ws-two"), created)
            assertEquals(2, closedDrawer)
        }
    }

    @Test
    fun `工作区头部移除快捷切换按钮且离线空工作区禁用新建`() {
        val events = mutableListOf<String>()
        val activeWorkspace = sampleGroups().first()
        val emptyWorkspace = WorkspaceConversationGroup(
            workspaceKey = "ws-empty",
            title = "空工作区",
            threads = Loadable.Ready(emptyList()),
        )
        val menu = WorkspaceMenuState(
            groups = listOf(activeWorkspace, emptyWorkspace),
            onCreateWorkspaceThread = { events += "在工作区新建:$it" },
            onSelectWorkspace = { events += "切换:$it" },
        )

        compose.setContent {
            MaterialTheme {
                ThreadDrawer(
                    gatewayLabel = "https://remote.example",
                    threads = Loadable.Empty,
                    activeThreadId = "t1",
                    onOpenThread = {},
                    onCreateThread = { events += "在当前工作区新建" },
                    onRefresh = {},
                    onOpenSettings = {},
                    onCloseDrawer = { events += "关闭抽屉" },
                    onLogout = {},
                    managementSupported = true,
                    online = false,
                    workspaceMenu = menu,
                )
            }
        }

        val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
        val activeSwitchLabel = resources.getString(UiR.string.conv_workspace_switch_cd, activeWorkspace.title)
        val emptySwitchLabel = resources.getString(UiR.string.conv_workspace_switch_cd, emptyWorkspace.title)
        val emptyNotice = resources.getString(UiR.string.conv_workspace_no_sessions)

        compose.onNodeWithContentDescription(activeSwitchLabel).assertDoesNotExist()
        compose.onNodeWithContentDescription(emptySwitchLabel).assertDoesNotExist()
        compose.onNodeWithText(emptyNotice).assertIsDisplayed()
        compose.onNodeWithTag("workspace-group-create:ws-empty").assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(events.isEmpty())
        }
    }

    @Test
    fun `工作区浏览器保留排序切换与受控删除能力且不展示文件夹入口`() {
        val sortedModes = mutableListOf<ConversationSortMode>()
        val deletedIds = mutableListOf<String>()
        val menu = WorkspaceMenuState(
            agentTitle = "主力电脑 · DSH",
            groups = sampleGroups(),
        )
        var deleteSupported by mutableStateOf(true)

        compose.setContent {
            MaterialTheme {
                WorkspaceConversationBrowser(
                    workspaceMenu = menu,
                    activeThreadId = "t1",
                    onOpenThread = {},
                    onCreateThread = {},
                    onRefresh = {},
                    organization = ConversationOrganization(),
                    managementSupported = true,
                    deleteSupported = deleteSupported,
                    archiveSupported = true,
                    renameSupported = true,
                    online = true,
                    actions = ConversationBrowserActions(
                        sort = { sortedModes += it },
                        delete = { deletedIds += it },
                    ),
                )
            }
        }

        // 排序切换生效
        compose.onNodeWithTag("workspace-browser-sort-button").performClick()
        compose.onNodeWithText("自定义顺序").performClick()
        compose.runOnIdle {
            assertEquals(listOf(ConversationSortMode.CUSTOM), sortedModes)
        }

        // 支持删除时打开更多菜单并确认删除
        compose.onNodeWithContentDescription("管理会话 工作区一对话").performClick()
        compose.onNodeWithText("删除对话").performClick()
        compose.onNodeWithText("确定删除“工作区一对话”？对话记录将从 Gateway 删除。").assertIsDisplayed()
        compose.onNodeWithText("删除").performClick()
        compose.runOnIdle {
            assertEquals(listOf("t1"), deletedIds)
        }

        // 禁用删除时给出不支持提示，且始终不存在文件夹入口
        deleteSupported = false
        compose.waitForIdle()
        compose.onNodeWithContentDescription("管理会话 工作区一对话").performClick()
        compose.onNodeWithText("当前 Agent 不支持删除对话").assertIsDisplayed()
        compose.onNodeWithContentDescription("管理文件夹").assertDoesNotExist()
        compose.onNodeWithText("新建文件夹").assertDoesNotExist()
        compose.onNodeWithText("移动到文件夹").assertDoesNotExist()
    }

    @Test
    fun `工作区折叠与展开时相邻标题平滑移动且收敛后不留空隙`() {
        val menu = WorkspaceMenuState(
            agentTitle = "主力电脑 · DSH",
            groups = sampleGroups(),
        )

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme {
                    WorkspaceConversationBrowser(
                        workspaceMenu = menu,
                        activeThreadId = "t1",
                        onOpenThread = {},
                        onCreateThread = {},
                        onRefresh = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        val wsOneHeaderBoundsBefore = compose.onNodeWithTag("workspace-group-header:ws-one")
            .fetchSemanticsNode().boundsInRoot
        val wsTwoHeaderTopExpanded = compose.onNodeWithTag("workspace-group-header:ws-two")
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(wsTwoHeaderTopExpanded > wsOneHeaderBoundsBefore.bottom + 20f)

        // 手动推进帧验证折叠不是瞬切，而是经历中间过渡态再收敛卸载
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("workspace-group-header:ws-one").performClick()
        compose.waitForIdle()
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        val wsTwoHeaderTopMidCollapse = compose.onNodeWithTag("workspace-group-header:ws-two")
            .fetchSemanticsNode().boundsInRoot.top

        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithText("工作区一对话").assertDoesNotExist()
        compose.onNodeWithTag("workspace-thread:ws-one:t1").assertDoesNotExist()

        val wsOneHeaderBoundsCollapsed = compose.onNodeWithTag("workspace-group-header:ws-one")
            .fetchSemanticsNode().boundsInRoot
        val wsTwoHeaderTopCollapsed = compose.onNodeWithTag("workspace-group-header:ws-two")
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(
            "折叠中段相邻工作区应位于展开位与收起位之间（非瞬切亦非停滞）: expanded=$wsTwoHeaderTopExpanded, mid=$wsTwoHeaderTopMidCollapse, collapsed=$wsTwoHeaderTopCollapsed",
            wsTwoHeaderTopMidCollapse < wsTwoHeaderTopExpanded && wsTwoHeaderTopMidCollapse > wsTwoHeaderTopCollapsed,
        )
        val maxExpectedGapPx = with(compose.density) { 16.dp.toPx() }
        assertTrue(
            "折叠收敛后工作区之间不得残留幽灵空隙: gap=${wsTwoHeaderTopCollapsed - wsOneHeaderBoundsCollapsed.bottom}",
            wsTwoHeaderTopCollapsed - wsOneHeaderBoundsCollapsed.bottom <= maxExpectedGapPx,
        )

        // 再次展开后，相邻标题依次经过中间位置并回到原位。
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("workspace-group-header:ws-one").performClick()
        compose.waitForIdle()
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        val wsTwoHeaderTopMidExpand = compose.onNodeWithTag("workspace-group-header:ws-two")
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(
            "展开中段相邻工作区应位于收起位与展开位之间（平滑下推而非瞬切）: collapsed=$wsTwoHeaderTopCollapsed, mid=$wsTwoHeaderTopMidExpand, expanded=$wsTwoHeaderTopExpanded",
            wsTwoHeaderTopMidExpand > wsTwoHeaderTopCollapsed && wsTwoHeaderTopMidExpand < wsTwoHeaderTopExpanded,
        )

        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithText("工作区一对话").assertIsDisplayed()
        val wsTwoHeaderTopReexpanded = compose.onNodeWithTag("workspace-group-header:ws-two")
            .fetchSemanticsNode().boundsInRoot.top
        assertEquals(wsTwoHeaderTopExpanded, wsTwoHeaderTopReexpanded, 2f)
    }

    @Test
    fun `展开一百六十条会话的工作区时首批帧仍只挂载可视区附近的正常高度行`() {
        val largeGroup = sampleGroups().first().copy(
            threads = Loadable.Ready(List(160) { index ->
                ConversationSummary(ConversationId("bulk-$index"), "会话 $index", 160L - index)
            }),
        )
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme {
                    WorkspaceConversationBrowser(
                        workspaceMenu = WorkspaceMenuState(groups = listOf(largeGroup)),
                        activeThreadId = null,
                        onOpenThread = {},
                        onCreateThread = {},
                        onRefresh = {},
                    )
                }
            }
        }

        val header = compose.onNodeWithTag("workspace-group-header:ws-one")
        val rowMatcher = SemanticsMatcher("大工作区会话行") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("workspace-thread:ws-one:bulk-") == true
        }
        // 语义查询对象会缓存节点标识，每帧重新查找，以计入折叠后重新挂载的会话行。
        fun rowCount() = compose.onAllNodes(rowMatcher).fetchSemanticsNodes().size
        fun firstRow() = compose.onNodeWithTag("workspace-thread:ws-one:bulk-0")
        fun firstRowHeight() = firstRow().getUnclippedBoundsInRoot().let { it.bottom - it.top }
        val stableCount = rowCount()
        val stableHeight = firstRowHeight()
        assertTrue("稳定展开时只挂载可视区附近的行，实际挂载 $stableCount 行", stableCount in 1..16)

        header.performClick()
        assertEquals(0, rowCount())
        compose.mainClock.autoAdvance = false
        header.performClick()
        val earlyCounts = List(6) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            rowCount().also { count ->
                if (count > 0) assertEquals(stableHeight, firstRowHeight())
            }
        }
        // 为惰性预取留余量，同时拦截零高列表项导致的整组挂载。
        assertTrue("展开前六帧的挂载数应接近稳定值 $stableCount，实际为 $earlyCounts", earlyCounts.all { it <= stableCount * 2 })
        assertTrue("展开前六帧至少应有一帧出现会话行，实际为 $earlyCounts", earlyCounts.any { it > 0 })

        compose.mainClock.autoAdvance = true
        firstRow().assertIsDisplayed()
    }

    @Test
    fun `重复工作区与组内重复会话各显示一次且当前组可重排`() {
        val active = sampleGroups().first().copy(
            threads = Loadable.Ready(listOf(
                ConversationSummary(ConversationId("t1"), "旧标题", 1000L),
                ConversationSummary(ConversationId("t1"), "最新标题", 3000L),
                ConversationSummary(ConversationId("t2"), "第二条会话", 2000L),
            )),
        )
        val duplicate = active.copy(title = "重复目录项", isActive = false, threads = Loadable.Loading)
        val other = sampleGroups().last()
        val otherThread = (other.threads as Loadable.Ready).value.single()
        val reordered = mutableListOf<List<String>>()
        compose.setContent {
            MaterialTheme {
                WorkspaceConversationBrowser(
                    workspaceMenu = WorkspaceMenuState(groups = listOf(
                        duplicate, active, other.copy(threads = Loadable.Ready(listOf(otherThread, otherThread))),
                    )),
                    activeThreadId = null,
                    onOpenThread = {},
                    onCreateThread = {},
                    onRefresh = {},
                    managementSupported = true,
                    actions = ConversationBrowserActions(reorder = { reordered += it }),
                )
            }
        }

        compose.onAllNodesWithTag("workspace-group-header:ws-one").assertCountEquals(1)
        compose.onNodeWithText("重复目录项").assertDoesNotExist()
        compose.onAllNodesWithTag("workspace-thread:ws-one:t1").assertCountEquals(1)
        compose.onAllNodesWithTag("workspace-thread:ws-two:t2").assertCountEquals(1)
        compose.onNodeWithText("旧标题").assertDoesNotExist()
        compose.onNodeWithText("最新标题").assertIsDisplayed()
        val moveDown = compose.onNodeWithTag("workspace-thread:ws-one:t1")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "下移会话" }
        compose.runOnIdle {
            assertTrue(moveDown.action())
            assertEquals(listOf(listOf("t2", "t1")), reordered)
        }
    }

    @Test
    fun `会话行键区分旧编码发生碰撞的两组标识`() {
        // 直接测试原始字符串编码，用冒号构造旧键的分隔歧义。
        val first = "agent" to "work:t1"
        val second = "agent:work" to "t1"
        fun legacyKey(ids: Pair<String, String>) = "ws-row:${ids.first}:${ids.second}"

        assertEquals(legacyKey(first), legacyKey(second))
        assertNotEquals(
            workspaceThreadRowKey(first.first, first.second),
            workspaceThreadRowKey(second.first, second.second),
        )
    }

    @Test
    fun `含冒号的工作区与另一工作区各自打开同号会话`() {
        val threadId = ConversationId("t1")
        val first = sampleGroups().first().copy(
            workspaceKey = "agent",
            isActive = false,
            threads = Loadable.Ready(listOf(ConversationSummary(threadId, "同号会话一", 2000L))),
        )
        val second = sampleGroups().last().copy(
            workspaceKey = "agent:work",
            threads = Loadable.Ready(listOf(ConversationSummary(threadId, "同号会话二", 1000L))),
        )
        val opened = mutableListOf<Pair<String, String>>()
        compose.setContent {
            MaterialTheme {
                WorkspaceConversationBrowser(
                    workspaceMenu = WorkspaceMenuState(
                        groups = listOf(first, second),
                        onOpenWorkspaceThread = { workspace, thread -> opened += workspace to thread },
                    ),
                    activeThreadId = null,
                    onOpenThread = {},
                    onCreateThread = {},
                    onRefresh = {},
                )
            }
        }

        val browser = compose.onNodeWithTag("workspace-conversation-browser")
        browser.performScrollToNode(hasText("同号会话一"))
        compose.onNodeWithText("同号会话一").assertIsDisplayed().performClick()
        browser.performScrollToNode(hasText("同号会话二"))
        compose.onNodeWithText("同号会话二").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf("agent" to "t1", "agent:work" to "t1"), opened)
        }
    }

    @Test
    fun `减少动态模式下工作区折叠与展开正常降级且收敛准确`() {
        val menu = WorkspaceMenuState(
            agentTitle = "主力电脑 · DSH",
            groups = sampleGroups(),
        )

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true, durationScale = 0f)) {
                MaterialTheme {
                    WorkspaceConversationBrowser(
                        workspaceMenu = menu,
                        activeThreadId = "t1",
                        onOpenThread = {},
                        onCreateThread = {},
                        onRefresh = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("工作区二对话").assertIsDisplayed()
        compose.onNodeWithTag("workspace-group-header:ws-two").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("工作区二对话").assertDoesNotExist()
        compose.onNodeWithTag("workspace-thread:ws-two:t2").assertDoesNotExist()

        compose.onNodeWithTag("workspace-group-header:ws-two").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("工作区二对话").assertIsDisplayed()
        compose.onNodeWithTag("workspace-thread:ws-two:t2").assertIsDisplayed()
    }

    @Test
    fun `工作区折叠展开后当前工作区会话排序重排与选中打开不回归`() {
        val reorderedSnapshots = mutableListOf<List<String>>()
        val opened = mutableListOf<String>()
        val groups = listOf(
            WorkspaceConversationGroup(
                workspaceKey = "ws-one",
                title = "核心仓库",
                subtitle = "/repo/core",
                isActive = true,
                threads = Loadable.Ready(
                    listOf(
                        ConversationSummary(ConversationId("t1"), "第一条会话", 3000L, false),
                        ConversationSummary(ConversationId("t2"), "第二条会话", 2000L, false),
                    )
                ),
            ),
            WorkspaceConversationGroup(
                workspaceKey = "ws-two",
                title = "文档仓库",
                subtitle = "/repo/docs",
                isActive = false,
                threads = Loadable.Ready(
                    listOf(
                        ConversationSummary(ConversationId("t3"), "工作区二对话", 1000L, false),
                    )
                ),
            ),
        )

        compose.setContent {
            MaterialTheme {
                WorkspaceConversationBrowser(
                    workspaceMenu = WorkspaceMenuState(agentTitle = "主力电脑 · DSH", groups = groups),
                    activeThreadId = "t1",
                    onOpenThread = { opened += it },
                    onCreateThread = {},
                    onRefresh = {},
                    managementSupported = true,
                    online = true,
                    actions = ConversationBrowserActions(
                        reorder = { reorderedSnapshots += it },
                    ),
                )
            }
        }
        compose.waitForIdle()

        // 折叠再展开后，独立 LazyColumn 项的语义重排动作与打开回调保持完整可用
        compose.onNodeWithTag("workspace-group-header:ws-one").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("workspace-thread:ws-one:t1").assertDoesNotExist()

        compose.onNodeWithTag("workspace-group-header:ws-one").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("workspace-thread:ws-one:t2").assertIsDisplayed()

        // 触发无障碍上移重排操作，验证独立 item 与排序链路未回归
        val customActions = compose.onNodeWithTag("workspace-thread:ws-one:t2")
            .fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
        compose.runOnIdle {
            val moveUp = customActions.first { it.label == "上移会话" }
            assertTrue(moveUp.action())
        }
        compose.onNodeWithTag("workspace-thread:ws-one:t2").performClick()
        compose.runOnIdle {
            assertEquals(listOf(listOf("t2", "t1")), reorderedSnapshots)
            assertEquals(listOf("t2"), opened)
        }
    }

    @Test
    fun `折叠立即撤去子行交互并取消在途拖拽且展开后可重排`() {
        val opened = mutableListOf<String>()
        val reordered = mutableListOf<List<String>>()
        val groups = listOf(
            WorkspaceConversationGroup(
                workspaceKey = "ws-one",
                title = "核心仓库",
                subtitle = "/repo/core",
                isActive = true,
                threads = Loadable.Ready(
                    listOf(
                        ConversationSummary(ConversationId("t1"), "第一条会话", 3000L, false),
                        ConversationSummary(ConversationId("t2"), "第二条会话", 2000L, false),
                    )
                ),
            ),
            WorkspaceConversationGroup(
                workspaceKey = "ws-two",
                title = "文档仓库",
                subtitle = "/repo/docs",
                isActive = false,
                threads = Loadable.Ready(
                    listOf(ConversationSummary(ConversationId("t3"), "工作区二对话", 1000L, false))
                ),
            ),
        )

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true, durationScale = 1f)) {
                MaterialTheme {
                    WorkspaceConversationBrowser(
                        workspaceMenu = WorkspaceMenuState(agentTitle = "主力电脑 · DSH", groups = groups),
                        activeThreadId = "t1",
                        onOpenThread = { opened += it },
                        onCreateThread = {},
                        onRefresh = {},
                        managementSupported = true,
                        online = true,
                        actions = ConversationBrowserActions(reorder = { reordered += it }),
                    )
                }
            }
        }
        compose.waitForIdle()

        val firstBoundsBeforeDrag = compose.onNodeWithTag("workspace-thread:ws-one:t1")
            .fetchSemanticsNode().boundsInRoot
        val secondBoundsBeforeDrag = compose.onNodeWithTag("workspace-thread:ws-one:t2")
            .fetchSemanticsNode().boundsInRoot
        val dragDelta = secondBoundsBeforeDrag.center.y - firstBoundsBeforeDrag.center.y

        // 发起真实的长按跨行拖拽，但不松手：先验证拖拽已启动并越过目标行，再在手势进行中折叠分组
        // 关闭 autoAdvance，避免拖拽进行中边缘滚动协程的 delay(16) 循环阻塞 waitForIdle
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("workspace-thread:ws-one:t1").performTouchInput {
            down(pointerId = 0, position = center)
            advanceEventTime(600)
            moveTo(pointerId = 0, position = center + Offset(0f, dragDelta))
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        val firstBoundsMidDrag = compose.onNodeWithTag("workspace-thread:ws-one:t1")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "长按并跨行拖动后被拖行应实际向下位移: before=${firstBoundsBeforeDrag.top}, mid=${firstBoundsMidDrag.top}",
            firstBoundsMidDrag.top > firstBoundsBeforeDrag.top + 10f,
        )

        // 手指仍按下时折叠分组，子行和菜单应立即退出交互。
        compose.onNodeWithTag("workspace-group-header:ws-one")
            .performSemanticsAction(SemanticsActions.OnClick)
        repeat(3) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }

        compose.onNodeWithTag("workspace-thread:ws-one:t2").assertDoesNotExist()
        compose.onNodeWithContentDescription("管理会话 第一条会话").assertDoesNotExist()

        // 松开原先拖拽手指并等待折叠收敛：被折叠中断的拖拽不得提交任何排序，且子项安全卸载
        compose.onNodeWithTag("workspace-conversation-browser").performTouchInput {
            up(pointerId = 0)
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertTrue("折叠中断在途拖拽后，松手时不得提交排序或打开会话", reordered.isEmpty() && opened.isEmpty())
        compose.onNodeWithTag("workspace-thread:ws-one:t2").assertDoesNotExist()

        // 重新展开后，普通点击与完整长按跨行拖拽排序均须恢复正常提交
        compose.onNodeWithTag("workspace-group-header:ws-one").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("workspace-thread:ws-one:t1").assertIsDisplayed()
        compose.onNodeWithTag("workspace-thread:ws-one:t2").assertIsDisplayed()

        val firstBoundsExpanded = compose.onNodeWithTag("workspace-thread:ws-one:t1")
            .fetchSemanticsNode().boundsInRoot
        val secondBoundsExpanded = compose.onNodeWithTag("workspace-thread:ws-one:t2")
            .fetchSemanticsNode().boundsInRoot
        val expandedDragDelta = secondBoundsExpanded.center.y - firstBoundsExpanded.center.y
        compose.onNodeWithTag("workspace-thread:ws-one:t1").performTouchInput {
            down(center)
            advanceEventTime(600)
            moveTo(center + Offset(0f, expandedDragDelta))
            up()
        }
        compose.runOnIdle {
            assertEquals("重新展开后的正常长按跨行拖拽必须提交排序", listOf(listOf("t2", "t1")), reordered)
        }
        compose.onNodeWithTag("workspace-thread:ws-one:t2").performClick()
        assertEquals(listOf("t2"), opened)
    }

    @Test
    fun `工作区多次快速反转折叠方向仍能收敛回原位`() {
        val menu = WorkspaceMenuState(
            agentTitle = "主力电脑 · DSH",
            groups = sampleGroups(),
        )
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false, durationScale = 1f)) {
                MaterialTheme {
                    WorkspaceConversationBrowser(
                        workspaceMenu = menu,
                        activeThreadId = "t1",
                        onOpenThread = {},
                        onCreateThread = {},
                        onRefresh = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        val wsTwoTopOriginal = compose.onNodeWithTag("workspace-group-header:ws-two")
            .fetchSemanticsNode().boundsInRoot.top

        // 在前一次动画收敛前反转方向，覆盖折叠和展开两种起点。
        compose.mainClock.autoAdvance = false
        repeat(4) {
            compose.onNodeWithTag("workspace-group-header:ws-one").performClick()
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
        }

        // 收敛后子项完整显示，相邻标题回到原位且不与会话行重叠。
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithTag("workspace-thread:ws-one:t1").assertIsDisplayed()
        val wsOneChildBottom = compose.onNodeWithTag("workspace-thread:ws-one:t1")
            .fetchSemanticsNode().boundsInRoot.bottom
        val wsTwoTopSettled = compose.onNodeWithTag("workspace-group-header:ws-two")
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue("展开收敛后相邻工作区不得与子行重叠", wsTwoTopSettled >= wsOneChildBottom)
        assertEquals(wsTwoTopOriginal, wsTwoTopSettled, 2f)
    }

    @Test
    fun `非当前工作区遵循各自自定义排序且离线支持无障碍重排而不显示远端管理菜单`() {
        val workspaceReorders = mutableListOf<Pair<String, List<String>>>()
        val legacyActiveReorders = mutableListOf<List<String>>()
        val groups = listOf(
            WorkspaceConversationGroup(
                workspaceKey = "ws-one",
                title = "核心仓库",
                isActive = true,
                threads = Loadable.Ready(
                    listOf(
                        ConversationSummary(ConversationId("a1"), "核心会话一", 3000L, false),
                        ConversationSummary(ConversationId("a2"), "核心会话二", 2000L, false),
                    ),
                ),
            ),
            WorkspaceConversationGroup(
                workspaceKey = "ws-two",
                title = "文档仓库",
                isActive = false,
                organization = ConversationOrganization(
                    sortMode = ConversationSortMode.CUSTOM,
                    customOrder = listOf("b2", "b1"),
                ),
                threads = Loadable.Ready(
                    listOf(
                        ConversationSummary(ConversationId("b1"), "文档会话一", 5000L, false),
                        ConversationSummary(ConversationId("b2"), "文档会话二", 1000L, false),
                    ),
                ),
            ),
        )

        compose.setContent {
            MaterialTheme {
                WorkspaceConversationBrowser(
                    workspaceMenu = WorkspaceMenuState(
                        agentTitle = "主力电脑 · DSH",
                        groups = groups,
                        onReorderWorkspaceThreads = { wsKey, ids -> workspaceReorders += wsKey to ids },
                    ),
                    activeThreadId = "a1",
                    onOpenThread = {},
                    onCreateThread = {},
                    onRefresh = {},
                    managementSupported = true,
                    online = false,
                    actions = ConversationBrowserActions(reorder = { legacyActiveReorders += it }),
                )
            }
        }
        compose.waitForIdle()

        // 非当前工作区按各自 organization.customOrder 渲染：b2 在 b1 之上
        val b2Bounds = compose.onNodeWithTag("workspace-thread:ws-two:b2").fetchSemanticsNode().boundsInRoot
        val b1Bounds = compose.onNodeWithTag("workspace-thread:ws-two:b1").fetchSemanticsNode().boundsInRoot
        assertTrue("非当前工作区应按自定义顺序将 b2 排在 b1 上方", b2Bounds.top < b1Bounds.top)

        // 离线且非当前工作区：不展示远端管理三点菜单，但仍开放无障碍排序
        compose.onNodeWithContentDescription("管理会话 核心会话一").assertDoesNotExist()
        compose.onNodeWithContentDescription("管理会话 文档会话一").assertDoesNotExist()

        val moveUp = compose.onNodeWithTag("workspace-thread:ws-two:b1")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "上移会话" }
        compose.runOnIdle {
            assertTrue(moveUp.action())
            assertEquals(listOf("ws-two" to listOf("b1", "b2")), workspaceReorders)
            assertTrue(legacyActiveReorders.isEmpty())
        }
    }

    @Test
    fun `多工作区同时展开时非当前工作区支持长按拖拽排序且跨边界拖动严格隔离不串组`() {
        val workspaceReorders = mutableListOf<Pair<String, List<String>>>()
        val legacyActiveReorders = mutableListOf<List<String>>()
        val groups = listOf(
            WorkspaceConversationGroup(
                workspaceKey = "ws-one",
                title = "核心仓库",
                isActive = true,
                threads = Loadable.Ready(
                    listOf(
                        ConversationSummary(ConversationId("a1"), "核心会话一", 3000L, false),
                        ConversationSummary(ConversationId("a2"), "核心会话二", 2000L, false),
                    ),
                ),
            ),
            WorkspaceConversationGroup(
                workspaceKey = "ws-two",
                title = "文档仓库",
                isActive = false,
                threads = Loadable.Ready(
                    listOf(
                        ConversationSummary(ConversationId("b1"), "文档会话一", 3000L, false),
                        ConversationSummary(ConversationId("b2"), "文档会话二", 2000L, false),
                    ),
                ),
            ),
        )

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true, durationScale = 1f)) {
                MaterialTheme {
                    WorkspaceConversationBrowser(
                        workspaceMenu = WorkspaceMenuState(
                            agentTitle = "主力电脑 · DSH",
                            groups = groups,
                            onReorderWorkspaceThreads = { wsKey, ids -> workspaceReorders += wsKey to ids },
                        ),
                        activeThreadId = "a1",
                        onOpenThread = {},
                        onCreateThread = {},
                        onRefresh = {},
                        managementSupported = true,
                        online = true,
                        actions = ConversationBrowserActions(reorder = { legacyActiveReorders += it }),
                    )
                }
            }
        }
        compose.waitForIdle()

        // 1) 在非当前工作区 ws-two 内真实长按拖动 b1 越过 b2，正确回调 ws-two
        val b1Bounds = compose.onNodeWithTag("workspace-thread:ws-two:b1").fetchSemanticsNode().boundsInRoot
        val b2Bounds = compose.onNodeWithTag("workspace-thread:ws-two:b2").fetchSemanticsNode().boundsInRoot
        val wsTwoDragDelta = b2Bounds.center.y - b1Bounds.center.y
        compose.onNodeWithTag("workspace-thread:ws-two:b1").performTouchInput {
            down(center)
            advanceEventTime(600)
            moveTo(center + Offset(0f, wsTwoDragDelta))
            up()
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(listOf("ws-two" to listOf("b2", "b1")), workspaceReorders)
            assertTrue("提供 onReorderWorkspaceThreads 时不应触发旧兜底回调", legacyActiveReorders.isEmpty())
        }

        // 2) 在 ws-one 长按拖动 a1 远超下边界进入 ws-two 区域：浮层被 clamp 在 ws-one 内且绝不串入 ws-two
        workspaceReorders.clear()
        val a1Bounds = compose.onNodeWithTag("workspace-thread:ws-one:a1").fetchSemanticsNode().boundsInRoot
        val wsTwoHeaderBounds = compose.onNodeWithTag("workspace-group-header:ws-two").fetchSemanticsNode().boundsInRoot
        val overshootDelta = (b2Bounds.center.y - a1Bounds.center.y) + 80f

        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("workspace-thread:ws-one:a1").performTouchInput {
            down(pointerId = 0, position = center)
            advanceEventTime(600)
            moveTo(pointerId = 0, position = center + Offset(0f, overshootDelta))
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        val a1MidDragBounds = compose.onNodeWithTag("workspace-thread:ws-one:a1").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "拖拽浮层不得越界覆盖相邻工作区标题: a1Bottom=${a1MidDragBounds.bottom}, wsTwoHeaderTop=${wsTwoHeaderBounds.top}",
            a1MidDragBounds.bottom <= wsTwoHeaderBounds.top + 4f,
        )

        compose.onNodeWithTag("workspace-conversation-browser").performTouchInput {
            up(pointerId = 0)
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(
                "跨界拖动后仅允许在原工作区 ws-one 内重排，绝不修改 ws-two",
                listOf("ws-one" to listOf("a2", "a1")),
                workspaceReorders,
            )
            assertTrue("当前工作区优先走 onReorderWorkspaceThreads", legacyActiveReorders.isEmpty())
        }
    }

    @Test
    fun `拖拽非当前工作区期间折叠其他工作区不中断拖拽而折叠自身工作区会取消拖拽`() {
        val workspaceReorders = mutableListOf<Pair<String, List<String>>>()
        val groups = listOf(
            WorkspaceConversationGroup(
                workspaceKey = "ws-one",
                title = "核心仓库",
                isActive = true,
                threads = Loadable.Ready(
                    listOf(
                        ConversationSummary(ConversationId("a1"), "核心会话一", 3000L, false),
                    ),
                ),
            ),
            WorkspaceConversationGroup(
                workspaceKey = "ws-two",
                title = "文档仓库",
                isActive = false,
                threads = Loadable.Ready(
                    listOf(
                        ConversationSummary(ConversationId("b1"), "文档会话一", 3000L, false),
                        ConversationSummary(ConversationId("b2"), "文档会话二", 2000L, false),
                    ),
                ),
            ),
        )

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true, durationScale = 1f)) {
                MaterialTheme {
                    WorkspaceConversationBrowser(
                        workspaceMenu = WorkspaceMenuState(
                            agentTitle = "主力电脑 · DSH",
                            groups = groups,
                            onReorderWorkspaceThreads = { wsKey, ids -> workspaceReorders += wsKey to ids },
                        ),
                        activeThreadId = "a1",
                        onOpenThread = {},
                        onCreateThread = {},
                        onRefresh = {},
                        managementSupported = true,
                        online = true,
                    )
                }
            }
        }
        compose.waitForIdle()

        // 开始拖拽 ws-two:b1 越过 b2，手势未抬起前折叠无关工作区 ws-one
        val b1Bounds = compose.onNodeWithTag("workspace-thread:ws-two:b1").fetchSemanticsNode().boundsInRoot
        val b2Bounds = compose.onNodeWithTag("workspace-thread:ws-two:b2").fetchSemanticsNode().boundsInRoot
        val dragDelta = b2Bounds.center.y - b1Bounds.center.y

        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("workspace-thread:ws-two:b1").performTouchInput {
            down(pointerId = 0, position = center)
            advanceEventTime(600)
            moveTo(pointerId = 0, position = center + Offset(0f, dragDelta))
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        // 折叠其他工作区 ws-one，不应误伤正在进行的 ws-two 拖拽
        compose.onNodeWithTag("workspace-group-header:ws-one")
            .performSemanticsAction(SemanticsActions.OnClick)
        repeat(2) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        compose.onNodeWithTag("workspace-conversation-browser").performTouchInput {
            up(pointerId = 0)
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(listOf("ws-two" to listOf("b2", "b1")), workspaceReorders)
        }

        // 再次拖拽 ws-two:b1 时折叠自身工作区 ws-two，必须立即取消且不提交排序
        workspaceReorders.clear()
        val b1BoundsAgain = compose.onNodeWithTag("workspace-thread:ws-two:b1").fetchSemanticsNode().boundsInRoot
        val b2BoundsAgain = compose.onNodeWithTag("workspace-thread:ws-two:b2").fetchSemanticsNode().boundsInRoot
        val dragDeltaAgain = b2BoundsAgain.center.y - b1BoundsAgain.center.y

        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("workspace-thread:ws-two:b1").performTouchInput {
            down(pointerId = 0, position = center)
            advanceEventTime(600)
            moveTo(pointerId = 0, position = center + Offset(0f, dragDeltaAgain))
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        compose.onNodeWithTag("workspace-group-header:ws-two")
            .performSemanticsAction(SemanticsActions.OnClick)
        repeat(2) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        compose.onNodeWithTag("workspace-conversation-browser").performTouchInput {
            up(pointerId = 0)
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue("折叠正在拖拽的工作区必须取消提交", workspaceReorders.isEmpty())
        }
    }

    private class StubConversationRepository : ConversationRepository {
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
            ConversationPage(emptyList(), null)

        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            Conversation(ConversationId("new"), "", 0)

        override suspend fun timeline(conversationId: String, page: PageRequest) =
            TimelinePage(emptyList(), null)

        override suspend fun submitMessage(message: OutgoingMessage) =
            MessageAcceptance("msg", message.clientMessageId.value)

        override suspend fun submitBatch(batch: MessageBatch) =
            BatchAcceptance(batch.batchId)

        override suspend fun pendingDeliveries(conversationId: String) = emptyList<PendingDelivery>()
        override suspend fun retryPendingDeliveries(conversationId: String) = Unit
        override suspend fun retryAllPendingDeliveries() = Unit
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
