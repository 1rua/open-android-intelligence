package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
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
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
class WorkspaceConversationBrowserTest : WorkspaceConversationBrowserFixture() {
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

    private fun showBrowser(menu: WorkspaceMenuState, online: Boolean = true, onRefresh: () -> Unit) {
        compose.setContent {
            MaterialTheme { WorkspaceConversationBrowser(menu, null, {}, {}, onRefresh, online = online) }
        }
    }

    @Test
    fun 离线时当前工作区行内重试走连接恢复而其他分组只刷新目录() {
        val actions = mutableListOf<String>()
        val menu = WorkspaceMenuState(
            groups = sampleGroups().map { it.copy(threads = Loadable.Failed("AGENT_OFFLINE")) },
            onRefreshCatalog = { actions += "catalog" },
            onRefreshActiveConversations = { actions += "recover" },
        )
        showBrowser(menu, online = false) { actions += "list" }
        val retry = InstrumentationRegistry.getInstrumentation().targetContext.getString(UiR.string.common_action_retry)
        val buttons = compose.onAllNodesWithText(retry)
        buttons.assertCountEquals(2)
        buttons[0].performClick()
        buttons[1].performClick()
        assertEquals(listOf("recover", "catalog"), actions)
    }

    @Test
    fun `刷新会话按钮存在统一回调时只请求一次刷新`() {
        var refreshCount = 0
        var catalogRefreshCount = 0
        var currentListRefreshCount = 0
        val menu = WorkspaceMenuState(
            agentTitle = "主力电脑 · DSH",
            groups = sampleGroups(),
            onRefreshCatalog = { catalogRefreshCount++ },
            onRefreshActiveConversations = { refreshCount++ },
        )

        showBrowser(menu) { currentListRefreshCount++ }

        compose.onNodeWithContentDescription("刷新会话").performClick()

        assertEquals(1, refreshCount)
        assertEquals(0, catalogRefreshCount)
        assertEquals(0, currentListRefreshCount)
    }

    @Test
    fun `刷新会话按钮缺少统一回调时保持目录与列表刷新语义`() {
        var catalogRefreshCount = 0
        var currentListRefreshCount = 0
        val menu = WorkspaceMenuState(
            agentTitle = "主力电脑 · DSH",
            groups = sampleGroups(),
            onRefreshCatalog = { catalogRefreshCount++ },
        )

        showBrowser(menu) { currentListRefreshCount++ }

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
        val emptySwitchHint = resources.getString(UiR.string.conv_workspace_empty_switch_hint)

        compose.onNodeWithContentDescription(activeSwitchLabel).assertDoesNotExist()
        compose.onNodeWithContentDescription(emptySwitchLabel).assertDoesNotExist()
        compose.onNodeWithText(emptyNotice).assertIsDisplayed()
        compose.onNodeWithText(emptySwitchHint).assertIsDisplayed()
        compose.onNodeWithTag("workspace-group-create:ws-empty").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithTag("workspace-empty-select:ws-one").assertDoesNotExist()
        compose.onNodeWithTag("workspace-empty-select:ws-empty").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("切换:ws-empty", "关闭抽屉"), events) }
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

        confirmSortAndDeletion(sortedModes, deletedIds)

        // 后端不再支持删除时隐藏该操作，仍允许归档和重命名
        deleteSupported = false
        compose.waitForIdle()
        compose.onNodeWithContentDescription("管理会话 工作区一对话").performClick()
        compose.onNodeWithText("删除对话").assertDoesNotExist()
        compose.onNodeWithText("归档对话").assertIsEnabled()
        compose.onNodeWithText("重命名对话").assertIsEnabled()
        compose.onNodeWithContentDescription("管理文件夹").assertDoesNotExist()
        compose.onNodeWithText("新建文件夹").assertDoesNotExist()
        compose.onNodeWithText("移动到文件夹").assertDoesNotExist()
    }

    private fun confirmSortAndDeletion(sortedModes: List<ConversationSortMode>, deletedIds: List<String>) {
        // 排序切换生效
        compose.onNodeWithTag("workspace-browser-sort-button").performClick()
        compose.onNodeWithText("自定义顺序").performClick()
        compose.runOnIdle {
            assertEquals(listOf(ConversationSortMode.CUSTOM), sortedModes)
        }

        // 支持删除时打开更多菜单并确认删除
        compose.onNodeWithContentDescription("管理会话 工作区一对话").performClick()
        compose.onNodeWithText("删除对话").performClick()
        compose.onNodeWithText("确定删除“工作区一对话”？对话记录将从远端删除。").assertIsDisplayed()
        compose.onNodeWithText("删除").performClick()
        compose.runOnIdle {
            assertEquals(listOf("t1"), deletedIds)
        }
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

abstract class WorkspaceConversationBrowserFixture {
    @get:Rule val compose = createComposeRule()

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun close() {
        scope.cancel()
    }

    internal fun sampleGroups(): List<WorkspaceConversationGroup> = listOf(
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
}
