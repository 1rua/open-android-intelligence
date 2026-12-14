package com.openandroidintelligence.conversation.composer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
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
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.core.graphics.ColorUtils
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.theme.ThemePalette
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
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

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h720dp-mdpi")
    fun emptyDraftHintIsReadableAgainstTheComposerInEveryPreset() {
        var palette by mutableStateOf(ThemePalette.EMBER)
        var dark by mutableStateOf(false)
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            OpenAndroidIntelligenceTheme(darkTheme = dark, dynamicColor = false, palette = palette, reduceMotion = true) {
                UnifiedComposer(
                    state = UnifiedComposerState(draft = ""),
                    callbacks = defaultCallbacks(),
                    appearance = UnifiedComposerAppearance(applyWindowInsets = false),
                )
            }
        }
        val failures = mutableListOf<String>()
        for (preset in ThemePalette.entries) {
            for (night in listOf(false, true)) {
                compose.runOnIdle { palette = preset; dark = night }
                val layouts = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText(view.context.getString(UiR.string.conv_composer_hint), useUnmergedTree = true)
                    .assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                // 读取文字实际排版颜色与输入区右缘留白像素，包含文字透明度和宿主底色。
                val foreground = layouts.single().layoutInput.style.color.toArgb()
                val bounds = compose.onNodeWithTag("chat-composer-input").fetchSemanticsNode().boundsInRoot
                val background = compose.runOnIdle {
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(bitmap))
                    bitmap.getPixel(bounds.right.toInt() - 2, bounds.center.y.toInt())
                }
                val contrast = ColorUtils.calculateContrast(foreground, background)
                if (contrast < 4.5) failures += "$preset 深色=$night 对比度=$contrast"
            }
        }
        assertTrue("输入提示对比度至少 4.5，未通过的配色为 $failures", failures.isEmpty())
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun composerKeepsOneRoundedSurfaceAndOutlinesTheWholeCardOnFocus() {
        val scheme = lightColorScheme()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(true)) {
                MaterialTheme(colorScheme = scheme) {
                    UnifiedComposer(
                        state = UnifiedComposerState(draft = "", placeholder = "输入消息"),
                        callbacks = defaultCallbacks(),
                        appearance = UnifiedComposerAppearance(applyWindowInsets = false),
                    )
                }
            }
        }
        val card = compose.onNodeWithTag(UnifiedComposerTags.CONTAINER)
        val field = compose.onNodeWithTag("chat-composer-input")
        fun snapshot(): Bitmap {
            val size = card.fetchSemanticsNode().size
            return compose.runOnIdle {
                Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
        }
        fun checkField(pixels: Bitmap) {
            val bounds = field.fetchSemanticsNode().boundsInRoot
            val x = bounds.right.toInt() - 8
            assertEquals("输入框与卡片共用底色", scheme.surfaceContainer.toArgb(), pixels.getPixel(x, bounds.center.y.toInt()))
            assertEquals("输入框底边不再单独描线", scheme.surfaceContainer.toArgb(), pixels.getPixel(x, bounds.bottom.toInt() - 1))
        }
        val initial = snapshot()
        checkField(initial)
        assertEquals("附件保留次级中性色", scheme.surfaceContainerHigh.toArgb(), initial.getPixel(16, 32))
        assertEquals("麦克风保留高一层的中性色", scheme.surfaceContainerHighest.toArgb(), initial.getPixel(312, 32))
        card.assertHeightIsEqualTo(64.dp)
        field.assertHeightIsEqualTo(48.dp)
        assertTrue("20dp 圆角外不能有卡片底色", initial.getPixel(3, 3) != scheme.surfaceContainer.toArgb())
        field.performClick().assertIsFocused()
        val focused = snapshot()
        checkField(focused)
        assertEquals("聚焦描边覆盖整个卡片", scheme.primary.toArgb(), focused.getPixel(focused.width / 2, 0))
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun expandingAndCollapsingKeepsTheActionsAnchoredAndTheEditorVisible() {
        val expanded = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(360.dp).height(300.dp), contentAlignment = Alignment.BottomStart) {
                    UnifiedComposer(
                        state = UnifiedComposerState(draft = "", forceExpanded = expanded.value),
                        callbacks = defaultCallbacks(),
                        appearance = UnifiedComposerAppearance(applyWindowInsets = false),
                    )
                }
            }
        }
        val card = compose.onNodeWithTag(UnifiedComposerTags.CONTAINER)
        val attachment = compose.onNodeWithTag("chat-composer-attach")
        val voice = compose.onNodeWithTag("chat-composer-voice")
        val input = compose.onNodeWithTag("chat-composer-input")
        val attachResting = attachment.fetchSemanticsNode().boundsInRoot
        val voiceResting = voice.fetchSemanticsNode().boundsInRoot
        val initialLeft = input.fetchSemanticsNode().boundsInRoot.left
        compose.mainClock.autoAdvance = false
        for (target in listOf(true, false)) {
            compose.runOnIdle { expanded.value = target }
            var previousHeight = card.fetchSemanticsNode().boundsInRoot.height
            var moved = false
            repeat(40) { frame ->
                compose.mainClock.advanceTimeByFrame()
                val height = card.fetchSemanticsNode().boundsInRoot.height
                val field = input.fetchSemanticsNode().boundsInRoot
                assertEquals("第 $frame 帧附件按钮应锚定底部", attachResting, attachment.fetchSemanticsNode().boundsInRoot)
                assertEquals("第 $frame 帧语音按钮应锚定底部", voiceResting, voice.fetchSemanticsNode().boundsInRoot)
                assertTrue("第 $frame 帧输入区不能被截断", field.height >= 48f)
                assertTrue("第 $frame 帧输入区域不能覆盖操作按钮", !field.overlaps(attachResting) && !field.overlaps(voiceResting))
                assertTrue("第 $frame 帧高度 $height 不得越界", height in 64f..116f)
                assertTrue("第 $frame 帧高度不得反向", if (target) height >= previousHeight else height <= previousHeight)
                if (field.left > 8f && field.left < initialLeft) moved = true
                previousHeight = height
            }
            assertTrue("输入区应连续移动到目标行", moved)
            assertEquals(if (target) 116f else 64f, previousHeight, 0.1f)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun pastingWhileCompactDoesNotMakeTheDockBounceBetweenLineCounts() {
        val draft = mutableStateOf("")
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(360.dp).height(300.dp), contentAlignment = Alignment.BottomStart) {
                    UnifiedComposer(
                        state = UnifiedComposerState(draft = draft.value),
                        callbacks = defaultCallbacks(),
                        appearance = UnifiedComposerAppearance(applyWindowInsets = false),
                    )
                }
            }
        }
        val card = compose.onNodeWithTag(UnifiedComposerTags.CONTAINER)
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { draft.value = "任务".repeat(20) }
        val heights = List(40) {
            compose.mainClock.advanceTimeByFrame()
            card.fetchSemanticsNode().boundsInRoot.height
        }
        assertTrue("输入多行文字时始终向上展开，实测 $heights", heights.zipWithNext().all { (a, b) -> a <= b })
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun systemAndAppMotionReductionBothSnapTheEditorToItsFinalGeometry() {
        val expanded = mutableStateOf(false)
        val policy = mutableStateOf(MotionPolicy())
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides policy.value) {
                MaterialTheme {
                    UnifiedComposer(
                        state = UnifiedComposerState(draft = "", forceExpanded = expanded.value),
                        callbacks = defaultCallbacks(),
                        appearance = UnifiedComposerAppearance(applyWindowInsets = false),
                    )
                }
            }
        }
        val card = compose.onNodeWithTag(UnifiedComposerTags.CONTAINER)
        val input = compose.onNodeWithTag("chat-composer-input")
        card.assertHeightIsEqualTo(64.dp)
        compose.mainClock.autoAdvance = false
        for (reduced in listOf(MotionPolicy(true), MotionPolicy(durationScale = 0f))) {
            compose.runOnIdle { policy.value = MotionPolicy(); expanded.value = true }
            repeat(4) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            compose.runOnIdle { policy.value = reduced }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            card.assertHeightIsEqualTo(116.dp)
            assertEquals(8f, input.fetchSemanticsNode().boundsInRoot.left)
            compose.runOnIdle { expanded.value = false }
            // 首次调度可能仍是上一帧，但不能渲染任何中间尺寸。
            repeat(2) {
                compose.mainClock.advanceTimeByFrame()
                val height = card.fetchSemanticsNode().boundsInRoot.height
                assertTrue("减少动态时直接落位，实际高度为 $height", height == 116f || height == 64f)
            }
            card.assertHeightIsEqualTo(64.dp)
            assertEquals(64f, input.fetchSemanticsNode().boundsInRoot.left)
        }
    }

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
            .assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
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
