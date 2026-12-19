package com.openandroidintelligence.conversation.workbench

import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.components.noticeText
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class WorkbenchLayoutRegressionTest : WorkbenchLayoutRegressionFixture() {
    @Test fun firstDraftHasAnEnabledSendButtonWithoutAnExistingThread() {
        val controller = WorkbenchController(scope, EmptyGateway(), object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }, { ConversationScope("p", "g", "a", "i") })
        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {})
            }
        }
        compose.runOnIdle { controller.editDraft("1111") }
        compose.onNodeWithContentDescription("发送").assertIsEnabled()
    }

    @Test fun initializingBlankPageDoesNotClaimThatApprovalCardsAreUnsupported() {
        val controller = WorkbenchController(scope, EmptyGateway(), object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }, { ConversationScope("p", "g", "a", "i") }, allowSending = false, restoreLastThread = false)
        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {},
                    connectionHealth = StreamHealth.CONNECTING)
            }
        }
        compose.onNodeWithText("有什么想聊的？").assertIsDisplayed()
        compose.onNodeWithText("正在连接…", substring = true).assertIsDisplayed()
        compose.onNodeWithText("当前不支持审批卡片，请用 /approve 文本命令回复。").assertDoesNotExist()
        // 空白草稿下右侧为单一动态主按钮（语音输入），不再永久挂载禁用发送按钮
        compose.onNodeWithContentDescription("语音输入").assertIsDisplayed()
        compose.onNodeWithContentDescription("发送").assertDoesNotExist()
        // 填入草稿后切换为发送按钮，且在 allowSending = false 时保持禁用
        compose.runOnIdle { controller.editDraft("待发送测试") }
        compose.onNodeWithContentDescription("发送").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test fun liveCorePreservesNativeConnectionFailuresAndNormalIdleInTheTopBar() {
        verifyLiveCoreAndNativeDisplay(1f)
    }

    @Test fun largeFontUsesTheSameCoreAndNativeConnectionDisplay() {
        verifyLiveCoreAndNativeDisplay(1.8f)
    }

    private fun verifyLiveCoreAndNativeDisplay(fontScale: Float) {
        val nativeHealth = MutableStateFlow(StreamHealth.IDLE)
        var coreHealth by mutableStateOf<StreamHealth?>(StreamHealth.LIVE)
        val controller = WorkbenchController(scope, EmptyGateway(), object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }, { ConversationScope("p", "g", "a", "i") }, streamHealthSource = object : StreamHealthSource {
            override val streamHealth = nativeHealth
        })
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                MaterialTheme {
                    WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {},
                        connectionHealth = coreHealth)
                }
            }
        }
        listOf(
            StreamHealth.IDLE to "已连接",
            StreamHealth.CONNECTING to "正在连接…",
            StreamHealth.LIVE to "已连接",
            StreamHealth.RECONNECTING to "重连中…",
            StreamHealth.FAILED to "通道已断开",
            StreamHealth.LIVE to "已连接",
            StreamHealth.IDLE to "已连接",
        ).forEach { (health, label) ->
            compose.runOnIdle { nativeHealth.value = health }
            compose.onNodeWithText("gateway · $label").assertIsDisplayed()
        }
        listOf(
            StreamHealth.CONNECTING to "正在连接…",
            StreamHealth.RECONNECTING to "重连中…",
            StreamHealth.FAILED to "通道已断开",
        ).forEach { (health, label) ->
            compose.runOnIdle { coreHealth = health; nativeHealth.value = StreamHealth.LIVE }
            compose.onNodeWithText("gateway · $label").assertIsDisplayed()
        }
        compose.runOnIdle { coreHealth = null; nativeHealth.value = StreamHealth.IDLE }
        compose.onNodeWithText("gateway · 实时通道未建立").assertIsDisplayed()
        compose.runOnIdle { coreHealth = StreamHealth.LIVE }
        compose.onNodeWithText("gateway · 已连接").assertIsDisplayed()
        compose.runOnIdle { assertEquals("展示合成不能改变原生流真值", StreamHealth.IDLE, controller.state.value.streamHealth) }
        compose.onNodeWithContentDescription("打开会话抽屉").performClick()
        compose.onNodeWithText("在线").assertIsDisplayed()
        compose.runOnIdle { nativeHealth.value = StreamHealth.RECONNECTING }
        compose.onNodeWithText("重连中…").assertIsDisplayed()
    }

    @Test fun searchFieldGrowsWithFontScaleInsteadOfClippingItsPlaceholder() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.5f)) {
                MaterialTheme {
                    Box(Modifier.size(320.dp, 640.dp)) {
                        ThreadDrawer("gateway", Loadable.Empty, null, {}, {}, {}, {}, {}, onLogout = {})
                    }
                }
            }
        }
        val placeholderHeight = compose.onNodeWithText("搜索会话…", useUnmergedTree = true).textLayoutHeight()
        val field = compose.onNode(hasSetTextAction(), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "搜索框必须容纳完整占位文字：字段高 ${field.height}px，文字高 ${placeholderHeight}px",
            field.height >= placeholderHeight,
        )
        // 旧实现把高度写死为 44dp，比 Material 文本字段的最小高度（56dp）还小，
        // 装饰区内边距被压缩后占位文字就会被裁掉。
        val materialMinimum = with(compose.density) { OutlinedTextFieldDefaults.MinHeight.roundToPx() }
        assertTrue(
            "搜索框不能低于 Material 文本字段最小高度：字段高 ${field.height}px，最小值 ${materialMinimum}px",
            field.height >= materialMinimum,
        )
    }

    @Test fun failedSendExplainsItselfInsteadOfShowingABareErrorCode() = with(org.robolectric.RuntimeEnvironment.getApplication()) {
        val readable = noticeText("SEND_FAILED:MASTER_KEY_UNAVAILABLE")
        assertTrue("失败提示必须给出可操作说明：$readable", readable.contains("主密钥") && !readable.contains("MASTER_KEY_UNAVAILABLE"))
        assertTrue(noticeText("STEERING_UNAVAILABLE:CAPABILITY").contains("草稿已保留"))
        assertTrue(noticeText("STEERING_UNAVAILABLE:ATTACHMENTS").contains("只接受文本"))
        assertTrue(noticeText("STEERED:CURRENT_TURN").contains("已交给 Agent"))
        assertEquals("已创建新对话", noticeText("已创建新对话"))
    }

    @Test fun remote401ShowsOneCopyableErrorAndRetiresThinking() {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 16)
        var clientId: ClientMessageId? = null
        val thread = ConversationId("conv_failure")
        val gateway = object : ConversationRepository by EmptyGateway() {
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
                Conversation(thread, "", 0)
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
                clientId = message.clientMessageId
                return MessageAcceptance("user", message.clientMessageId.value, "gen_failure")
            }
            override suspend fun submitMessage(conversationId: String, message: OutgoingMessage) = submitMessage(message)
            override fun observeEvents(scope: ConversationScope) = eventFlow
        }
        val controller = WorkbenchController(scope, gateway, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }, { ConversationScope("p", "g", "a", "i") })
        compose.setContent { MaterialTheme { WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {}) } }
        compose.runOnIdle { controller.editDraft("请求"); controller.sendDraft() }
        compose.onNodeWithText("正在思考").assertIsDisplayed()

        val failure = ConversationFailure(ConversationFailureOrigin.REMOTE, "401", "Provider HTTP 401", details = "第一行\n第二行 timeout")
        compose.runOnIdle {
            assertTrue(eventFlow.tryEmit(VerifiedConversationEvent.MessageStatus("failed", 1, thread, "user", requireNotNull(clientId),
                AgentMessageStatus.FAILED, 2, AgentMessageErrorCode.AGENT_REQUEST_FAILED, "gen_failure", failure)))
        }
        compose.onNodeWithText("正在思考").assertDoesNotExist()
        compose.onAllNodesWithText("Provider HTTP 401").assertCountEquals(1)
        compose.onNodeWithText("AGENT_MESSAGE_FAILED", substring = true).assertDoesNotExist()
        compose.onNodeWithText("检查连接", substring = true).assertDoesNotExist()
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val copy = context.getString(com.openandroidintelligence.ui.resources.R.string.conv_failure_copy)
        val details = context.getString(com.openandroidintelligence.ui.resources.R.string.conv_failure_details)
        val full = "Provider HTTP 401\n\n第一行\n第二行 timeout\n\n401"
        compose.onNodeWithText(copy).performClick()
        compose.runOnIdle {
            val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
            assertEquals(full, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
        compose.onNodeWithText(details).performClick()
        compose.onNodeWithTag("conversation-failure-full-text").assertTextEquals(full)
        controller.close()
    }

    @Test
    fun thinkingIndicatorRendersWhenThinkingAndDisappearsWhenStreamingDeltaArrives() {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 16)
        val controller = streamingController(eventFlow)

        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {})
            }
        }

        // 欢迎页初始不显示思考指示器
        compose.onNodeWithText("有什么想聊的？").assertIsDisplayed()
        compose.onNodeWithText("正在思考").assertDoesNotExist()

        // 发送草稿进入排队状态
        compose.runOnIdle {
            controller.editDraft("你好")
            controller.sendDraft()
        }

        // 等待助手开始输出时应显示思考指示器
        compose.onNodeWithText("正在思考").assertIsDisplayed()
        compose.onAllNodesWithText("你好").onFirst().assertIsDisplayed()

        emitAssistant(eventFlow, "evt_1", 1000L, 1L, "助理正在回答中", "STREAMING")

        // 首段输出到达后切换为输出指示器
        compose.onNodeWithText("正在思考").assertDoesNotExist()
        compose.onNodeWithText("正在输出…").assertIsDisplayed()
        compose.onNodeWithText("助理正在回答中", substring = true).assertIsDisplayed()

        emitAssistant(eventFlow, "evt_2", 1010L, 2L, "助理正在回答中，回答完毕。", "CONFIRMED")

        // 终答到达后只保留完整的回复
        compose.onNodeWithText("正在思考").assertDoesNotExist()
        compose.onNodeWithText("正在输出…").assertDoesNotExist()
        compose.onNodeWithText("助理正在回答中，回答完毕。", substring = true).assertIsDisplayed()
    }

    private fun streamingController(eventFlow: MutableSharedFlow<VerifiedConversationEvent>): WorkbenchController {
        val gateway = object : ConversationRepository {
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
                Conversation(ConversationId("conv_streaming"), "", 0)
            override suspend fun submitMessage(message: OutgoingMessage) =
                MessageAcceptance("msg_user_1", message.clientMessageId.value)
            override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun cancelGeneration(generationId: String, requestId: String) =
                CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        }
        return WorkbenchController(
            scope,
            gateway,
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            { ConversationScope("p", "g", "a", "i") },
        )
    }

    private fun emitAssistant(
        eventFlow: MutableSharedFlow<VerifiedConversationEvent>, eventId: String, occurredAt: Long, revision: Long,
        text: String, state: String,
    ) {
        compose.runOnIdle {
            eventFlow.tryEmit(
                VerifiedConversationEvent.TimelineUpsert(
                    eventId = eventId,
                    occurredAt = occurredAt,
                    revision = revision,
                    message = TimelineMessage(
                        id = "msg_asst_1",
                        sender = "assistant",
                        parts = listOf(MessagePart.Text(text)),
                        timestamp = 1000L,
                        state = state,
                        conversationId = ConversationId("conv_streaming"),
                    ),
                ),
            )
        }
    }

    @Test
    fun thinkingIndicatorDisappearsWhenGenerationIsStopped() {
        var cancellationCalls = 0
        val gateway = object : ConversationRepository, GenerationTracker {
            override val generationId = kotlinx.coroutines.flow.MutableStateFlow<String?>("gen_stop")
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
                Conversation(ConversationId("conv_stop"), "", 0)
            override suspend fun submitMessage(message: OutgoingMessage) =
                MessageAcceptance("msg_user_1", message.clientMessageId.value)
            override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult {
                assertEquals("gen_stop", generationId)
                cancellationCalls++
                this.generationId.value = null
                return CancelGenerationResult(CancelGenerationOutcome.CANCELLED)
            }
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
                WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {})
            }
        }

        compose.runOnIdle {
            controller.editDraft("正在提问")
            controller.sendDraft()
        }
        compose.onNodeWithText("正在思考").assertIsDisplayed()

        compose.runOnIdle {
            controller.stopGeneration()
        }
        compose.runOnIdle {
            assertEquals(1, cancellationCalls)
            assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        }
        compose.onNodeWithText("正在思考").assertDoesNotExist()
    }

    private fun SemanticsNodeInteraction.textLayoutHeight(): Int {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().size.height
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "w1000dp-h850dp-mdpi")
    fun workbenchRespectsOwnNarrowConstraintsAndPreservesStateAcrossOverrideToggle() {
        val controller = sidebarController()
        var widthOverride by mutableStateOf<androidx.compose.ui.unit.Dp?>(null)
        compose.setContent {
            MaterialTheme {
                // 实际运行在宽窗里，容器保持手机宽度。
                Box(Modifier.size(411.dp, 800.dp)) {
                    WorkbenchScreen(
                        controller = controller,
                        gatewayLabel = "gateway",
                        onOpenSettings = {},
                        onPickCamera = {},
                        onPickGallery = {},
                        onPickDocument = {},
                        onVoiceInput = {},
                        onLogout = {},
                        settingsOpen = true,
                        onSettingsOpenChange = {},
                        settingsPanel = { onClose -> SidebarSettingsFixture(onClose, {}) },
                        availableWidthOverride = widthOverride,
                    )
                }
            }
        }
        compose.waitForIdle()
        // 未传 override 时应按自身 411dp 渲染手机全屏设置覆盖层，不得被外层 1000.dp 误切为宽屏侧栏
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertIsDisplayed()

        // 切入设置子页后动态切换 availableWidthOverride，设置子页状态不得重置丢失
        compose.onNodeWithText("进入设置子页").performClick()
        compose.onNodeWithText("设置子页状态").assertIsDisplayed()

        compose.runOnIdle { widthOverride = 411.dp }
        compose.waitForIdle()
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertIsDisplayed()
        compose.onNodeWithText("设置子页状态").assertIsDisplayed()

        compose.runOnIdle { widthOverride = null }
        compose.waitForIdle()
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertIsDisplayed()
        compose.onNodeWithText("设置子页状态").assertIsDisplayed()
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun narrowTopBarEllipsizesLongHostWhileKeepingTransportRouteFullyVisible() {
        assertNarrowTopBarKeepsTransportRouteVisible(compose, sidebarController())
    }
}
