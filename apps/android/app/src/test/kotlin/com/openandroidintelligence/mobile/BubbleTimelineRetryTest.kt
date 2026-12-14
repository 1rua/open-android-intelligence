package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.ConversationStreamFailure
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.StreamHealthSource
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.openandroidintelligence.ui.resources.R as UiR

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BubbleTimelineRetryTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun compactWindowSeparatesListAndCloseActionsAndExposesTitleAsHeading() {
        val list = context.getString(UiR.string.conv_bubble_action_session_list)
        val close = context.getString(UiR.string.common_action_close)
        var browsed = 0
        var closed = 0
        val selected = androidx.compose.runtime.mutableStateOf(true)
        compose.setContent {
            OpenAndroidIntelligenceTheme {
                BubbleFrame(
                    title = if (selected.value) "测试会话" else "全部会话",
                    onShowBrowser = if (selected.value) ({ browsed++; selected.value = false }) else null,
                    onClose = { closed++ },
                ) {
                    androidx.compose.material3.Text("正文")
                }
            }
        }
        compose.onNodeWithText("测试会话")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithText(list).assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText(list).assertDoesNotExist()
        compose.onNodeWithText("全部会话").assertIsDisplayed()
        compose.onNodeWithText("正文").assertIsDisplayed()
        assertEquals(1, browsed)
        assertEquals(0, closed)
        compose.onNodeWithText(close).assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, closed)
    }

    @Test fun `正文可读时只重试当前会话的可恢复事件订阅故障`() {
        val retryLabel = context.getString(UiR.string.common_action_retry)
        val host = Host()
        val failure = ConversationStreamFailure(
            "thread-a", ConversationFailure(ConversationFailureOrigin.LOCAL_TRANSPORT, message = "会话事件订阅已断开"),
            sessionNotice = true, canRetry = true,
        )
        withOpenBubble(host) {
            compose.runOnIdle { host.streamFailureDetail.value = failure.copy(conversationId = "thread-b") }
            compose.onNodeWithText(retryLabel).assertDoesNotExist()
            compose.runOnIdle { host.streamFailureDetail.value = failure.copy(canRetry = false) }
            compose.onNodeWithText(retryLabel).assertDoesNotExist()

            compose.runOnIdle { host.streamFailureDetail.value = failure }
            compose.onNodeWithText("已收到的正文", substring = true).assertIsDisplayed()
            compose.onNodeWithText("会话事件订阅已断开").assertIsDisplayed()
            val before = compose.runOnIdle { host.timelineReads.toList() }
            compose.onNodeWithText(retryLabel).assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertEquals(before + "thread-a", host.timelineReads)
                host.streamFailureDetail.value = null
            }
            compose.onNodeWithText(retryLabel).assertDoesNotExist()
            compose.onNodeWithText("已收到的正文", substring = true).assertIsDisplayed()
        }
    }

    @Config(qualifiers = "zh-rCN")
    @Test fun `气泡历史失败只显示中文失败标题且重试可恢复正文`() =
        assertHistoryRetry("暂时无法加载", "重试")

    @Config(qualifiers = "en-rUS")
    @Test fun `气泡历史失败使用英文标题和重试按钮`() =
        assertHistoryRetry("Unable to load", "Retry")

    private fun assertHistoryRetry(title: String, retry: String) {
        val host = Host().apply { timelineFailure = IllegalStateException("REMOTE_HISTORY_NOT_RETURNED") }
        withOpenBubble(host) {
            compose.onNodeWithText(title).assertIsDisplayed()
            compose.onNodeWithText("暂时无法取得内容", substring = true).assertDoesNotExist()
            compose.runOnIdle { host.timelineFailure = null }
            compose.onNodeWithText(retry).assertIsDisplayed().performClick()
            compose.onNodeWithText("已收到的正文", substring = true).assertIsDisplayed()
            compose.onNodeWithText(title).assertDoesNotExist()
        }
    }

    private fun withOpenBubble(host: Host, verify: () -> Unit) {
        val job = SupervisorJob()
        val controller = WorkbenchController(
            CoroutineScope(job + Dispatchers.Unconfined), host,
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
            },
            { ConversationScope("profile-a", "https://gateway.example", "account-a", "installation") },
            streamHealthSource = host,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
            mediaDispatcher = Dispatchers.Unconfined,
        )
        val pickers = ConversationAttachmentPickers(camera = {}, gallery = {}, document = {}, receive = { false }, paste = {})
        try {
            controller.openThread("thread-a")
            compose.setContent {
                OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                    BubbleChat(controller, status = null, pickers = pickers, modifier = Modifier.fillMaxSize())
                }
            }

            verify()
        } finally {
            controller.close()
            job.cancel()
        }
    }

    private class Host : ConversationRepository, StreamHealthSource {
        override val streamHealth = flowOf(StreamHealth.LIVE)
        override val streamFailureDetail = MutableStateFlow<ConversationStreamFailure?>(null)
        val timelineReads = mutableListOf<String>()
        var timelineFailure: IllegalStateException? = null

        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
            timelineReads += conversationId
            timelineFailure?.let { throw it }
            val message = TimelineMessage("reply", "assistant", listOf(MessagePart.Text("已收到的正文")), 1L)
            return TimelinePage(listOf(message), null)
        }
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = error("意外创建会话")
        override suspend fun submitBatch(batch: MessageBatch) = error("意外发送消息")
        override suspend fun submitMessage(message: OutgoingMessage) = error("意外发送消息")
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) = error("意外中止生成")
    }
}
