package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.components.readableFailure
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class CreateFailureVisibilityTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @After fun close() { scope.cancel() }

    @org.robolectric.annotation.Config(qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
    @Test fun `发送途中断线或超时直接说明原因`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals("发送时与电脑的连接中断了。", context.readableFailure("SEND_OUTCOME_UNKNOWN:TRANSPORT_CLOSED"))
        assertEquals("发送超时，电脑没有返回结果。", context.readableFailure("SEND_OUTCOME_UNKNOWN:RPC_TIMEOUT"))
        assertEquals("电脑没有返回发送结果。", context.readableFailure("SEND_OUTCOME_UNKNOWN:UNKNOWN"))
    }

    @org.robolectric.annotation.Config(qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
    @Test fun `原任务已切换或已结束时说明引导未发出`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals("当前任务已切换，这条引导没有发出。", context.readableFailure("SEND_FAILED:STEERING_GENERATION_CHANGED"))
        assertEquals("没有正在运行的任务，这条引导没有发出。", context.readableFailure("SEND_FAILED:NO_RUNNING_GENERATION"))
    }

    @Test fun failedCreationRetainsAnExplanationAfterTheProgressCardDisappears() = scenario(
        "AGENT_OFFLINE", "当前 Agent 已离线，请等待恢复连接后重试。")

    @org.robolectric.annotation.Config(qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
    @Test fun `创建请求没有回执时准确说明缺少会话编号`() = scenario(
        "OUTCOME_UNKNOWN", "电脑没有返回新会话编号。")

    @org.robolectric.annotation.Config(qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
    @Test fun `提前建会话的目录和模型错误可读且不泄露代码`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals("电脑不允许在此目录新建会话。请选择已有的项目目录。",
            context.readableFailure("CONVERSATION_CREATE_FAILED:CURSOR_PATH_NOT_ALLOWED"))
        assertEquals("电脑未能提供模型列表。", context.readableFailure("MODEL_CATALOG_FAILED:BAD_RESPONSE"))
        assertEquals("电脑上的 Hermes 未能创建会话。", context.readableFailure("CONVERSATION_CREATE_FAILED:HERMES_UPSTREAM_ERROR"))
    }

    @Test fun `会话仍有正文时可从订阅告警重试`() {
        var retries = 0
        compose.setContent {
            MaterialTheme {
                ConversationFailureRow(
                    key = "subscription:source",
                    failure = ConversationFailure(ConversationFailureOrigin.UNKNOWN, "HARNESS_EVENTS_UNAVAILABLE"),
                    subscription = true,
                    onRetry = { retries++ },
                )
            }
        }
        compose.onNodeWithText("重试").performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @org.robolectric.annotation.Config(qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
    @Test fun `电脑端返回内部错误时提供操作提示并在详情中保留原文`() {
        val failure = ConversationFailure(ConversationFailureOrigin.REMOTE, "HERMES_UPSTREAM_ERROR", "Internal error")
        compose.setContent { MaterialTheme { ConversationFailureRow("remote", failure) } }
        compose.onNodeWithText("电脑端处理失败。请检查助手状态和会话目录，再决定是否重试。").assertIsDisplayed()
        compose.onNodeWithText("错误详情").performClick()
        compose.onNodeWithText("Internal error", substring = true).assertIsDisplayed()
    }

    private fun scenario(errorCode: String, expectedText: String) {
        val failure = CompletableDeferred<Unit>()
        val repository = object : ConversationRepository {
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(listOf(ConversationSummary(ConversationId("source"), "原会话", 1)), null)
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation {
                failure.await()
                error(errorCode)
            }
            override suspend fun submitMessage(message: OutgoingMessage) = MessageAcceptance("unused", message.clientMessageId.value)
            override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        }
        val controller = WorkbenchController(scope, repository, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }, { ConversationScope("p", "g", "a", "i") }, replyTimeouts = WorkbenchController.ReplyTimeouts(enabled=false))
        compose.setContent { MaterialTheme { WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {}) } }
        compose.runOnIdle { controller.openThread("source") }
        compose.onNodeWithContentDescription("新建对话").performClick()
        compose.runOnIdle { assertTrue(controller.state.value.creatingThread) }
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { failure.complete(Unit) }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        compose.onNodeWithText("正在创建对话…").assertDoesNotExist()
        compose.runOnIdle {
            println("失败300ms后: active=${controller.state.value.activeThreadId}, creating=${controller.state.value.creatingThread}, notice=${controller.state.value.notice}")
            assertFalse(controller.state.value.creatingThread)
            assertEquals("source", controller.state.value.activeThreadId)
        }
        compose.onNodeWithText(expectedText).assertExists()
    }
}
