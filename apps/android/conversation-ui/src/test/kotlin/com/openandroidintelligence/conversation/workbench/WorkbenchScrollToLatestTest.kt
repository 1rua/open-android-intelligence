package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkbenchScrollToLatestTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mounted = mutableStateOf(true)
    private val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 4)

    @After fun close() { scope.cancel() }

    @Test fun `旧页尚未请求时首屏已经直接定位最新回复`() {
        val releaseLastPage = CompletableDeferred<Unit>()
        val controller = openConversation(releaseLastPage)
        compose.onNodeWithText("最新回复开头").assertIsDisplayed()
        compose.onNodeWithTag("message-bubble:history-1").assertDoesNotExist()
        assertTrue(controller.state.value.historyWindow.canLoadOlder)
        assertTrue(!controller.state.value.historyWindow.loadingOlder)
    }

    @Config(qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
    @Test fun `历史加载失败时已受理消息和重试按钮同时可见`() =
        assertSubmissionWithHistoryFailure("暂时无法加载", "重试")

    @Config(qualifiers = "en-rUS-w411dp-h891dp-420dpi")
    @Test fun `英文行内历史失败使用英文提示且保留发送回显`() =
        assertSubmissionWithHistoryFailure("Unable to load", "Retry")

    private fun assertSubmissionWithHistoryFailure(title: String, retry: String) {
        val controller = openConversation(historyFailure = "HISTORY_INCOMPLETE")
        compose.onNodeWithText(retry).assertIsDisplayed()
        compose.runOnIdle {
            controller.editDraft("新发送的正文")
            controller.sendDraft()
        }
        compose.onNodeWithTag("message-bubble:message").assertIsDisplayed()
        compose.onNodeWithText("新发送的正文").assertIsDisplayed()
        // 本次发送进入时间线后，历史失败改为行内提示。
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText(retry).assertIsDisplayed()
    }

    @Test fun 工作台重建后沿用已读长文的尾部位置() {
        val controller = openConversation()
        timeline().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        compose.onNodeWithText("最新回复结尾").assertIsDisplayed()
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()
        assertTrue(controller.cachedReadingProgress("thread")?.marks?.any { it.key == "latest" && it.offset > 0 } == true)
        compose.runOnIdle { mounted.value = true }
        compose.waitForIdle()
        compose.onNodeWithText("最新回复结尾").assertIsDisplayed()
        compose.onNodeWithText("最新回复开头").assertIsNotDisplayed()
    }

    @Test fun 切回已滚到末尾的长回复时不应跳回第一段() = assertReopenLongReply("latest")

    @Test fun 长回复在后台从临时消息变成正式消息后仍保留行内位置() = assertReopenLongReply("remote-stream:attempt")

    @Test fun 另一轮同文不继承已归档长回复的滚动位置() = assertReopenLongReply("remote-stream:attempt", true)

    @Test fun 另一窗口已经阅读正式正文后主窗口仍保留长回复位置() =
        assertReopenLongReply("remote-stream:attempt", readByOther = true)

    private fun assertReopenLongReply(initialKey: String, newTurn: Boolean = false, readByOther: Boolean = false) {
        var key = initialKey
        val controller = openConversation(latestKey = { key }, latestTurn = { if (newTurn && key == "latest") "other" else "turn" })
        compose.onNodeWithText("最新回复开头").assertIsDisplayed()
        timeline().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        compose.onNodeWithText("最新回复结尾").assertIsDisplayed()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        compose.runOnIdle {
            key = "latest"
            if (readByOther) {
                // 另一个窗口已看到同轮正式回复，进度库同时持有临时和正式消息的已读位置。
                val progress = requireNotNull(controller.cachedReadingProgress("thread"))
                val draft = progress.marks.single { it.key == initialKey }
                val archived = draft.copy(key = key, placeholder = false)
                controller.recordReadingProgress("thread", progress.copy(marks = progress.marks + archived), true)
            }
            controller.openThread("thread")
        }
        compose.waitForIdle()
        if (newTurn) {
            compose.onNodeWithText("最新回复开头").assertIsDisplayed()
            compose.onNodeWithText("最新回复结尾").assertIsNotDisplayed()
        } else {
            compose.onNodeWithText("最新回复结尾").assertIsDisplayed()
            compose.onNodeWithText("最新回复开头").assertIsNotDisplayed()
        }
    }

    @Test fun scrollingWithinALongLatestReplyKeepsTheButtonHidden() {
        openConversation()
        timeline().performTouchInput { swipeUp(durationMillis = 500) }

        val viewport = timeline().fetchSemanticsNode().boundsInRoot
        val reply = compose.onNodeWithTag("message-bubble:latest").getUnclippedBoundsInRoot()
        val viewportDp = with(compose.density) { viewport.top.toDp() to viewport.bottom.toDp() }
        assertTrue("The latest reply has scrolled above the viewport", reply.top < viewportDp.first)
        assertTrue("The latest reply still extends below the viewport", reply.bottom > viewportDp.second)
        compose.onNodeWithText("回到最新").assertDoesNotExist()

        timeline().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        compose.onNodeWithText("最新回复结尾").assertIsDisplayed()
        compose.onNodeWithText("回到最新").assertDoesNotExist()
    }

    @Test fun earlierMessagesShowTheButtonAndClickingItReachesTheLatestReply() {
        openConversation()
        browseEarlierMessages()
        compose.onNodeWithTag("message-bubble:latest").assertDoesNotExist()
        compose.onNodeWithText("回到最新").assertIsDisplayed().performClick()

        compose.onNodeWithText("最新回复开头").assertIsDisplayed()
        compose.onNodeWithText("回到最新").assertDoesNotExist()
    }

    @Test fun theButtonHidesAsSoonAsTheLatestReplyEntersTheViewport() {
        openConversation()
        browseEarlierMessages()
        compose.onNodeWithText("回到最新").assertIsDisplayed()
        timeline().performScrollToIndex(HistoryCount + 1)
        val height = timeline().fetchSemanticsNode().boundsInRoot.height
        timeline().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -height / 2f) }

        val viewport = timeline().fetchSemanticsNode().boundsInRoot
        val reply = compose.onNodeWithTag("message-bubble:latest").getUnclippedBoundsInRoot()
        val replyTop = with(compose.density) { reply.top.toPx() }
        assertTrue("Earlier content remains above the latest reply", replyTop > viewport.top)
        assertTrue("The latest reply has entered the viewport", replyTop < viewport.bottom)
        compose.onNodeWithText("回到最新").assertDoesNotExist()
    }

    @Test fun reachingTheEndResumesFollowingInTheOpenedConversation() {
        openConversation()
        timeline().performTouchInput { swipeUp(durationMillis = 500) }
        timeline().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        compose.onNodeWithText("最新回复结尾").assertIsDisplayed()

        compose.runOnIdle {
            events.tryEmit(VerifiedConversationEvent.TimelineUpsert(
                eventId = "next-reply",
                occurredAt = 2000L,
                revision = 1L,
                message = TimelineMessage(
                    id = "next",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("后续回复\n\n" + "继续回答\n\n".repeat(4) + "后续回复结尾")),
                    timestamp = HistoryCount + 2L,
                    conversationId = ConversationId("thread"),
                ),
            ))
        }

        compose.onNodeWithText("后续回复结尾").assertIsDisplayed()
        compose.onNodeWithText("回到最新").assertDoesNotExist()
    }

    @Test fun foregroundResynchronizationKeepsTheReadingPosition() {
        val controller = openConversation()
        browseEarlierMessages()
        compose.onNodeWithTag("message-bubble:latest").assertDoesNotExist()
        val before = timeline().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

        compose.runOnIdle { controller.onForegrounded() }
        compose.waitForIdle()

        assertEquals("补同步不能把用户拉回底部", before,
            timeline().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value(), 0.001f)
        compose.onNodeWithTag("message-bubble:latest").assertDoesNotExist()
        compose.onNodeWithText("回到最新").assertIsDisplayed()
    }

    private fun timeline() = compose.onNode(hasScrollToIndexAction() and !hasTestTag("conversation-browser"))

    private fun browseEarlierMessages() {
        timeline().performScrollToIndex(1)
        timeline().performTouchInput { swipeUp(durationMillis = 500) }
    }

    private fun openConversation(
        releaseLastPage: CompletableDeferred<Unit>? = null,
        historyFailure: String? = null,
        latestKey: () -> String = { "latest" },
        latestTurn: () -> String? = { null },
    ): WorkbenchController {
        val history = (1..HistoryCount).map { index ->
            TimelineMessage(
                id = "history-$index",
                sender = "user",
                parts = listOf(MessagePart.Text("历史消息 $index：" + "历史内容。".repeat(120))),
                timestamp = index.toLong(),
            )
        }
        fun latest() = TimelineMessage(
            id = latestKey(), generationId = latestTurn(),
            sender = "assistant",
            parts = listOf(MessagePart.Text(
                "最新回复开头\n\n" + (1..60).joinToString("\n\n") { "最新回复第 $it 段" } + "\n\n最新回复结尾",
            )),
            timestamp = HistoryCount + 1L,
        )
        val gateway = object : ConversationRepository {
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
                ConversationPage(emptyList(), null)
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage =
                error("工作台应使用历史窗口入口")
            override suspend fun readRecentHistory(conversationId: String): TimelinePage {
                historyFailure?.let { error(it) }
                if (releaseLastPage == null) return TimelinePage(history + latest(), null)
                return TimelinePage(listOf(latest()), "older", hasCompleteHistory = false, hasRecentHistory = true)
            }
            override suspend fun readOlderHistory(conversationId: String, cursor: String): TimelinePage {
                requireNotNull(releaseLastPage).await()
                return TimelinePage(history, null)
            }
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
                Conversation(ConversationId("thread"), "会话", 0)
            override suspend fun submitMessage(message: OutgoingMessage) =
                MessageAcceptance("message", message.clientMessageId.value)
            override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun cancelGeneration(generationId: String, requestId: String) =
                CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        }
        val controller = WorkbenchController(
            scope,
            gateway,
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            { ConversationScope("p", "g", "a", "i") },
        )
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, 640.dp)) {
                    if (mounted.value) WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {})
                }
            }
        }
        compose.runOnIdle { controller.openThread("thread") }
        if (releaseLastPage == null && historyFailure == null) compose.onNodeWithText("最新回复开头").assertIsDisplayed()
        return controller
    }

    private companion object {
        const val HistoryCount = 8
    }
}
