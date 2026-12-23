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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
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
class WorkbenchOlderHistoryUiTest : WorkbenchHistoryUiFixture() {
    @Test fun `重开对话先保留已显示前缀再逐渐展示后台新增的同条回复`() {
        val known = "先看到的回答"
        val extra = "补".repeat(500)
        fun current(text: String, revision: Long) = TimelinePage(
            listOf(row("recent-user", 4, "提问"), row("recent-answer", 5, text).copy(contentRevision = revision)), null,
        )
        repo.recent = current(known, 1)
        showWorkbench()
        compose.onNodeWithText(known).assertIsDisplayed()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        repo.recent = current(known + extra, 2)
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { controller.openThread(thread.value) }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        compose.onNodeWithText(known, substring = true).assertExists()
        compose.onNodeWithText("补", substring = true).assertExists()
        compose.onNodeWithText(known + extra).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(4_500)
        compose.waitForIdle()
        compose.onNodeWithText(known + extra).assertExists()
    }

    @Test fun `同轮补文尚未读完又有新轮时先续读再带入新轮`() {
        val first = "首".repeat(100)
        val full = first + "补".repeat(400)
        val rows = listOf(row("a-user", 1, "旧问题"), row("a-answer", 2, first).copy(contentRevision = 1))
        repo.recent = TimelinePage(rows, null)
        showWorkbench(height = 860.dp)
        compose.onNodeWithText(first).assertIsDisplayed()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        repo.recent = TimelinePage(listOf(rows.first(), row("a-answer", 2, full).copy(contentRevision = 2),
            row("b-user", 3, "后来问的"), row("b-answer", 4, "尾".repeat(500))), null,
            recentTurnStartId = "b-user", earlierTurnStartIds = listOf("a-user"))
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { controller.openThread(thread.value) }
        compose.mainClock.advanceTimeBy(320)
        compose.onNodeWithText(first + "补", substring = true).assertExists()
        compose.onNodeWithText(full).assertDoesNotExist()
        compose.onNodeWithText("后来问的").assertDoesNotExist()
        compose.mainClock.advanceTimeBy(3_300)
        compose.waitUntil(3000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("尾", substring = true).isDisplayed()
        }
        compose.onNodeWithText("后来问的").assertExists()
        compose.onNodeWithText("尾", substring = true).assertExists()
        compose.onNodeWithText("尾".repeat(500)).assertDoesNotExist()
    }

    @Test fun `上滑导致尾行离开屏幕时不再把后台排版算作已经阅读`() {
        val first = "旧".repeat(280)
        val full = first + "补".repeat(650)
        fun answer(text: String, revision: Long) = TimelinePage(
            listOf(row("p-user", 1, "问题"), row("reply", 2, text).copy(contentRevision = revision)), null)
        repo.recent = answer(first, 1)
        showWorkbench()
        compose.onNodeWithText(first).assertExists()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        repo.recent = answer(full, 2)
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { controller.openThread(thread.value) }
        compose.mainClock.advanceTimeBy(500)
        timeline().performTouchInput {
            swipe(Offset(center.x, height * 0.20f), Offset(center.x, height * 0.85f), 300)
        }
        compose.mainClock.advanceTimeBy(5_000)
        compose.waitForIdle()
        val seen = kotlinx.coroutines.runBlocking { controller.loadReadingProgress(thread.value) }
        val length = requireNotNull(seen).marks.single().offset
        org.junit.Assert.assertTrue("滚到上方后不能把整条当作已读，实际为 $length", length in first.length until full.length)
    }

    @Test fun `重开后再次展开思考从已读前缀开始赶上`() {
        val first = "思考开头"
        val full = first + "新".repeat(500)
        fun withThought(text: String, revision: Long) = TimelinePage(listOf(
            row("a-user", 1, "问题"),
            row("a-thought", 2, "<think>$text</think>").copy(contentRevision = revision, generationId = "g"),
            row("a-answer", 3, "完成").copy(generationId = "g")), null)
        repo.recent = withThought(first, 1)
        showWorkbench(height = 860.dp)
        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("已思考", substring = true).performClick()
        compose.onNodeWithText(first).assertIsDisplayed()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        repo.recent = withThought(full, 2)
        compose.runOnIdle { controller.openThread(thread.value) }
        compose.waitForIdle()
        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("已思考", substring = true).performClick()
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithText(full).assertDoesNotExist()
        compose.waitUntil(3000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText(first + "新", substring = true).isDisplayed()
        }
        compose.onNodeWithText(full).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(4_500)
        compose.waitUntil(3000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText(full).isDisplayed()
        }
    }

