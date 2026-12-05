package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationSortMode
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 验证多工作区同时展开时的独立排序、长按跨界隔离与折叠取消契约。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class WorkspaceBrowserMultiDragTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `非当前工作区遵循各自自定义排序且离线支持无障碍重排而不显示远端管理菜单`() {
        val workspaceReorders = mutableListOf<Pair<String, List<String>>>()
        val legacyReorders = mutableListOf<List<String>>()
        renderMultiGroups(
            groups = twoWorkspaceGroups(
                wsTwoOrganization = ConversationOrganization(sortMode = ConversationSortMode.CUSTOM, customOrder = listOf("b2", "b1")),
                wsTwoThreads = listOf(
                    ConversationSummary(ConversationId("b1"), "文档会话一", 5000L, false),
                    ConversationSummary(ConversationId("b2"), "文档会话二", 1000L, false),
                ),
            ),
            online = false,
            onWorkspaceReorder = { key, ids -> workspaceReorders += key to ids },
            onLegacyReorder = { legacyReorders += it },
        )

        val b2Top = compose.onNodeWithTag("workspace-thread:ws-two:b2").fetchSemanticsNode().boundsInRoot.top
        val b1Top = compose.onNodeWithTag("workspace-thread:ws-two:b1").fetchSemanticsNode().boundsInRoot.top
        assertTrue("非当前工作区应按自定义顺序将 b2 排在 b1 上方", b2Top < b1Top)
        compose.onNodeWithContentDescription("管理会话 核心会话一").assertDoesNotExist()
        compose.onNodeWithContentDescription("管理会话 文档会话一").assertDoesNotExist()

        val moveUp = compose.onNodeWithTag("workspace-thread:ws-two:b1")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "上移会话" }
        compose.runOnIdle {
            assertTrue(moveUp.action())
            assertEquals(listOf("ws-two" to listOf("b1", "b2")), workspaceReorders)
            assertTrue(legacyReorders.isEmpty())
        }
    }

    @Test
    fun `多工作区同时展开时非当前工作区支持长按拖拽排序且跨边界拖动严格隔离不串组`() {
        val workspaceReorders = mutableListOf<Pair<String, List<String>>>()
        val legacyReorders = mutableListOf<List<String>>()
        renderMultiGroups(
            groups = twoWorkspaceGroups(),
            online = true,
            onWorkspaceReorder = { key, ids -> workspaceReorders += key to ids },
            onLegacyReorder = { legacyReorders += it },
        )

        val b1Bounds = compose.onNodeWithTag("workspace-thread:ws-two:b1").fetchSemanticsNode().boundsInRoot
        val b2Bounds = compose.onNodeWithTag("workspace-thread:ws-two:b2").fetchSemanticsNode().boundsInRoot
        longPressDragAndRelease("workspace-thread:ws-two:b1", b2Bounds.center.y - b1Bounds.center.y)
        compose.runOnIdle {
            assertEquals(listOf("ws-two" to listOf("b2", "b1")), workspaceReorders)
            assertTrue(legacyReorders.isEmpty())
        }

        workspaceReorders.clear()
        val a1Bounds = compose.onNodeWithTag("workspace-thread:ws-one:a1").fetchSemanticsNode().boundsInRoot
        val wsTwoHeaderTop = compose.onNodeWithTag("workspace-group-header:ws-two").fetchSemanticsNode().boundsInRoot.top
        beginLongPressDrag("workspace-thread:ws-one:a1", (b2Bounds.center.y - a1Bounds.center.y) + 80f)
        val a1Bottom = compose.onNodeWithTag("workspace-thread:ws-one:a1").fetchSemanticsNode().boundsInRoot.bottom
        assertTrue("拖拽浮层不得越界覆盖相邻工作区标题", a1Bottom <= wsTwoHeaderTop + 4f)
        finishDragAndResumeClock()
        compose.runOnIdle {
            assertEquals(listOf("ws-one" to listOf("a2", "a1")), workspaceReorders)
            assertTrue(legacyReorders.isEmpty())
        }
    }

    @Test
    fun `拖拽非当前工作区期间折叠其他工作区不中断拖拽而折叠自身工作区会取消拖拽`() {
        val workspaceReorders = mutableListOf<Pair<String, List<String>>>()
        renderMultiGroups(
            groups = twoWorkspaceGroups(
                wsOneThreads = listOf(ConversationSummary(ConversationId("a1"), "核心会话一", 3000L, false)),
            ),
            online = true,
            onWorkspaceReorder = { key, ids -> workspaceReorders += key to ids },
        )

        // 拖拽 ws-two:b1 期间折叠无关工作区 ws-one，不应中断本次提交。
        dragWhileTogglingHeader("workspace-thread:ws-two:b1", "workspace-thread:ws-two:b2", "workspace-group-header:ws-one")
        compose.runOnIdle { assertEquals(listOf("ws-two" to listOf("b2", "b1")), workspaceReorders) }

        // 拖拽 ws-two:b1 期间折叠自身工作区 ws-two，必须取消且不提交排序。
        workspaceReorders.clear()
        dragWhileTogglingHeader("workspace-thread:ws-two:b1", "workspace-thread:ws-two:b2", "workspace-group-header:ws-two")
        compose.runOnIdle { assertTrue("折叠正在拖拽的工作区必须取消提交", workspaceReorders.isEmpty()) }
    }

    private fun twoWorkspaceGroups(
        wsOneThreads: List<ConversationSummary> = listOf(
            ConversationSummary(ConversationId("a1"), "核心会话一", 3000L, false),
            ConversationSummary(ConversationId("a2"), "核心会话二", 2000L, false),
        ),
        wsTwoThreads: List<ConversationSummary> = listOf(
            ConversationSummary(ConversationId("b1"), "文档会话一", 3000L, false),
            ConversationSummary(ConversationId("b2"), "文档会话二", 2000L, false),
        ),
        wsTwoOrganization: ConversationOrganization = ConversationOrganization(),
    ): List<WorkspaceConversationGroup> = listOf(
        WorkspaceConversationGroup("ws-one", "核心仓库", isActive = true, threads = Loadable.Ready(wsOneThreads)),
        WorkspaceConversationGroup(
            workspaceKey = "ws-two",
            title = "文档仓库",
            isActive = false,
            organization = wsTwoOrganization,
            threads = Loadable.Ready(wsTwoThreads),
        ),
    )

    private fun renderMultiGroups(
        groups: List<WorkspaceConversationGroup>,
        online: Boolean,
        onWorkspaceReorder: (String, List<String>) -> Unit,
        onLegacyReorder: (List<String>) -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true, durationScale = 1f)) {
                MaterialTheme {
                    WorkspaceConversationBrowser(
                        workspaceMenu = WorkspaceMenuState(
                            agentTitle = "主力电脑 · DSH",
                            groups = groups,
                            onReorderWorkspaceThreads = onWorkspaceReorder,
                        ),
                        activeThreadId = "a1",
                        onOpenThread = {},
                        onCreateThread = {},
                        onRefresh = {},
                        managementSupported = true,
                        online = online,
                        actions = ConversationBrowserActions(reorder = onLegacyReorder),
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private fun longPressDragAndRelease(tag: String, deltaY: Float) {
        compose.onNodeWithTag(tag).performTouchInput {
            down(center)
            advanceEventTime(600)
            moveTo(center + Offset(0f, deltaY))
            up()
        }
        compose.waitForIdle()
    }

    private fun beginLongPressDrag(tag: String, deltaY: Float) {
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag(tag).performTouchInput {
            down(pointerId = 0, position = center)
            advanceEventTime(600)
            moveTo(pointerId = 0, position = center + Offset(0f, deltaY))
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    private fun finishDragAndResumeClock() {
        compose.onNodeWithTag("workspace-conversation-browser").performTouchInput { up(pointerId = 0) }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
    }

    private fun dragWhileTogglingHeader(fromTag: String, toTag: String, headerTag: String) {
        val fromBounds = compose.onNodeWithTag(fromTag).fetchSemanticsNode().boundsInRoot
        val toBounds = compose.onNodeWithTag(toTag).fetchSemanticsNode().boundsInRoot
        beginLongPressDrag(fromTag, toBounds.center.y - fromBounds.center.y)
        compose.onNodeWithTag(headerTag).performSemanticsAction(SemanticsActions.OnClick)
        repeat(2) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        finishDragAndResumeClock()
    }
}
