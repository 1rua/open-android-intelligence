package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class WorkspaceGroupMotionTest : WorkspaceConversationBrowserFixture() {
    @Test
    fun `工作区折叠与展开时相邻标题平滑移动且收敛后不留空隙`() {
        showAnimatedGroups()

        val wsOneHeaderBoundsBefore = compose.onNodeWithTag("workspace-group-header:ws-one")
            .fetchSemanticsNode().boundsInRoot
        val wsTwoHeaderTopExpanded = compose.onNodeWithTag("workspace-group-header:ws-two")
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(wsTwoHeaderTopExpanded > wsOneHeaderBoundsBefore.bottom + 20f)

        // 手动推进帧验证折叠不是瞬切，而是经历中间过渡态再收敛卸载
        val wsTwoHeaderTopMidCollapse = toggleAndMeasureMidpoint()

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
        val wsTwoHeaderTopMidExpand = toggleAndMeasureMidpoint()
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

    private fun showAnimatedGroups() {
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
    }

    private fun toggleAndMeasureMidpoint(): Float {
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("workspace-group-header:ws-one").performClick()
        compose.waitForIdle()
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        return compose.onNodeWithTag("workspace-group-header:ws-two")
            .fetchSemanticsNode().boundsInRoot.top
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
        val groups = sortableGroups()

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

    private fun sortableGroups(): List<WorkspaceConversationGroup> {
        return listOf(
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
    }

    @Test
    fun `折叠立即撤去子行交互并取消在途拖拽且展开后可重排`() {
        val opened = mutableListOf<String>()
        val reordered = mutableListOf<List<String>>()
        val groups = sortableGroups()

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

        beginDrag()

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

        assertReorderingAfterExpand(reordered, opened)
    }

    private fun beginDrag() {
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
    }

    private fun assertReorderingAfterExpand(reordered: List<List<String>>, opened: List<String>) {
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
}
