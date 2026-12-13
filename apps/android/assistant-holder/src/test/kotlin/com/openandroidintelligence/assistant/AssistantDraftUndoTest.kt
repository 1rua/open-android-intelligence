package com.openandroidintelligence.assistant

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class AssistantDraftUndoTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val input get() = compose.onNodeWithTag(AssistantCompactBarTags.INPUT)
    private var state by mutableStateOf(
        AssistantState(connected = true, sessionId = "a", activeThread = "one", draft = "原稿"),
    )

    @Test
    fun localEditCanBeUndoneAfterDraftEcho() = withAssistant {
        input.performSemanticsAction(SemanticsActions.RequestFocus)
        input.performTextInputSelection(TextRange(1))
        input.performTextInput("新增")
        assertDraft("原新增稿", cursor = 3)
        undo()
        assertDraft("原稿", cursor = 1)
    }

    @Test
    fun acceptedSendCannotBeUndoneInExpandedComposer() = withAssistant {
        assertDraft("原稿")
        compose.runOnIdle { state = state.copy(draft = "", acceptedSendRequestId = "sent") }
        compose.onNodeWithTag(ASSISTANT_EXPANDED_PANEL_TAG).assertExists()
        assertDraft("")
        undo()
        assertDraft("")
    }

    @Test
    fun sameDraftInNewSessionDoesNotInheritLocalUndoHistory() = withAssistant {
        input.performTextInput("新增")
        assertDraft("原稿新增")
        compose.runOnIdle { state = state.copy(sessionId = "b") }
        undo()
        assertDraft("原稿新增")
    }

    @Test
    fun frozenComposerCannotUndoReplacementFromAnotherSession() = withAssistant(frozen = true) {
        compose.onNodeWithTag(AssistantFrozenSceneTags.ROOT).assertExists()
        assertDraft("原稿")
        compose.runOnIdle { state = state.copy(sessionId = "b", activeThread = "two", draft = "新会话草稿") }
        assertDraft("新会话草稿")
        undo()
        assertDraft("新会话草稿")
    }

    private fun withAssistant(frozen: Boolean = false, block: () -> Unit) {
        val client = AssistantBridgeClient(RuntimeEnvironment.getApplication())
        client.onDraftDispatched = { state = state.copy(draft = it) }
        val controller = AssistantSessionUiController()
        val previews = AssistantLocalPreviews()
        val screenshot = if (frozen) Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888) else null
        val source = mutableStateOf(screenshot)
        try {
            compose.setContent {
                AssistantSessionContentWithState(
                    state = state,
                    client = client,
                    controller = controller,
                    previews = previews,
                    frozenScreenshot = source,
                )
            }
            block()
        } finally {
            client.dispose()
            previews.close()
            screenshot?.recycle()
        }
    }

    private fun undo() {
        input.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        // Robolectric 默认把 Ctrl+Z 当作可打印的 z，按实体键盘发送无字符的组合键。
        compose.runOnIdle {
            val time = SystemClock.uptimeMillis()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                compose.activity.dispatchKeyEvent(object : KeyEvent(
                    time, time, action, KEYCODE_Z, 0, META_CTRL_ON,
                ) {
                    override fun getUnicodeChar() = 0
                })
            }
        }
    }

    private fun assertDraft(text: String, cursor: Int = text.length) {
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(text)))
        input.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(cursor)))
    }
}
