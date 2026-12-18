package com.openandroidintelligence.assistant

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantStateFrames
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.workbench.FileDiffSheetTags
import com.openandroidintelligence.conversation.workbench.TurnFileChangesCardTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.flow.MutableStateFlow
import com.openandroidintelligence.ui.resources.R as UiR

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantSessionHandoffUiTest : AssistantSessionRootCases() {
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
        val service = RetryBridge()
        val client = AssistantBridgeClient(service.context)
        val controller = AssistantSessionUiController()
        val previews = AssistantLocalPreviews()
        val screenshot = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        val frozen = mutableStateOf<Bitmap?>(null)
        compose.setContent { AssistantSessionContent(client, controller, previews, frozenScreenshot = frozen) }
        compose.runOnIdle { client.connect() }
        compose.waitForIdle()
        try {
            compose.onNodeWithText(retryLabel).assertDoesNotExist()
            service.publish(1L, canRetry = true)
            compose.onNodeWithText(failureLabel, substring = true).assertIsDisplayed()
            compose.onNodeWithText(retryLabel).assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(listOf("timeline"), service.retryTargets) }

            compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
            compose.onNodeWithTag(ASSISTANT_EXPANDED_PANEL_TAG).assertIsDisplayed()
            compose.onNodeWithText(retryLabel).assertIsDisplayed()

            compose.runOnIdle { frozen.value = screenshot }
            compose.onNodeWithTag(AssistantFrozenSceneTags.ROOT).assertIsDisplayed()
            compose.onNodeWithText(retryLabel).assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(listOf("timeline", "timeline"), service.retryTargets) }

            service.publish(2L, canRetry = true, connected = false)
            compose.onNodeWithText(retryLabel).assertDoesNotExist()
            service.publish(3L, canRetry = false)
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

    private inner class RetryBridge {
        val retryTargets = mutableListOf<String?>()
        lateinit var reply: Messenger
        val bridge = Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.data.getString("command")) {
                "connect" -> reply = message.replyTo
                "retry" -> retryTargets += message.data.getString("target")
            }
            true
        })
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                connection.onServiceConnected(ComponentName(this, "TestBridge"), bridge.binder)
                return true
            }

            override fun unbindService(connection: ServiceConnection) = Unit
        }
        fun publish(revision: Long, canRetry: Boolean, connected: Boolean = true) {
            val state = AssistantStateDto(revision = revision, connected = connected, sessionReady = true,
                sessionId = "session-a", activeThread = "thread-a", canRetryTimeline = canRetry)
            // 小帧也要保留重试标记，控件不依赖时间线正文随帧抵达。
            compose.runOnIdle { reply.send(requireNotNull(AssistantStateFrames.fallback("token", state, hasTimeline = true))) }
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