    @Test fun `只看到提问后离开重开时首个答案也逐渐出现`() {
        val question = row("ask-user", 1, "刚刚发的问题")
        repo.recent = TimelinePage(listOf(question), null)
        showWorkbench()
        compose.onNodeWithText("刚刚发的问题").assertIsDisplayed()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        val full = "答".repeat(200)
        repo.recent = TimelinePage(listOf(question, row("answer", 2, full)), null)
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { controller.openThread(thread.value) }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        compose.onNodeWithText("答", substring = true).assertExists()
        compose.onNodeWithText(full).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(2000)
        compose.onNodeWithText(full).assertExists()
    }

    @Test fun `重开时带入多轮新增问答再推进最新回复且不展开更早历史`() {
        val seen = listOf(row("seen-user", 1, "上次的问题"), row("seen-answer", 2, "上次的回答"))
        repo.recent = TimelinePage(seen, null)
        showWorkbench(height = 860.dp)
        compose.onNodeWithText("上次的回答").assertIsDisplayed()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        val waiting = seen + listOf(row("a-user", 3, "新增问题一"), row("a-answer", 4, "新增回答一"),
            row("b-user", 5, "新增问题二"), row("b-answer", 6, "尾".repeat(150)))
        repo.recent = TimelinePage(waiting, null, recentTurnStartId = "b-user", earlierTurnStartIds = listOf("seen-user", "a-user"))
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { controller.openThread(thread.value) }
        compose.mainClock.advanceTimeBy(180)
        compose.onNodeWithText("新增回答一").assertExists()
        compose.onNodeWithText("尾", substring = true).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(420)
        compose.onNodeWithText("尾", substring = true).assertExists()
        compose.onNodeWithText("尾".repeat(150)).assertDoesNotExist()
    }

    @Test fun `新增轮次中已经结束的工具不能让所有回答整批跳出`() {
        val known = listOf(row("old-user", 1, "问题"), row("old-answer", 2, "旧回复"))
        repo.recent = TimelinePage(known, null)
        showWorkbench(height = 860.dp)
        compose.onNodeWithText("旧回复").assertIsDisplayed()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        val tool = NativeExecutionStep("step", "event", "calendar", "{}", "已查询", NativeExecutionStatus.COMPLETED)
        repo.recent = TimelinePage(known + listOf(row("a-user", 3, "先提问"), row("a-answer", 4, "第一轮"),
            row("b-user", 5, "再提问"), row("b-answer", 6, "第二轮").copy(executionSteps = listOf(tool), generationId = "g")), null)
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { controller.openThread(thread.value) }
        compose.mainClock.advanceTimeBy(160)
        compose.onNodeWithText("第一轮").assertExists()
        compose.onNodeWithText("再提问").assertDoesNotExist()
        compose.mainClock.advanceTimeBy(750)
        compose.onNodeWithText("再提问").assertExists()
    }

    @Test fun `上次标记离开最近页且无归档序号时仍能带入本页新增的多轮`() {
        repo.recent = TimelinePage(listOf(
            row("old-user", 1, "旧问题"), row("old-answer", 2, "旧答案").copy(orderSequence = 5)), null)
        showWorkbench(height = 860.dp)
        compose.onNodeWithText("旧答案").assertIsDisplayed()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        repo.recent = TimelinePage(listOf(row("p-user", 3, "新增提问").copy(orderSequence = 6),
            row("p-answer", 4, "新一轮".repeat(95)).copy(orderSequence = 7),
            row("q-user", 5, "再一轮").copy(orderSequence = 8),
            row("q-answer", 6, "尾".repeat(500)).copy(orderSequence = 9)), "older",
            recentTurnStartId = "q-user", earlierTurnStartIds = listOf("p-user"))
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { controller.openThread(thread.value) }
        compose.mainClock.advanceTimeBy(160)
        compose.onNodeWithText("新一轮", substring = true).assertExists()
        compose.onNodeWithText("再一轮").assertDoesNotExist()
        compose.mainClock.advanceTimeBy(900)
        compose.onNodeWithText("尾", substring = true).assertExists()
    }

