package com.openandroidintelligence.assistant

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Insets
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import android.view.View
import android.view.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantStateFrames
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionOption
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.workbench.AgentQuestionActionHandler
import com.openandroidintelligence.conversation.workbench.ApprovalCardTags
import com.openandroidintelligence.conversation.workbench.FileDiffSheetTags
import com.openandroidintelligence.conversation.workbench.TurnFileChangesCardTags
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.flow.MutableStateFlow
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 助理根组合的行为回归。
 *
 * 这里锁两件在真机上很难复现的事：
 * 1. **状态机集成**：根组合发出的每个用户动作都走同一条 reducer，只有主进程真正
 *    接收的发送才展开会话；失败保持紧凑输入，草稿不受影响；
 * 2. **窗口高度回传**：根节点测量到的像素高度必须真的回传给宿主（窗口高度由它决定），
 *    而且内容变化（展开会话）后要上报新的高度。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantSessionRootTest {
    @get:Rule val compose = createComposeRule()

    private fun userEntry(id: String, text: String) = assistantUserEntry(id, text)

    private fun approvalEntry(): TimelineEntry = assistantApprovalEntry()

    private fun render(
        draft: String = "",
        onSend: () -> Boolean = { true },
        controller: AssistantSessionUiController = AssistantSessionUiController(),
        timeline: List<TimelineEntry> = emptyList(),
        heights: MutableList<Int> = mutableListOf(),
        attachments: List<AssistantCompactAttachment> = emptyList(),
        onRemoveAttachment: (String) -> Unit = {},
        onDecide: (String, ApprovalChoice) -> Unit = { _, _ -> },
        agentQuestions: List<AgentQuestionCard> = emptyList(),
        onQuestionAction: AgentQuestionActionHandler? = null,
    ): AssistantSessionUiController = renderAssistantRootFixture(
        compose, draft, onSend, controller, timeline, heights, attachments, onRemoveAttachment, onDecide,
        agentQuestions, onQuestionAction,
    )

    @Test fun `展开助理显示本会话问卷并回传结构化回答`() {
        val card = AgentQuestionCard(AgentQuestionId("question"), "thread_1", AgentQuestionForm(questions = listOf(
            AgentQuestionItem("q", "选择格式", options = listOf(AgentQuestionOption("simple", "简洁格式")), allowsCustom = false),
        )), requestedAt = 1L, canSubmit = true)
        val other = card.copy(conversationId = "other-thread", form = AgentQuestionForm(title = "另一个会话的问题", questions = emptyList()))
        val actions = mutableListOf<Triple<String, AgentQuestionId, AgentQuestionAction>>()
        val controller = render(agentQuestions = listOf(card, other), onQuestionAction = { conversationId, id, action ->
            actions += Triple(conversationId, id, action)
        })
        compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
        compose.onNodeWithText("另一个会话的问题").assertDoesNotExist()
        compose.onNodeWithText("简洁格式").performClick()
        compose.onNodeWithTag("agent_question_submit").performClick()
        compose.runOnIdle { assertEquals(listOf(Triple(card.conversationId, card.id,
            AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("q", listOf("simple")))))), actions) }
    }

    // ---- 状态机集成 ----

    @Test
    fun compactInputIsTheDefaultSurface() {
        val controller = render()

        compose.onNodeWithTag(AssistantCompactBarTags.INPUT).assertIsDisplayed()
        // 会话框容器在紧凑态不组合：没有消息区，也没有输入栏槽位。
        compose.onNodeWithTag(ASSISTANT_EXPANDED_PANEL_TAG).assertDoesNotExist()
        assertEquals(AssistantSurfaceState.COMPACT_INPUT, (controller.state as AssistantUiState.Visible).surface)
    }

    @Test
    fun acceptedSendExpandsTheConversationThroughTheSharedReducer() {
        val controller = render(onSend = { true })

        compose.onNodeWithTag(AssistantCompactBarTags.INPUT).assertIsDisplayed()
        compose.runOnIdle {
            controller.dispatch(AssistantUiEvent.SendRequested(accepted = true))
        }
        compose.waitForIdle()

        compose.onNodeWithTag(ASSISTANT_EXPANDED_PANEL_TAG).assertIsDisplayed()
        assertEquals(
            AssistantSurfaceState.EXPANDED_CONVERSATION,
            (controller.state as AssistantUiState.Visible).surface,
        )
    }

    @Test
    fun `定格发送接纳后重新挂载仍显示原稿和流式回答`() {
        val client = AssistantBridgeClient(RuntimeEnvironment.getApplication())
        @Suppress("UNCHECKED_CAST")
        val bridgeState = client.javaClass.getDeclaredField("current").apply { isAccessible = true }
            .get(client) as MutableStateFlow<AssistantState>
        val controller = AssistantSessionUiController()
        controller.dispatch(AssistantUiEvent.SessionShown)
        controller.dispatch(AssistantUiEvent.ScreenshotAvailable)
        val screenshot = mutableStateOf<Bitmap?>(Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888))
        var mounted by mutableStateOf(true)
        val previews = AssistantLocalPreviews()
        compose.setContent {
            if (mounted) {
                AssistantSessionContent(
                    client = client,
                    controller = controller,
                    previews = previews,
                    frozenScreenshot = screenshot,
                    onExitFrozen = { screenshot.value = null },
                )
            }
        }
        compose.waitForIdle()
        compose.runOnIdle {
            bridgeState.value = AssistantState(
                connected = true,
                sessionId = "session-a",
                activeThread = "thread-a",
                acceptedSendRequestId = "request-a",
                generation = AssistantGeneration.RUNNING,
                timeline = listOf(
                    userEntry("user-a", "本地原稿"),
                    userEntry("assistant-a", "流式回答").copy(
                        sender = "assistant", isUser = false, isStreaming = true,
                    ),
                ),
            )
        }
        compose.waitForIdle()
        assertEquals(AssistantOverlay.NONE, (controller.state as AssistantUiState.Visible).overlay)
        compose.onNodeWithTag(ASSISTANT_EXPANDED_PANEL_TAG).assertIsDisplayed()
        compose.onNodeWithText("本地原稿").assertIsDisplayed()
        compose.onNodeWithText("流式回答", substring = true).assertIsDisplayed()

        compose.runOnIdle { mounted = false }
        compose.waitForIdle()
        compose.runOnIdle { mounted = true }
        compose.waitForIdle()
        assertEquals(AssistantSurfaceState.EXPANDED_CONVERSATION, (controller.state as AssistantUiState.Visible).surface)
        compose.onNodeWithTag(ASSISTANT_EXPANDED_PANEL_TAG).assertIsDisplayed()
        compose.onNodeWithText("本地原稿").assertIsDisplayed()
        compose.onNodeWithText("流式回答", substring = true).assertIsDisplayed()
        client.dispose()
        previews.close()
    }

    @Test
    fun rejectedSendKeepsTheCompactInput() {
        val controller = render(onSend = { false })

        compose.runOnIdle {
            controller.dispatch(AssistantUiEvent.SendRequested(accepted = false))
        }
        compose.waitForIdle()

        compose.onNodeWithTag(ASSISTANT_EXPANDED_PANEL_TAG).assertDoesNotExist()
        compose.onNodeWithTag(AssistantCompactBarTags.INPUT).assertIsDisplayed()
    }

    @Test
    fun expandedConversationRendersTimelineRowsAndKeepsTheInputBar() {
        val controller = render(
            timeline = listOf(userEntry("u1", "帮我看看"), userEntry("u2", "再看一张")),
            onSend = { true },
        )
        // 唤起会重置成紧凑输入：展开必须由一次被接收的发送触发，而不是直接塞入旧状态。
        compose.runOnIdle {
            controller.dispatch(AssistantUiEvent.SendRequested(accepted = true))
        }
        compose.waitForIdle()

        compose.onNodeWithTag(ASSISTANT_EXPANDED_PANEL_TAG).assertIsDisplayed()
        compose.onNodeWithText("帮我看看").assertIsDisplayed()
        compose.onNodeWithText("再看一张").assertIsDisplayed()
        // 输入栏固定在会话框底部，永不被滚动带走。
        compose.onNodeWithTag(ASSISTANT_INPUT_BAR_TAG).assertIsDisplayed()
        compose.onNodeWithTag(AssistantCompactBarTags.INPUT).assertIsDisplayed()
        assertEquals(
            AssistantSurfaceState.EXPANDED_CONVERSATION,
            (controller.state as AssistantUiState.Visible).surface,
        )
    }

    @Test
    fun sessionShownDispatchedOnEntryResetsToCompactInput() {
        val stale = AssistantSessionUiController(
            AssistantUiState.Visible(
                surface = AssistantSurfaceState.EXPANDED_CONVERSATION,
                overlay = AssistantOverlay.SELECTING_SCREEN,
                expandedSince = 42L,
            ),
        )
        render(controller = stale)
        compose.waitForIdle()

        // 每次唤起都是新会话：根组合进入组合时发一次 SessionShown，旧形态被重置。
        val resolved = stale.state as AssistantUiState.Visible
        assertEquals(AssistantSurfaceState.COMPACT_INPUT, resolved.surface)
        assertEquals(AssistantOverlay.NONE, resolved.overlay)
    }

    @Test
    fun backPressedDispatchEndsTheSessionAndNotifiesTheHost() {
        var exits = 0
        val controller = AssistantSessionUiController()
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        AssistantSessionRoot(
                            draft = "",
                            onDraftChange = {},
                            enabled = true,
                            isGenerating = false,
                            isStopping = false,
                            hasUnknownOutcome = false,
                            onSend = { true },
                            onStop = {},
                            onExit = { exits++ },
                            controller = controller,
                        )
                    }
                }
            }
        }

        compose.runOnIdle { controller.dispatch(AssistantUiEvent.BackPressed) }
        compose.waitUntil(5_000) { exits == 1 }

        assertTrue(controller.state is AssistantUiState.Terminated)
        // 结束态不再渲染旧界面，宿主收到一次退出通知。
        compose.onNodeWithTag(AssistantSessionRootTags.ROOT).assertDoesNotExist()
        assertEquals(1, exits)
    }

    @Test
    fun bridgeNoticeIsRenderedAndDismissable() {
        var dismissed = 0
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        AssistantSessionRoot(
                            draft = "",
                            onDraftChange = {},
                            enabled = true,
                            isGenerating = false,
                            isStopping = false,
                            hasUnknownOutcome = false,
                            onSend = { true },
                            onStop = {},
                            onExit = {},
                            notice = "未连接，草稿已保留",
                            onDismissNotice = { dismissed++ },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(AssistantSessionRootTags.NOTICE).assertIsDisplayed()
        compose.onNodeWithText("未连接，草稿已保留").assertIsDisplayed()
        // 本进程提示可关闭，且关闭动作交回宿主（主进程的 notice 不会在本地被抹掉）。
        compose.onNodeWithContentDescription("关闭提示").performClick()
        assertEquals(1, dismissed)
    }

    // ---- 接线：审批 / 附件 / 录音 ----

    @Test
    fun approvalButtonsForwardTheCardIdAndThePressedChoiceToTheHost() {
        val decisions = mutableListOf<Pair<String, ApprovalChoice>>()
        val controller = render(timeline = listOf(approvalEntry()), onDecide = { id, choice -> decisions += id to choice })
        compose.runOnIdle {
            controller.dispatch(AssistantUiEvent.SendRequested(accepted = true))
        }
        compose.waitForIdle()

        compose.onNodeWithTag(ApprovalCardTags.button(ApprovalChoice.DENY)).performClick()
        compose.waitForIdle()

        // 按键必须真的交回宿主，而且带着被按下那张卡的 approvalId。
        assertEquals(listOf("apr_9" to ApprovalChoice.DENY), decisions)
    }

    @Test
    fun draftAttachmentsAreShownInTheInputBarAndRemovalTargetsTheirDraftId() {
        val removed = mutableListOf<String>()
        render(
            attachments = listOf(
                AssistantCompactAttachment(id = "draft-1", filename = "截图.png", mediaType = "image/png"),
                AssistantCompactAttachment(id = "draft-2", filename = "voice_1.m4a", mediaType = "audio/mp4"),
            ),
            onRemoveAttachment = { removed += it },
        )

        compose.onNodeWithTag(AssistantCompactBarTags.ATTACHMENTS).assertIsDisplayed()
        compose.onNodeWithTag(AssistantCompactBarTags.attachment("draft-1")).assertIsDisplayed()
        compose.onNodeWithTag(AssistantCompactBarTags.attachment("draft-2")).assertIsDisplayed()

        compose.onNodeWithContentDescription("移除附件：voice_1.m4a").performClick()
        assertEquals(listOf("draft-2"), removed)
    }

    @Test
    fun noAttachmentsMeansNoStrip() {
        render()

        compose.onNodeWithTag(AssistantCompactBarTags.ATTACHMENTS).assertDoesNotExist()
    }

    // ---- 顶部横条（需求 5.1） ----

    @Test
    fun theHandleIsShownFromTheFirstMomentInTheCompactForm() {
        render()

        // 初次唤起即显示：不需要点输入框、不需要有草稿。
        compose.onNodeWithTag(AssistantCompactBarTags.HANDLE).assertIsDisplayed()
        compose.onNodeWithContentDescription("向上滑动在 App 中打开").assertIsDisplayed()
    }

    @Test
    fun theSameHandleStaysAtTheTopWhenTheConversationExpands() {
        val controller = render()

        compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
        compose.waitForIdle()

        // 展开后仍然只有一个横条，且位于整个会话面板之上。
        compose.onNodeWithTag(AssistantCompactBarTags.HANDLE).assertIsDisplayed()
        compose.onNodeWithContentDescription("向上滑动在 App 中打开").assertExists()
        val handle = compose.onNodeWithTag(AssistantCompactBarTags.HANDLE).getUnclippedBoundsInRoot()
        val panel = compose.onNodeWithTag(ASSISTANT_EXPANDED_PANEL_TAG).getUnclippedBoundsInRoot()
        assertTrue(
            "横条必须在会话面板之上，handle.bottom=${handle.bottom} panel.top=${panel.top}",
            handle.bottom <= panel.top + 1.dp,
        )
    }

    @Test
    fun swipingUpTheHandleRequestsTheHandoffFromTheHost() {
        var handoffs = 0
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, 640.dp)) {
                    AssistantSessionRoot(
                        draft = "",
                        onDraftChange = {},
                        enabled = true,
                        isGenerating = false,
                        isStopping = false,
                        hasUnknownOutcome = false,
                        onSend = { true },
                        onStop = {},
                        onExit = {},
                        onRequestHandoff = { handoffs++ },
                    )
                }
            }
        }

        compose.onNodeWithTag(AssistantCompactBarTags.HANDLE).performTouchInput {
            val start = center
            swipe(start = start, end = Offset(start.x, start.y - 600f), durationMillis = 400)
        }
        compose.waitForIdle()

        assertEquals(1, handoffs)
    }

    @Test
    fun `会话和定格提示条都能重试事件订阅且恢复后隐藏入口`() {
        val app = RuntimeEnvironment.getApplication()
        val retryLabel = app.getString(UiR.string.common_action_retry)
        val failureLabel = app.getString(UiR.string.conv_failure_subscription)
        val retryTargets = mutableListOf<String?>()
        lateinit var reply: Messenger
        val bridge = Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.data.getString("command")) {
                "connect" -> reply = message.replyTo
                "retry" -> retryTargets += message.data.getString("target")
            }
            true
        })
        val context = object : ContextWrapper(app) {
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                connection.onServiceConnected(ComponentName(this, "TestBridge"), bridge.binder)
                return true
            }

            override fun unbindService(connection: ServiceConnection) = Unit
        }
        val client = AssistantBridgeClient(context)
        val controller = AssistantSessionUiController()
        val previews = AssistantLocalPreviews()
        val screenshot = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        val frozen = mutableStateOf<Bitmap?>(null)
        compose.setContent { AssistantSessionContent(client, controller, previews, frozenScreenshot = frozen) }
        compose.runOnIdle { client.connect() }
        compose.waitForIdle()

        fun publish(revision: Long, canRetry: Boolean, connected: Boolean = true) {
            val state = AssistantStateDto(revision = revision, connected = connected, sessionReady = true,
                sessionId = "session-a", activeThread = "thread-a", canRetryTimeline = canRetry)
            // 小帧也要保留重试标记，控件不依赖时间线正文随帧抵达。
            compose.runOnIdle { reply.send(requireNotNull(AssistantStateFrames.fallback("token", state, hasTimeline = true))) }
        }

        try {
            compose.onNodeWithText(retryLabel).assertDoesNotExist()
            publish(1L, canRetry = true)
            compose.onNodeWithText(failureLabel, substring = true).assertIsDisplayed()
            compose.onNodeWithText(retryLabel).assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(listOf("timeline"), retryTargets) }

            compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
            compose.onNodeWithTag(ASSISTANT_EXPANDED_PANEL_TAG).assertIsDisplayed()
            compose.onNodeWithText(retryLabel).assertIsDisplayed()

            compose.runOnIdle { frozen.value = screenshot }
            compose.onNodeWithTag(AssistantFrozenSceneTags.ROOT).assertIsDisplayed()
            compose.onNodeWithText(retryLabel).assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(listOf("timeline", "timeline"), retryTargets) }

            publish(2L, canRetry = true, connected = false)
            compose.onNodeWithText(retryLabel).assertDoesNotExist()
            publish(3L, canRetry = false)
            compose.onNodeWithText(retryLabel).assertDoesNotExist()
            compose.onNodeWithText(failureLabel, substring = true).assertDoesNotExist()
        } finally {
            compose.runOnIdle {
                frozen.value = null
                client.dispose()
                previews.close()
            }
        }
    }

    @Test
    fun `精简通信帧禁用本地编辑且仅在没有待同步草稿时允许上滑交接`() {
        val client = AssistantBridgeClient(RuntimeEnvironment.getApplication())
        @Suppress("UNCHECKED_CAST")
        val bridgeState = client.javaClass.getDeclaredField("current").apply { isAccessible = true }
            .get(client) as MutableStateFlow<AssistantState>
        val controller = AssistantSessionUiController()
        controller.dispatch(AssistantUiEvent.SessionShown)
        val previews = AssistantLocalPreviews()
        var handoffs = 0

        compose.setContent {
            AssistantSessionContent(
                client = client,
                controller = controller,
                previews = previews,
                onRequestHandoff = { handoffs++ },
            )
        }
        compose.runOnIdle {
            bridgeState.value = AssistantState(
                connected = true,
                sessionId = "session-a",
                activeThread = "thread-a",
                draft = "主进程完整草稿",
                draftReplayPending = true,
                bridgeComposerOmitted = true,
            )
        }
        compose.waitForIdle()

        fun swipeUp() {
            compose.onNodeWithTag(AssistantCompactBarTags.HANDLE).performTouchInput {
                val start = center
                swipe(start = start, end = Offset(start.x, start.y - 600f), durationMillis = 400)
            }
            compose.waitForIdle()
        }

        compose.onNodeWithTag(AssistantCompactBarTags.INPUT).assertIsNotEnabled()
        swipeUp()
        assertEquals(0, handoffs)

        compose.runOnIdle { bridgeState.value = bridgeState.value.copy(draftReplayPending = false) }
        compose.onNodeWithTag(AssistantCompactBarTags.INPUT).assertIsNotEnabled()
        swipeUp()
        assertEquals(1, handoffs)
        client.dispose()
        previews.close()
    }

    @Test
    fun tappingAddAttachmentReachesTheHost() {
        val adds = mutableListOf<AssistantAttachmentKind>()
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, 640.dp)) {
                    AssistantSessionRoot(
                        draft = "",
                        onDraftChange = {},
                        enabled = true,
                        isGenerating = false,
                        isStopping = false,
                        hasUnknownOutcome = false,
                        onSend = { true },
                        onStop = {},
                        onExit = {},
                        onAddAttachment = { adds += it },
                    )
                }
            }
        }

        // 「＋」只请求宿主展开附件来源卡片（卡片本身渲染在会话窗口内）。
        compose.onNodeWithContentDescription("添加附件").performClick()
        assertEquals(listOf(AssistantAttachmentKind.SHEET), adds)
    }

    // ---- 窗口高度回传 ----

    @Test
    fun measuredHeightIsReportedToTheHost() {
        val heights = mutableListOf<Int>()
        render(heights = heights)

        compose.waitForIdle()

        assertTrue("根节点应当回传一次测量高度", heights.isNotEmpty())
        assertTrue("窗口高度必须是正数，实际 $heights", heights.last() > 0)
    }

    @Test
    fun expandingTheConversationReportsANewTallerHeight() {
        val heights = mutableListOf<Int>()
        val controller = render(heights = heights)
        compose.waitForIdle()
        val compactHeight = heights.last()

        compose.runOnIdle {
            controller.dispatch(AssistantUiEvent.SendRequested(accepted = true))
        }
        compose.waitForIdle()
        val expandedHeight = heights.last()

        // 展开后窗口必须变高：会话框出现，窗口高度跟随测量而不是停在输入栏高度。
        assertTrue(
            "展开后高度应大于紧凑态，compact=$compactHeight expanded=$expandedHeight",
            expandedHeight > compactHeight,
        )
    }

    @Test
    fun composerTracksEachImeHeightOnceAndReturnsToTheNavigationBar() {
        lateinit var hostView: View
        var measuredHeight = 0
        val controller = AssistantSessionUiController()
        val screenshot = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        val previews = AssistantLocalPreviews()
        var frozen by mutableStateOf(false)
        compose.setContent {
            hostView = LocalView.current
            MaterialTheme {
                Box(Modifier.size(360.dp, 640.dp)) {
                    if (frozen) {
                        AssistantFrozenSelectionScene(
                            screenshot = screenshot,
                            previews = previews,
                            draft = "",
                            onDraftChange = {},
                            enabled = true,
                            isGenerating = false,
                            isStopping = false,
                            hasUnknownOutcome = false,
                            onSend = { true },
                            onStop = {},
                            controller = controller,
                        )
                    } else {
                        AssistantSessionRoot(
                            draft = "",
                            onDraftChange = {},
                            enabled = true,
                            isGenerating = false,
                            isStopping = false,
                            hasUnknownOutcome = false,
                            onSend = { true },
                            onStop = {},
                            onExit = {},
                            modifier = Modifier.align(Alignment.BottomCenter),
                            controller = controller,
                            onContentHeightChanged = { measuredHeight = it },
                        )
                    }
                }
            }
        }
        val navigationBarPx = 24
        fun dispatchIme(imeBottomPx: Int) {
            compose.runOnUiThread {
                hostView.dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, navigationBarPx))
                        .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, imeBottomPx))
                        .setVisible(WindowInsets.Type.ime(), imeBottomPx > 0)
                        .build(),
                )
            }
            compose.waitForIdle()
        }
        fun inputBottomPx(): Float = with(compose.density) {
            compose.onNodeWithTag(AssistantCompactBarTags.INPUT).getUnclippedBoundsInRoot().bottom.toPx()
        }

        // 较高键盘、换成较矮键盘、关闭后再次打开。紧凑态的测量高度也只计入一次留白。
        fun checkImeTravel(checkMeasuredHeight: Boolean = false) {
            dispatchIme(0)
            val bottomWithoutIme = inputBottomPx()
            val heightWithoutIme = measuredHeight
            for (imeBottomPx in listOf(540, 320, 0, 480, 0)) {
                dispatchIme(imeBottomPx)
                val expectedLiftPx = (imeBottomPx - navigationBarPx).coerceAtLeast(0)
                assertEquals(expectedLiftPx.toFloat(), bottomWithoutIme - inputBottomPx(), 1f)
                if (checkMeasuredHeight) assertEquals(heightWithoutIme + expectedLiftPx, measuredHeight)
            }
        }

        checkImeTravel(checkMeasuredHeight = true)
        val compactBottomWithoutIme = inputBottomPx()
        compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
        checkImeTravel()
        compose.runOnIdle { frozen = true }
        checkImeTravel()
        // 键盘仍显示时退出全屏，普通会话立即按当前键盘高度贴底。
        val imeBottomPx = 480
        dispatchIme(imeBottomPx)
        compose.runOnIdle {
            frozen = false
            controller.dispatch(AssistantUiEvent.SessionShown)
        }
        assertEquals(compactBottomWithoutIme - (imeBottomPx - navigationBarPx), inputBottomPx(), 1f)
    }

    @Test
    fun heightIsReportedForEveryMeasurementNotOnlyTheFirst() {
        val heights = mutableListOf<Int>()
        var draft by mutableStateOf("")
        val controller = AssistantSessionUiController()
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        AssistantSessionRoot(
                            draft = draft,
                            onDraftChange = {},
                            enabled = true,
                            isGenerating = false,
                            isStopping = false,
                            hasUnknownOutcome = false,
                            onSend = { true },
                            onStop = {},
                            onExit = {},
                            controller = controller,
                            onContentHeightChanged = { heights += it },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        val first = heights.size

        // 输入栏随草稿增高：这一步会重新测量，高度必须再次回传，而不是只在首帧上报。
        compose.runOnIdle { draft = List(4) { "第${it + 1}行" }.joinToString("\n") }
        compose.waitForIdle()

        assertTrue("首次测量应当上报", first > 0)
        assertTrue("后续测量也应当上报，实际次数 ${heights.size}（首次 $first）", heights.size > first)
    }

    @Test
    fun `浮窗展开后历史过程卡静态呈现且新实时过程卡逐帧展开`() {
        val historyStep = NativeExecutionStep("s-hist-root", "ev-h", "grep_code", "foo", "hit", NativeExecutionStatus.COMPLETED, 1L)
        val liveStep = NativeExecutionStep("s-live-root", "ev-l", "read_file", "bar.kt", null, NativeExecutionStatus.RUNNING, 1L)
        var timeline by mutableStateOf(
            listOf(
                TimelineEntry(
                    key = "a-turn",
                    sender = "assistant",
                    text = "",
                    isUser = false,
                    timestamp = 2L,
                    pendingAcceptance = false,
                    batchGroupId = null,
                    generationId = "g-turn",
                    executionSteps = listOf(historyStep),
                    presentation = StreamPresentationMetadata(
                        origin = StreamPresentationOrigin.SNAPSHOT,
                        revision = 1L,
                        toolOrigins = mapOf(historyStep.stepId to StreamPresentationOrigin.SNAPSHOT),
                    ),
                ),
            ),
        )
        var generation by mutableStateOf(GenerationState.IDLE)
        val controller = AssistantSessionUiController()

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        AssistantSessionRoot(
                            draft = "",
                            onDraftChange = {},
                            enabled = true,
                            isGenerating = generation == GenerationState.RUNNING,
                            isStopping = false,
                            hasUnknownOutcome = false,
                            onSend = { true },
                            onStop = {},
                            onExit = {},
                            timeline = timeline,
                            threadId = "assistant-thread-reveal",
                            generation = generation,
                            controller = controller,
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle {
            controller.dispatch(AssistantUiEvent.SendRequested(accepted = true))
        }
        compose.waitForIdle()
        val historyCard = compose.onNodeWithTag("turn-process-summary:a-turn")
        historyCard.assertIsDisplayed()
        compose.onNodeWithText("[grep_code]").assertDoesNotExist()
        val historyHeight = historyCard.fetchSemanticsNode().boundsInRoot.height

        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            timeline += timeline.single().copy(
                key = "live-turn",
                timestamp = 3L,
                isStreaming = true,
                generationId = "g-live",
                executionGenerationState = GenerationState.RUNNING,
                executionSteps = listOf(liveStep),
                presentation = StreamPresentationMetadata(
                    origin = StreamPresentationOrigin.LIVE,
                    revision = 1L,
                    toolOrigins = mapOf(liveStep.stepId to StreamPresentationOrigin.LIVE),
                ),
            )
            generation = GenerationState.RUNNING
        }
        val liveCardTag = "turn-process-summary:live-turn"
        // 每帧重新查询卡片。首次查询可能早于新卡片挂载，查询对象会保留首次匹配的节点。
        val heights = List(16) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertEquals(historyHeight, historyCard.fetchSemanticsNode().boundsInRoot.height, 1f)
            compose.onAllNodesWithTag(liveCardTag).fetchSemanticsNodes().singleOrNull()?.boundsInRoot?.height ?: 0f
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        val liveCard = compose.onNodeWithTag(liveCardTag)
        liveCard.assertIsDisplayed()
        val fullHeight = liveCard.fetchSemanticsNode().boundsInRoot.height
        val intermediateHeights = heights.filter { it > 0f && it < fullHeight }.distinct()
        assertTrue("实时过程卡应逐帧展开，逐帧高度=$heights，最终高度=$fullHeight", intermediateHeights.size > 1)

        compose.onNodeWithText("[read_file]").assertDoesNotExist()
        liveCard.performClick()
        compose.onNodeWithText("bar.kt").assertDoesNotExist()
        compose.onNodeWithText("[read_file]").performClick()
        compose.onNodeWithText("bar.kt").assertIsDisplayed()
    }

    @Test
    fun expandedConversationOpensFileDiffInSameWindowOverlayWithoutModalBottomSheet() {
        val controller = render(
            timeline = listOf(assistantTurnEntryWithStepFileChange("gen-assistant-diff", "src/Demo.kt")),
            onSend = { true },
        )
        compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
        compose.waitForIdle()
        compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(0)).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(FileDiffSheetTags.OVERLAY_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(FileDiffSheetTags.MODAL_SHEET).assertDoesNotExist()
        compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains("src/Demo.kt")
    }

    @Test
    fun authoritativeTurnFileChangesFromAssistantStateRendersCardAndOpensOverlayWithoutStepChanges() {
        val state = AssistantState(
            connected = true,
            sessionId = "session-diff",
            activeThread = "thread-diff",
            generation = AssistantGeneration.IDLE,
            timeline = listOf(assistantTurnEntryWithoutStepFiles("gen-auth-only", "已通过轮次权威补丁修改文件。")),
            turnFileChangesByGeneration = mapOf("gen-auth-only" to assistantAuthoritativeTurnSummary("src/Authoritative.kt")),
        )
        withRenderedAssistantSessionContent(compose, state) {
            compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertIsDisplayed()
            compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(0)).performClick()
            compose.waitForIdle()
            compose.onNodeWithTag(FileDiffSheetTags.OVERLAY_SHEET).assertIsDisplayed()
            compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains("src/Authoritative.kt")
        }
    }

    @Test
    fun explicitEmptyAuthoritativeTurnDiffSuppressesStepDerivedFileChangesCard() {
        val emptyAuthoritative = TurnFileChangeSummary(emptyList(), 0, 0, authoritativeTurnDiff = true)
        val state = AssistantState(
            connected = true,
            sessionId = "session-empty-diff",
            activeThread = "thread-empty-diff",
            generation = AssistantGeneration.IDLE,
            timeline = listOf(assistantTurnEntryWithStepFileChange("gen-auth-empty", "src/StaleStep.kt")),
            turnFileChangesByGeneration = mapOf("gen-auth-empty" to emptyAuthoritative),
        )
        withRenderedAssistantSessionContent(compose, state) {
            compose.onNodeWithText("已修改 src/StaleStep.kt。").assertIsDisplayed()
            compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertDoesNotExist()
        }
    }

    @Test
    fun pureDiffTurnWithoutAssistantTextOrToolsRendersCardAndOpensOverlay() {
        assertAssistantPureDiffTurnOpensOverlayWithoutEmptyBubble(compose, "gen-pure-assistant", "src/PureDiffOnly.kt")
    }
}
