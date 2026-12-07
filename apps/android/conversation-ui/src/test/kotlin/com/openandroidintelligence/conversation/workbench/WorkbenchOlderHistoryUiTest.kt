package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchLocalFirstTest.Host
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkbenchOlderHistoryUiTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val repo = HistoryHost()
    private val controller = WorkbenchController(scope, repo, catalog,
        { ConversationScope("profile", "host", "account", "device") }, restoreLastThread = false)

    @After fun close() { controller.close(); scope.cancel() }

    @Test fun `到顶超过阈值松手才读取且前插保持同一条消息的位置`() {
        showWorkbench()
        scrollToTop()
        val anchor = message("recent-user").assertIsDisplayed()
        val before = anchor.getUnclippedBoundsInRoot().top
        pullWithoutReleasing()
        indicator().assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<String>(), repo.cursors) }
        releasePull()
        compose.runOnIdle { assertEquals(listOf("older"), repo.cursors) }
        spinner().assertExists()

        compose.runOnIdle { repo.response.complete(olderPage()) }
        indicator().assertDoesNotExist()
        anchor.assertIsDisplayed()
        assertEquals(before.value, anchor.getUnclippedBoundsInRoot().top.value, 0.7f)

        scrollToTop()
        message("older-user").assertIsDisplayed()
        pullWithoutReleasing()
        indicator().assertDoesNotExist()
        releasePull()
        compose.runOnIdle { assertEquals(listOf("older"), repo.cursors) }
    }

    @Test fun `列表中途的下拉和到顶短拉都不触发分页`() {
        showWorkbench()
        timeline().performTouchInput {
            swipe(Offset(center.x, center.y), Offset(center.x, center.y + 20f), durationMillis = 300)
        }
        indicator().assertDoesNotExist()
        scrollToTop()
        timeline().performTouchInput {
            swipe(Offset(center.x, center.y), Offset(center.x, center.y + 90f), durationMillis = 300)
        }
        indicator().assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<String>(), repo.cursors) }
    }

    @Test fun `失败提示留在顶部三秒并可再次下拉`() {
        showWorkbench()
        scrollToTop()
        pullWithoutReleasing()
        releasePull()
        spinner().assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { repo.response.completeExceptionally(IllegalStateException("CURSOR_EXPIRED")) }
            compose.mainClock.advanceTimeBy(96)
            compose.runOnIdle { assertEquals(false, controller.state.value.historyWindow.loadingOlder) }
            spinner().assertDoesNotExist()
            compose.onNodeWithText("加载失败").assertIsDisplayed()
            message("recent-user").assertExists()
            compose.mainClock.advanceTimeBy(2_750)
            compose.onNodeWithTag("older-history-failure").assertExists()
            compose.mainClock.advanceTimeBy(350)
            compose.onNodeWithTag("older-history-failure").assertDoesNotExist()
        } finally { compose.mainClock.autoAdvance = true }

        compose.runOnIdle { repo.response = CompletableDeferred(olderPage()) }
        pullWithoutReleasing()
        releasePull()
        compose.runOnIdle { assertEquals(listOf("older", "older"), repo.cursors) }
        scrollToTop()
        message("older-user").assertIsDisplayed()
    }

    @Test fun `最近轮次较短时以同页上一轮补足首屏`() {
        repo.recent = recentPage(short = true, candidates = true)
        showWorkbench(height = 860.dp)
        compose.waitUntil(timeoutMillis = 2_000) { message("candidate-user").isDisplayed() }
        listOf("candidate-user", "candidate-answer", "recent-user", "recent-answer").forEach { id ->
            message(id).assertIsDisplayed()
        }
        assertNoExtraHistoryRead()
    }

    @Test fun `首屏只容得下上一轮尾部时仍可滚动查看完整上一轮`() {
        repo.recent = recentPage(short = true, candidates = true)
        showWorkbench()
        compose.waitUntil(timeoutMillis = 2_000) { message("candidate-answer").isDisplayed() }
        message("recent-user").assertIsDisplayed()
        message("recent-answer").assertIsDisplayed()
        scrollToTop()
        message("candidate-user").assertIsDisplayed()
        assertNoExtraHistoryRead()
    }

    private fun assertNoExtraHistoryRead() =
        compose.runOnIdle { assertEquals(1 to emptyList<String>(), repo.recentReads to repo.cursors) }

    @Test fun `较长最近轮次不展开同页候选且手动下拉可本地读取`() {
        repo.recent = recentPage(short = false, candidates = true)
        showWorkbench()
        scrollToTop()
        message("recent-user").assertIsDisplayed()
        message("candidate-user").assertDoesNotExist()
        pullWithoutReleasing()
        releasePull()
        scrollToTop()
        message("candidate-user").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<String>(), repo.cursors) }
    }

    private fun showWorkbench(height: Dp = 640.dp) {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, height)) {
                    WorkbenchScreen(controller, "Gateway", {}, {}, {}, {}, {}, onLogout = {})
                }
            }
        }
        compose.runOnIdle { controller.openThread(thread.value) }
    }

    private fun timeline() = compose.onNodeWithTag("chat-timeline")
    private fun message(id: String) = compose.onNodeWithTag("message-bubble:$id")
    private fun indicator() = compose.onNodeWithTag("older-history-indicator", useUnmergedTree = true)
    private fun spinner() = compose.onNode(
        hasAnyAncestor(hasTestTag("older-history-indicator")) and
            SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate),
        useUnmergedTree = true,
    )

    private fun scrollToTop() = timeline().performScrollToIndex(0)

    private fun pullWithoutReleasing() = timeline().performTouchInput {
        down(Offset(center.x, height * 0.15f))
        repeat(8) { moveBy(Offset(0f, height * 0.08f), delayMillis = 25) }
    }

    private fun releasePull() = timeline().performTouchInput { up() }

    private class HistoryHost : ConversationRepository by Host() {
        var recent = recentPage(short = false, candidates = false)
        var recentReads = 0
        var response = CompletableDeferred<TimelinePage>()
        val cursors = mutableListOf<String>()

        override suspend fun readRecentHistory(conversationId: String): TimelinePage {
            recentReads++
            return recent
        }

        override suspend fun readOlderHistory(conversationId: String, cursor: String): TimelinePage {
            cursors += cursor
            return response.await()
        }
    }

    private companion object {
        val thread = ConversationId("thread")
        val catalog = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }

        fun recentPage(short: Boolean, candidates: Boolean): TimelinePage {
            val answer = if (short) "最近回答" else "最近回答\n\n" + "长回复正文\n\n".repeat(40)
            val earlier = if (candidates) listOf(row("candidate-user", 2, "上一轮提问"), row("candidate-answer", 3, "上一轮回答"))
                else emptyList()
            return TimelinePage(earlier + row("recent-user", 4, "最近提问") + row("recent-answer", 5, answer), "older",
                hasCompleteHistory = false, hasRecentHistory = true, recentTurnStartId = "recent-user",
                earlierTurnStartIds = if (candidates) listOf("candidate-user") else emptyList())
        }

        fun olderPage() = TimelinePage(listOf(row("older-user", 1, "从更早的历史开始")), null)

        fun row(id: String, time: Long, text: String) = TimelineMessage(id, if (id.endsWith("user")) "user" else "assistant",
            listOf(MessagePart.Text(text)), time, conversationId = thread)
    }
}
