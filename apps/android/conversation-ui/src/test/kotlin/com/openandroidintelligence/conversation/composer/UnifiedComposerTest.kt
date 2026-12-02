package com.openandroidintelligence.conversation.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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

    @Test fun compactStateAlignsControlsInSingleRowAndExpandsToTwoTiersOnFocusWithoutLosingFocus() {
        var draft by mutableStateOf("")
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    Box(Modifier.width(360.dp)) {
                        UnifiedComposer(
                            state = UnifiedComposerState(
                                draft = draft,
                                canSend = draft.isNotBlank(),
                                modelSelector = ComposerModelSelectorState(
                                    currentModelLabel = "GPT-5",
                                    models = listOf(ComposerModelOption("gpt-5", "GPT-5")),
                                    currentEffortLabel = "高",
                                    efforts = listOf(ComposerEffortOption("high", "高")),
                                    onSelectModel = {},
                                    onSelectEffort = {},
                                ),
                            ),
                            callbacks = UnifiedComposerCallbacks(
                                onDraftChange = { draft = it },
                                onSend = {},
                                onStop = {},
                                onAttachClick = {},
                                onVoiceClick = {},
                            ),
                        )
                    }
                }
            }
        }

        // 紧凑单行态：输入区与「+」在同一行，模型/思考强度胶囊暂不展开
        val compactAttach = compose.onNodeWithTag("chat-composer-attach").getUnclippedBoundsInRoot()
        val compactInput = compose.onNodeWithTag("chat-composer-input").getUnclippedBoundsInRoot()
        val compactPrimary = compose.onNodeWithContentDescription("语音输入").getUnclippedBoundsInRoot()
        assertTrue("紧凑态输入框应位于 + 右侧", compactInput.left >= compactAttach.right - 1.dp)
        assertTrue("紧凑态主按钮应位于输入框右侧", compactPrimary.left >= compactInput.right - 1.dp)
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).assertDoesNotExist()
        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertDoesNotExist()

        // 点击输入框获焦：平滑展开为上下两层一体态，且焦点不得丢失
        compose.onNodeWithTag("chat-composer-input").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("chat-composer-input").assertIsFocused()

        val expandedInput = compose.onNodeWithTag("chat-composer-input").getUnclippedBoundsInRoot()
        val expandedAttach = compose.onNodeWithTag("chat-composer-attach").getUnclippedBoundsInRoot()
        assertTrue(
            "展开态输入区应位于下层工具栏上方：inputBottom=${expandedInput.bottom}, attachTop=${expandedAttach.top}",
            expandedInput.bottom <= expandedAttach.top + 1.dp,
        )
        assertTrue(
            "展开态输入区应独占更宽的全宽行：compact=${compactInput.width}, expanded=${expandedInput.width}",
            expandedInput.width > compactInput.width,
        )
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).assertIsDisplayed()
        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertIsDisplayed()

        // 继续输入文字后主按钮自动切为发送态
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

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    Box(Modifier.width(360.dp)) {
                        UnifiedComposer(
                            state = UnifiedComposerState(
                                draft = "测试",
                                canSend = true,
                                modelSelector = ComposerModelSelectorState(
                                    currentModelLabel = "Sonnet",
                                    models = listOf(
                                        ComposerModelOption("sonnet", "Sonnet"),
                                        ComposerModelOption("opus", "Opus"),
                                    ),
                                    currentEffortLabel = "中",
                                    efforts = efforts,
                                    busy = busy,
                                    onSelectModel = { selectedModels += it },
                                    onSelectEffort = { selectedEfforts += it },
                                ),
                            ),
                            callbacks = UnifiedComposerCallbacks(
                                onDraftChange = {},
                                onSend = {},
                                onStop = {},
                                onAttachClick = {},
                                onVoiceClick = {},
                            ),
                        )
                    }
                }
            }
        }

        // 无思考强度能力时不渲染思考强度胶囊
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).assertIsDisplayed()
        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertDoesNotExist()

        // 弹出模型菜单并选择
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Opus").assertIsDisplayed().performClick()
        assertEquals(listOf("opus"), selectedModels)

        // 开启思考强度能力后动态出现并可选
        compose.runOnIdle {
            efforts = listOf(
                ComposerEffortOption("medium", "中"),
                ComposerEffortOption("high", "高"),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("高").assertIsDisplayed().performClick()
        assertEquals(listOf("high"), selectedEfforts)

        // busy 态禁用两个选择器
        compose.runOnIdle { busy = true }
        compose.waitForIdle()
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).assertIsNotEnabled()
        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertIsNotEnabled()
    }

    @Test fun singleDynamicPrimaryActionFollowsStopSendVoiceStateMachine() {
        assertEquals(
            UnifiedComposerPrimaryMode.VOICE,
            resolveUnifiedPrimaryActionMode(GenerationState.IDLE, hasPendingInput = false, supportsBusyDelivery = true),
        )
        assertEquals(
            UnifiedComposerPrimaryMode.SEND,
            resolveUnifiedPrimaryActionMode(GenerationState.IDLE, hasPendingInput = true, supportsBusyDelivery = true),
        )
        assertEquals(
            UnifiedComposerPrimaryMode.STOP,
            resolveUnifiedPrimaryActionMode(GenerationState.RUNNING, hasPendingInput = false, supportsBusyDelivery = true),
        )
        assertEquals(
            UnifiedComposerPrimaryMode.SEND,
            resolveUnifiedPrimaryActionMode(GenerationState.RUNNING, hasPendingInput = true, supportsBusyDelivery = true),
        )
        assertEquals(
            UnifiedComposerPrimaryMode.STOP,
            resolveUnifiedPrimaryActionMode(GenerationState.RUNNING, hasPendingInput = true, supportsBusyDelivery = false),
        )
        assertEquals(
            UnifiedComposerPrimaryMode.STOP,
            resolveUnifiedPrimaryActionMode(GenerationState.CANCEL_REQUESTED, hasPendingInput = true, supportsBusyDelivery = true),
        )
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
                        state = UnifiedComposerState(
                            draft = "",
                            recording = ActiveVoiceRecording(elapsedMs = 4_000L, level = 0.5f),
                        ),
                        callbacks = UnifiedComposerCallbacks(
                            onDraftChange = {},
                            onSend = {},
                            onStop = {},
                            onAttachClick = { attachClicks++ },
                            onVoiceClick = {},
                            onCancelRecording = { cancels++ },
                            onFinishRecording = { finishes++ },
                        ),
                        appearance = UnifiedComposerAppearance(
                            keepAttachDuringRecording = keepAttach,
                        ),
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
}
