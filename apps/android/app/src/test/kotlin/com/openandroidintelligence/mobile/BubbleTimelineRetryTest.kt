package com.openandroidintelligence.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.ConversationStreamFailure
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.StreamHealthSource
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import kotlinx.coroutines.CompletableDeferred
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

    private lateinit var activity: ComponentActivity

    // 抽屉中的会话行也会出现同名文本，顶栏须有独立、可见的标题语义。
    private fun assertCurrentTitle(title: String) {
        compose.onNode(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            .assertIsDisplayed()
        compose.onNodeWithTag("workbench-drawer").assertIsNotDisplayed()
    }

    @Test fun bubbleShowsTheMainWorkbenchInsteadOfAnIsolatedSessionList() {
        withOpenBubble(Host()) {
            compose.onNodeWithTag("chat-workbench-root").assertIsDisplayed()
            compose.onNodeWithTag("chat-timeline").assertIsDisplayed()
            assertCurrentTitle("当前会话")
            compose.onNodeWithTag("chat-open-drawer").assertTouchHeightIsEqualTo(48.dp)
            compose.onNodeWithText(context.getString(UiR.string.conv_bubble_action_session_list)).assertDoesNotExist()
            compose.onNodeWithText(context.getString(UiR.string.conv_bubble_title_all_sessions)).assertIsNotDisplayed()
        }
    }

    @Test fun delayedConversationCatalogDoesNotEvictTheNotificationTarget() {
        val release = CompletableDeferred<Unit>()
        val host = Host(release)
        withOpenBubble(host, management = true) {
            compose.onNodeWithTag("chat-timeline").assertIsDisplayed()
            compose.runOnIdle { release.complete(Unit) }
            compose.onNodeWithText("已收到的正文", substring = true).assertIsDisplayed()
            compose.runOnIdle { assertEquals(listOf("thread-a"), host.timelineReads) }
        }
    }

    @Test fun backClosesTheDrawerThenTheBubbleWithoutAnotherList() {
        val host = Host()
        withOpenBubble(host) {
            compose.onNodeWithTag("chat-open-drawer").performClick()
            compose.onNodeWithTag("workbench-drawer").assertIsDisplayed()
            compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithTag("workbench-drawer").assertIsNotDisplayed()
            compose.onNodeWithText("已收到的正文", substring = true).assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(0, host.closes)
                activity.onBackPressedDispatcher.onBackPressed()
            }
            compose.runOnIdle { assertEquals(1, host.closes) }
        }
    }

    @Test fun newConversationUsesSystemBackInsteadOfASecondWindowCloseButton() {
        val host = Host()
        withOpenBubble(host) {
            compose.onNodeWithTag("chat-new-conversation").performClick()
            assertCurrentTitle("新建的会话")
            compose.onNodeWithTag("chat-close-window").assertDoesNotExist()
            compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
            compose.runOnIdle {
                assertEquals(listOf("thread-a", "new-thread"), host.timelineReads)
                assertEquals(1, host.closes)
            }
        }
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
            compose.onNodeWithTag("approval_unsupported_hint").assertDoesNotExist()
            val before = compose.runOnIdle { host.timelineReads.toList() }
            compose.onNodeWithText(retryLabel).assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertEquals(before + "thread-a", host.timelineReads)
                host.streamFailureDetail.value = null
            }
            compose.onNodeWithText(retryLabel).assertDoesNotExist()
            compose.onNodeWithTag("approval_unsupported_hint").assertIsDisplayed()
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

    private fun withOpenBubble(host: Host, management: Boolean = false, verify: () -> Unit) {
        val job = SupervisorJob()
        val controller = WorkbenchController(
            CoroutineScope(job + Dispatchers.Unconfined), host,
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
            },
            { ConversationScope("profile-a", "https://gateway.example", "account-a", "installation") },
            streamHealthSource = host, supportsConversationManagement = management,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
            mediaDispatcher = Dispatchers.Unconfined,
        )
        val pickers = ConversationAttachmentPickers(camera = {}, gallery = {}, document = {}, receive = { false }, paste = {})
        try {
            controller.openThread("thread-a")
            compose.setContent {
                activity = LocalContext.current as ComponentActivity
                OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                    BubbleChat(
                        controller, status = null, pickers = pickers, modifier = Modifier.fillMaxSize(),
                        title = "当前会话", onClose = { host.closes++ }, onLogout = {}, settings = { _, _, _ -> },
                    )
                }
            }

            verify()
        } finally {
            controller.close()
            job.cancel()
        }
    }

    private class Host(private val release: CompletableDeferred<Unit>? = null) : ConversationRepository, StreamHealthSource {
        override val streamHealth = flowOf(StreamHealth.LIVE)
        override val streamFailureDetail = MutableStateFlow<ConversationStreamFailure?>(null)
        val timelineReads = mutableListOf<String>()
        var closes = 0
        var timelineFailure: IllegalStateException? = null

        override suspend fun readOrganization() = ConversationOrganization()
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest): ConversationPage {
            release?.await()
            return ConversationPage(emptyList(), null)
        }
        override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
            timelineReads += conversationId
            timelineFailure?.let { throw it }
            val message = TimelineMessage("reply", "assistant", listOf(MessagePart.Text("已收到的正文")), 1L)
            return TimelinePage(listOf(message), null)
        }
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            Conversation(ConversationId("new-thread"), "新建的会话", 1L)
        override suspend fun submitBatch(batch: MessageBatch) = error("意外发送消息")
        override suspend fun submitMessage(message: OutgoingMessage) = error("意外发送消息")
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) = error("意外中止生成")
    }
}
