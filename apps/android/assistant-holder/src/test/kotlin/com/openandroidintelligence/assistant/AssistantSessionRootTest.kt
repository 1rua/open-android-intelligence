package com.openandroidintelligence.assistant

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.assistant.AssistantReadingBinding
import com.openandroidintelligence.conversation.assistant.AssistantReadingState
import com.openandroidintelligence.conversation.assistant.AssistantReadingTarget
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionOption
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.ReplyReadingMark
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.workbench.AgentQuestionActionHandler
import com.openandroidintelligence.conversation.workbench.ApprovalCardTags
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import com.openandroidintelligence.ui.resources.R as UiR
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
class AssistantSessionRootTest : AssistantSessionRootCases() {
    @Test fun `只看过提问时重新打开助理会继续显示后来收到的首个答复`() {
        val target = AssistantReadingTarget("assistant-session", "same-thread", 4)
        val question = userEntry("question", "请说明这个结果")
        val body = "答".repeat(500)
        val reply = userEntry("answer", body).copy(
            sender = "assistant", isUser = false, generationId = "turn",
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.SNAPSHOT, 1),
        )
        var saved: ConversationReadingProgress? = null
        var mounted by mutableStateOf(true)
        var timeline by mutableStateOf(listOf(question))
        val controller = AssistantSessionUiController(AssistantUiState.Visible(surface = AssistantSurfaceState.EXPANDED_CONVERSATION))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            if (mounted) {
                ReadingAssistant(controller, target, timeline, AssistantReadingState(4, saved, emptyConversation = timeline.size == 1)) {
                    saved = it
                }
            }
        }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithText(question.text).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(ConversationReadingProgress(emptyList()), saved)
            mounted = false
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag(AssistantSessionRootTags.ROOT).fetchSemanticsNodes().isEmpty()
        }
        compose.runOnIdle {
            timeline = listOf(question, reply)
            mounted = true
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithText("答", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(body, useUnmergedTree = true).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(5_000)
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithText(body, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithText(body, useUnmergedTree = true).assertCountEquals(1)
    }

    @Test fun `阅读位置加载完成时助理直接显示已收到的实时正文`() {
        val target = AssistantReadingTarget("assistant-session", "same-thread", 4)
        val firstWords = "已收到的实时文字"
        val body = firstWords.repeat(60)
        val reply = userEntry("answer", body).copy(
            sender = "assistant", isUser = false, isStreaming = true, generationId = "turn",
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 1),
        )
        var reading by mutableStateOf(AssistantReadingState(4, loading = true))
        val controller = AssistantSessionUiController(AssistantUiState.Visible(surface = AssistantSurfaceState.EXPANDED_CONVERSATION))
        compose.mainClock.autoAdvance = false
        compose.setContent { ReadingAssistant(controller, target, listOf(reply), reading) {} }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(UiR.string.common_status_loading_title)).assertIsDisplayed()
        compose.runOnIdle { reading = reading.copy(loading = false) }
        // 等待实际排版。首次看到任何正文时就应该已经是完整基线。
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithText(firstWords, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithText(body, useUnmergedTree = true).assertCountEquals(1)
    }

    @Composable
    private fun ReadingAssistant(
        controller: AssistantSessionUiController,
        target: AssistantReadingTarget,
        timeline: List<TimelineEntry>,
        reading: AssistantReadingState,
        save: (ConversationReadingProgress) -> Unit,
    ) {
        MaterialTheme {
            Box(Modifier.size(360.dp, 640.dp)) {
                AssistantSessionRoot(
                    draft = "", onDraftChange = {}, enabled = true, isGenerating = false, isStopping = false,
                    hasUnknownOutcome = false, onSend = { true }, onStop = {}, onExit = {}, controller = controller,
                    timeline = timeline, threadId = target.conversationId, sessionId = target.sessionId, resetOnEntry = false,
                    reading = AssistantReadingBinding(target, reading) { progress, _ -> save(progress) },
                )
            }
        }
    }

    @Test fun `重新挂载助理从主界面已读位置继续展示并回传新进度`() =
        verifyReplyRemount(StreamPresentationOrigin.SNAPSHOT)

    @Test fun `紧凑态预取实时正文仍从共享进度继续展示`() =
        verifyReplyRemount(StreamPresentationOrigin.LIVE)

    private fun verifyReplyRemount(origin: StreamPresentationOrigin) {
        val text = "字".repeat(500)
        val target = AssistantReadingTarget("assistant-session", "same-thread", 4)
        var saved = ConversationReadingProgress(listOf(
            ReplyReadingMark("reply-a", "turn-a", null, 100, "ZAuR5sV0z7JRR7B37/Sf/vRovY9nlz2acuzaudTzd0g=", revision = 1),
        ))
        var mounted by mutableStateOf(true)
        val controller = AssistantSessionUiController(AssistantUiState.Visible(surface = AssistantSurfaceState.EXPANDED_CONVERSATION))
        val reply = userEntry("reply-a", text).copy(
            sender = "assistant", isUser = false, generationId = "turn-a",
            presentation = StreamPresentationMetadata(origin, 2),
        )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            if (mounted) {
                ReadingAssistant(controller, target, listOf(reply), AssistantReadingState(4, saved)) { saved = it }
            }
        }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
        compose.onNodeWithText("字".repeat(100), substring = true, useUnmergedTree = true).assertExists()
        compose.onNodeWithText(text, useUnmergedTree = true).assertDoesNotExist()
        // 逐帧等待真正上屏的进度，避免把指定时间内的字符速度写死。
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.mainClock.advanceTimeByFrame()
            saved.marks.single().offset > 100
        }
        val displayed = saved.marks.single().offset
        assertTrue("助手必须把实际新位置回传，当前 $displayed", displayed in 101..499)
        compose.runOnIdle { mounted = false }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithTag(AssistantSessionRootTags.ROOT).assertDoesNotExist()
        val resumed = saved.marks.single().offset
        compose.runOnIdle { mounted = true }
        // 文字排版可在后台完成，等待新组合真正显示已保存的前缀。
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithText("字".repeat(resumed), substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(text, useUnmergedTree = true).assertDoesNotExist()
    }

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
        publishAcceptedReply(bridgeState)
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

    private fun publishAcceptedReply(bridgeState: MutableStateFlow<AssistantState>) {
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
}

abstract class AssistantSessionRootCases {
    @get:Rule val compose = createComposeRule()

    internal fun userEntry(id: String, text: String) = assistantUserEntry(id, text)

    internal fun approvalEntry(): TimelineEntry = assistantApprovalEntry()

    internal fun render(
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
}
