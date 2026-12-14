package com.openandroidintelligence.conversation.composer

import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.voice.VoiceRecordingRow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 主操作和录音态共用的真实触摸契约，手指按下后边界应保持不动。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class ComposerActionTouchTest {
    @get:Rule val compose = createComposeRule()

    @Test fun composerActionsRetainFullTargetWhilePressedAndSupportCancellation() {
        var sends = 0
        var attachments = 0
        compose.setContent {
            MaterialExpressiveTheme {
                UnifiedComposer(
                    state = UnifiedComposerState(draft = "测试", canSend = true),
                    callbacks = UnifiedComposerCallbacks(
                        onDraftChange = {}, onSend = { sends++ }, onStop = {},
                        onAttachClick = { attachments++ }, onVoiceClick = {},
                        onCancelRecording = {}, onFinishRecording = {},
                    ),
                )
            }
        }
        assertStableAction("发送") { sends }
        assertStableAction("添加附件") { attachments }
    }

    @Test fun recordingControlsCanCancelATouchWithoutSendingOrCancellingARecording() {
        var sends = 0
        var cancels = 0
        compose.setContent {
            MaterialExpressiveTheme {
                VoiceRecordingRow(
                    elapsedMs = 1300L, level = 0.4f, onCancel = { cancels++ }, onSend = { sends++ },
                )
            }
        }
        assertStableAction("取消录音") { cancels }
        assertStableAction("发送语音") { sends }
    }

    private fun assertStableAction(description: String, calls: () -> Int) {
        val action = compose.onNodeWithContentDescription(description)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        val resting = action.fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        action.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(320)
        val held = action.fetchSemanticsNode().boundsInRoot
        action.performTouchInput { cancel() }
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { assertEquals(0, calls()) }
        assertEquals(description, resting, held)
        action.performTouchInput { down(center); up() }
        compose.runOnIdle { assertEquals(1, calls()) }
    }
}
