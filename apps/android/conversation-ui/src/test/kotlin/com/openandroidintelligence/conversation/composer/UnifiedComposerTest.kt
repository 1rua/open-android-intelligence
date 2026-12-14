package com.openandroidintelligence.conversation.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UnifiedComposerTest {
    @get:Rule val compose = createComposeRule()

    private fun mountComposer(
        stateProvider: () -> UnifiedComposerState,
        callbacks: UnifiedComposerCallbacks = defaultCallbacks(),
        appearance: UnifiedComposerAppearance = UnifiedComposerAppearance(),
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    Box(Modifier.width(360.dp)) {
                        UnifiedComposer(state = stateProvider(), callbacks = callbacks, appearance = appearance)
                    }
                }
            }
        }
    }

    private fun defaultCallbacks(
        onDraftChange: (String) -> Unit = {},
        onAttachClick: () -> Unit = {},
        onCancelRecording: () -> Unit = {},
        onFinishRecording: () -> Unit = {},
    ) = UnifiedComposerCallbacks(
        onDraftChange = onDraftChange,
        onSend = {},
        onStop = {},
        onAttachClick = onAttachClick,
        onVoiceClick = {},
        onCancelRecording = onCancelRecording,
        onFinishRecording = onFinishRecording,
    )

    @Test fun compactStateAlignsControlsInSingleRowAndExpandsToTwoTiersOnFocusWithoutLosingFocus() {
        var draft by mutableStateOf("")
        val selector = ComposerModelSelectorState(
            currentModelLabel = "GPT-5",
            models = listOf(ComposerModelOption("gpt-5", "GPT-5")),
            currentEffortLabel = "高",
            efforts = listOf(ComposerEffortOption("high", "高")),
            onSelectModel = {},
            onSelectEffort = {},
        )
        mountComposer(
            stateProvider = { UnifiedComposerState(draft = draft, canSend = draft.isNotBlank(), modelSelector = selector) },
            callbacks = defaultCallbacks(onDraftChange = { draft = it }),
        )

        val compactAttach = compose.onNodeWithTag("chat-composer-attach").getUnclippedBoundsInRoot()
        val compactInput = compose.onNodeWithTag("chat-composer-input")
            .assertHeightIsAtLeast(TextFieldDefaults.MinHeight).getUnclippedBoundsInRoot()
        val compactPrimary = compose.onNodeWithContentDescription("语音输入").getUnclippedBoundsInRoot()
        assertTrue("紧凑态输入框应位于 + 右侧", compactInput.left >= compactAttach.right - 1.dp)
        assertTrue("紧凑态主按钮应位于输入框右侧", compactPrimary.left >= compactInput.right - 1.dp)
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).assertDoesNotExist()

        compose.onNodeWithTag("chat-composer-input").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("chat-composer-input").assertIsFocused()

        val expandedInput = compose.onNodeWithTag("chat-composer-input").getUnclippedBoundsInRoot()
        val expandedAttach = compose.onNodeWithTag("chat-composer-attach").getUnclippedBoundsInRoot()
        assertTrue("展开态输入区应位于下层工具栏上方", expandedInput.bottom <= expandedAttach.top + 1.dp)
        assertTrue("展开态输入区应独占更宽的全宽行", expandedInput.width > compactInput.width)
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).assertIsDisplayed()
        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertIsDisplayed()

        compose.onNodeWithTag("chat-composer-input").performTextInput("你好")
        compose.waitForIdle()
        assertEquals("你好", draft)
        compose.onNodeWithContentDescription("发送").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription("语音输入").assertDoesNotExist()
    }

    @Test fun modelAndEffortSelectorsRespectNonEmptyCapabilitiesAndInvokeCallbacks() {
        val selectedModels = mutableListOf<String>()
        val selectedEfforts = mutableListOf<String>()
        var efforts by mutableStateOf<List<ComposerEffortOption>>(emptyList())
        var busy by mutableStateOf(false)
        mountComposer(
            stateProvider = {
                UnifiedComposerState(
                    draft = "测试",
                    canSend = true,
                    modelSelector = ComposerModelSelectorState(
                        currentModelLabel = "Sonnet",
                        models = listOf(ComposerModelOption("sonnet", "Sonnet"), ComposerModelOption("opus", "Opus")),
                        currentEffortLabel = "中",
                        efforts = efforts,
                        busy = busy,
                        onSelectModel = { selectedModels += it },
                        onSelectEffort = { selectedEfforts += it },
                    ),
                )
            },
        )

        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertDoesNotExist()
        compose.waitForIdle()
        compose.onNodeWithText("Opus").assertIsDisplayed().performClick()
        assertEquals(listOf("opus"), selectedModels)

        compose.runOnIdle { efforts = listOf(ComposerEffortOption("medium", "中"), ComposerEffortOption("high", "高")) }
        compose.waitForIdle()
        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("高").assertIsDisplayed().performClick()
        assertEquals(listOf("high"), selectedEfforts)

        compose.runOnIdle { busy = true }
        compose.waitForIdle()
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).assertIsNotEnabled()
        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertIsNotEnabled()
    }

    @Test fun singleDynamicPrimaryActionFollowsStopSendVoiceStateMachine() {
        assertEquals(UnifiedComposerPrimaryMode.VOICE, resolveUnifiedPrimaryActionMode(GenerationState.IDLE, false, true))
        assertEquals(UnifiedComposerPrimaryMode.SEND, resolveUnifiedPrimaryActionMode(GenerationState.IDLE, true, true))
        assertEquals(UnifiedComposerPrimaryMode.STOP, resolveUnifiedPrimaryActionMode(GenerationState.RUNNING, false, true))
        assertEquals(UnifiedComposerPrimaryMode.SEND, resolveUnifiedPrimaryActionMode(GenerationState.RUNNING, true, true))
        assertEquals(UnifiedComposerPrimaryMode.STOP, resolveUnifiedPrimaryActionMode(GenerationState.RUNNING, true, false))
        assertEquals(UnifiedComposerPrimaryMode.STOP, resolveUnifiedPrimaryActionMode(GenerationState.CANCEL_REQUESTED, true, true))
    }

    @Test fun recordingModeHonorsKeepAttachDuringRecordingAndDecouplesAttachCallback() {
        var keepAttach by mutableStateOf(true)
        var attachClicks = 0
        var cancels = 0
        var finishes = 0
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    UnifiedComposer(
                        state = UnifiedComposerState(draft = "", recording = ActiveVoiceRecording(4_000L, 0.5f)),
                        callbacks = defaultCallbacks(
                            onAttachClick = { attachClicks++ },
                            onCancelRecording = { cancels++ },
                            onFinishRecording = { finishes++ },
                        ),
                        appearance = UnifiedComposerAppearance(keepAttachDuringRecording = keepAttach),
                    )
                }
            }
        }

        compose.onNodeWithContentDescription("添加附件").assertIsDisplayed().performClick()
        assertEquals(1, attachClicks)
        compose.onNodeWithContentDescription("取消录音").assertIsDisplayed().performClick()
        assertEquals(1, cancels)
        compose.onNodeWithContentDescription("发送语音").assertIsDisplayed().performClick()
        assertEquals(1, finishes)

        compose.runOnIdle { keepAttach = false }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("添加附件").assertDoesNotExist()
        compose.onNodeWithContentDescription("正在录音").assertIsDisplayed()
    }

    @Test fun topSlotRendersOutsideCardWhileCardTopSlotRendersInsideCardAboveInput() {
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    Box(Modifier.width(360.dp)) {
                        UnifiedComposer(
                            state = UnifiedComposerState(draft = "", hasAttachments = true),
                            callbacks = defaultCallbacks(),
                            topSlot = { Text("外置槽位", modifier = Modifier.height(24.dp).testTag("outer_top_slot")) },
                            cardTopSlot = { Text("卡片内槽位", modifier = Modifier.height(24.dp).testTag("inner_card_top_slot")) },
                        )
                    }
                }
            }
        }

        val outerTop = compose.onNodeWithTag("outer_top_slot").getUnclippedBoundsInRoot()
        val container = compose.onNodeWithTag(UnifiedComposerTags.CONTAINER).getUnclippedBoundsInRoot()
        val innerTop = compose.onNodeWithTag("inner_card_top_slot").getUnclippedBoundsInRoot()
        val input = compose.onNodeWithTag("chat-composer-input").getUnclippedBoundsInRoot()

        assertTrue("topSlot 应保持在输入卡片外侧上方", outerTop.bottom <= container.top + 1.dp)
        assertTrue("cardTopSlot 应位于输入卡片容器内部", innerTop.top >= container.top - 1.dp)
        assertTrue("cardTopSlot 应位于输入框上方", innerTop.bottom <= input.top + 1.dp)
        assertTrue("cardTopSlot 不得超出卡片容器底缘", innerTop.bottom <= container.bottom + 1.dp)
    }
}
