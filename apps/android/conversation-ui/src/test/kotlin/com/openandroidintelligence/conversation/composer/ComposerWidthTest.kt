package com.openandroidintelligence.conversation.composer

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-480dpi")
class ComposerWidthTest {
    @get:Rule val compose = createComposeRule()

    @Test fun sendingAndStoppingNeverOvershootTheComposerSlot() {
        val mode = mutableStateOf(UnifiedComposerPrimaryMode.SEND)
        compose.setContent {
            MaterialTheme {
                UnifiedComposerPrimaryAction(
                    ComposerActionState(mode.value, waitingCancel = false, primaryEnabled = true),
                    ComposerResolvedLabels("附件", "发送", "停止", "停止中", "语音", "消息", "输入", "展开"),
                    UnifiedComposerAppearance(useSharedBounds = false),
                    onSend = {}, onStop = {}, onVoiceClick = {}, modifier = Modifier.testTag("primary"),
                )
            }
        }
        compose.mainClock.autoAdvance = false
        val widths = with(compose.density) { 48.dp.roundToPx()..56.dp.roundToPx() }
        for (next in listOf(UnifiedComposerPrimaryMode.STOP, UnifiedComposerPrimaryMode.SEND)) {
            compose.runOnIdle { mode.value = next }
            repeat(36) {
                compose.mainClock.advanceTimeByFrame()
                val size = compose.onNodeWithTag("primary").fetchSemanticsNode().size
                assertTrue("第 ${it} 帧宽度 ${size.width} 超出 $widths", size.width in widths)
            }
        }
    }
}