    @Test fun `新一轮正在生成时不挡实时回复也不把旧回答剩余内容一次显示`() {
        val first = "已看"
        val full = first + "还".repeat(160)
        val question = row("q-user", 1, "第一问")
        repo.recent = TimelinePage(listOf(question, row("a", 2, first).copy(contentRevision = 1)), null)
        showWorkbench(height = 860.dp)
        compose.onNodeWithText(first).assertIsDisplayed()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        repo.recent = TimelinePage(listOf(question, row("a", 2, full).copy(contentRevision = 2),
            row("b-user", 3, "又有新问题"), row("b-answer", 4, "实时进展").copy(state = "STREAMING", generationId = "g")), null)
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { controller.openThread(thread.value) }
        compose.mainClock.advanceTimeBy(280)
        compose.onNodeWithText("又有新问题").assertExists()
        compose.onNodeWithText("实时进展").assertExists()
        compose.onNodeWithText("已看还", substring = true).assertExists()
        compose.onNodeWithText(full).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(1800)
        compose.onNodeWithText(full).assertExists()
    }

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

    private fun message(id: String) = compose.onNodeWithTag("message-bubble:$id")
    private fun indicator() = compose.onNodeWithTag("older-history-indicator", useUnmergedTree = true)
    private fun spinner() = compose.onNode(
        hasAnyAncestor(hasTestTag("older-history-indicator")) and
            SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate),
        useUnmergedTree = true,
    )

    private fun scrollToTop() {
        // 进度和本地页就绪前只有顶部状态行，不能把它误当作已滚到第一条消息。
        if (repo.cursors.isEmpty()) {
            compose.waitUntil(3_000) { message("recent-answer").isDisplayed() || message("recent-user").isDisplayed() }
        }
        timeline().performScrollToIndex(0)
    }

    private fun pullWithoutReleasing() = timeline().performTouchInput {
        down(Offset(center.x, height * 0.15f))
        repeat(8) { moveBy(Offset(0f, height * 0.08f), delayMillis = 25) }
    }

    private fun releasePull() = timeline().performTouchInput { up() }
}

abstract class WorkbenchHistoryUiFixture {
    protected val thread = ConversationId("thread")
    protected val catalog = object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) =
            AgentCommandCatalog(CatalogVersion("v1"), emptyList())
    }

    @get:Rule val compose = createComposeRule()
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val repo = HistoryHost(recentPage(short = false, candidates = false))
    protected val controller = WorkbenchController(scope, repo, catalog,
        { ConversationScope("profile", "host", "account", "device") }, restoreLastThread = false)

    @After fun close() { controller.close(); scope.cancel() }

    protected fun showWorkbench(
        height: Dp = 640.dp, workbench: WorkbenchController = controller, settingsOpen: () -> Boolean = { false },
    ) {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, height)) {
                    WorkbenchScreen(workbench, "Gateway", {}, {}, {}, {}, {}, onLogout = {}, settingsOpen = settingsOpen())
                }
            }
        }
        compose.runOnIdle { workbench.openThread(thread.value) }
    }

    protected fun timeline() = compose.onNodeWithTag("chat-timeline")
    internal class HistoryHost(var recent: TimelinePage, private val host: Host = Host()) : ConversationRepository by host {
        val events get() = host.events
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

    protected fun recentPage(short: Boolean, candidates: Boolean): TimelinePage {
        val answer = if (short) "最近回答" else "最近回答\n\n" + "长回复正文\n\n".repeat(40)
        val earlier = if (candidates) listOf(row("candidate-user", 2, "上一轮提问"), row("candidate-answer", 3, "上一轮回答"))
            else emptyList()
        return TimelinePage(earlier + row("recent-user", 4, "最近提问") + row("recent-answer", 5, answer), "older",
            hasCompleteHistory = false, hasRecentHistory = true, recentTurnStartId = "recent-user",
            earlierTurnStartIds = if (candidates) listOf("candidate-user") else emptyList())
    }

    protected fun olderPage() = TimelinePage(listOf(row("older-user", 1, "从更早的历史开始")), null)

    protected fun row(id: String, time: Long, text: String) = TimelineMessage(id, if (id.endsWith("user")) "user" else "assistant",
        listOf(MessagePart.Text(text)), time, conversationId = thread)
}
