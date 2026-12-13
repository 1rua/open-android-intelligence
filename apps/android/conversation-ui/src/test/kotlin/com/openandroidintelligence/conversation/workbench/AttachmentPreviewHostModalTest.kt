package com.openandroidintelligence.conversation.workbench

import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import com.openandroidintelligence.conversation.model.TimelineAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AttachmentPreviewHostModalTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var hostView: View
    private var activations = 0

    @Test
    fun blocksBackgroundKeyboardAndAndroidAccessibilityUntilDismissed() {
        render()
        val editor = compose.onNodeWithTag(EDITOR)
        val action = compose.onNodeWithTag(ACTION)
        editor.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        editor.performTextInput(DRAFT)
        val editorId = editor.fetchSemanticsNode().id
        val actionId = action.fetchSemanticsNode().id
        compose.runOnIdle { assertNotNull(hostView.accessibilityNodeProvider.createAccessibilityNodeInfo(actionId)) }

        compose.onNodeWithTag(THUMBNAIL).performClick()
        val close = compose.onNodeWithContentDescription(LightboxCloseContentDescription)
        close.assertIsFocused()
        editor.assertDoesNotExist()
        action.assertDoesNotExist()
        compose.runOnIdle {
            val provider = hostView.accessibilityNodeProvider
            assertInaccessible(provider.createAccessibilityNodeInfo(editorId))
            assertInaccessible(provider.createAccessibilityNodeInfo(actionId))
            assertFalse(provider.performAction(actionId, AccessibilityNodeInfo.ACTION_CLICK, null))
        }

        // 未合并测试树仍可检查原节点和焦点，确认只是隔离，底层没有被卸载。
        val backgroundEditor = compose.onNodeWithTag(EDITOR, useUnmergedTree = true)
        backgroundEditor.performSemanticsAction(SemanticsActions.RequestFocus).assertIsNotFocused()
        close.performKeyInput {
            pressKey(Key.A)
            withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) }
        }
        val preview = compose.onNodeWithContentDescription(LightboxPreviewContentDescription)
        preview.performKeyInput {
            pressKey(Key.Tab)
            pressKey(Key.DirectionDown)
        }
        backgroundEditor.assertIsNotFocused()
        compose.onNodeWithTag(ACTION, useUnmergedTree = true).assertIsNotFocused()
        assertEquals(0, activations)

        close.performKeyInput { pressKey(Key.Escape) }
        close.assertDoesNotExist()
        editor.assertIsFocused().assertTextEquals(DRAFT)
        compose.runOnIdle { assertNotNull(hostView.accessibilityNodeProvider.createAccessibilityNodeInfo(actionId)) }
        action.performClick()
        assertEquals(1, activations)
    }

    // 系统无障碍未启用时，新版 Compose 可能为失效编号返回空节点。
    private fun assertInaccessible(node: AccessibilityNodeInfo?) {
        if (node == null) return
        assertNull(node.text)
        assertNull(node.contentDescription)
        assertFalse(node.isVisibleToUser)
        assertFalse(node.isFocusable)
        assertFalse(node.isClickable)
        assertEquals(0, node.childCount)
        assertEquals(emptyList<AccessibilityNodeInfo.AccessibilityAction>(), node.actionList)
    }

    @Test
    fun keyboardCanEnterAndDismissThePreviewMenuBeforeClosingTheImage() {
        render()
        compose.onNodeWithTag(THUMBNAIL).performClick()
        val close = compose.onNodeWithContentDescription(LightboxCloseContentDescription)
        val preview = compose.onNodeWithContentDescription(LightboxPreviewContentDescription)

        close.performKeyInput { pressKey(Key.Tab) }
        preview.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        val menuClose = compose.onNodeWithText("关闭")
        menuClose.assertIsFocused().performKeyInput { pressKey(Key.Escape) }

        menuClose.assertDoesNotExist()
        preview.assertIsFocused().performKeyInput { pressKey(Key.Escape) }
        close.assertDoesNotExist()
    }

    private fun render() = compose.setContent {
        hostView = LocalView.current
        MaterialTheme {
            AttachmentPreviewHost(
                attachments = listOf(TimelineAttachment(IMAGE_ID, "photo.png", "image/png")),
                onDownload = null,
                onRequestOriginal = null,
                inWindow = true,
                modifier = Modifier.fillMaxSize(),
            ) { openPreview ->
                var draft by remember { mutableStateOf("") }
                Column {
                    BasicTextField(draft, { draft = it }, modifier = Modifier.testTag(EDITOR))
                    Button(onClick = { activations++ }, modifier = Modifier.testTag(ACTION)) { Text("发送") }
                    Button(onClick = { openPreview(IMAGE_ID) }, modifier = Modifier.testTag(THUMBNAIL)) { Text("图片") }
                }
            }
        }
    }

    private companion object {
        const val IMAGE_ID = "image"
        const val EDITOR = "background-editor"
        const val ACTION = "background-action"
        const val THUMBNAIL = "background-thumbnail"
        const val DRAFT = "保留这份草稿"
    }
}
