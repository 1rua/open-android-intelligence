package com.openandroidintelligence.assistant

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.composer.UnifiedComposerTags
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
import kotlin.math.abs

/**
 * 数字助手展开态附件内嵌布局与交互回归测试。
 * 验证展开面板中附件条收进输入栏卡片容器内部、对话卡片与输入栏零缝隙衔接，
 * 同时回归收起态、圈选冻结态附件位置以及数字助手浮层内的 `<details>` 折叠交互。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantExpandedAttachmentLayoutTest {

    @get:Rule
    val compose = createComposeRule()

    private fun sampleAttachment(id: String = "att-1", filename: String = "347200.png") =
        AssistantCompactAttachment(id = id, filename = filename, mediaType = "image/png")

    @Test
    fun expandedPanelEmbedsAttachmentStripInsideInputCardWithoutGap() {
        val removed = mutableListOf<String>()
        val controller = renderAssistantRootFixture(
            compose = compose,
            timeline = listOf(assistantUserEntry("u1", "看看这张图")),
            attachments = listOf(sampleAttachment()),
            onRemoveAttachment = { removed += it },
        )

        compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
        compose.waitForIdle()

        val conversationBox = compose.onNodeWithTag(ASSISTANT_CONVERSATION_BOX_TAG).getUnclippedBoundsInRoot()
        val inputContainer = compose.onNodeWithTag(UnifiedComposerTags.CONTAINER).getUnclippedBoundsInRoot()
        val attachments = compose.onNodeWithTag(AssistantCompactBarTags.ATTACHMENTS).getUnclippedBoundsInRoot()
        val inputField = compose.onNodeWithTag(AssistantCompactBarTags.INPUT).getUnclippedBoundsInRoot()

        val gapDp = abs(inputContainer.top.value - conversationBox.bottom.value)
        assertTrue(
            "展开态对话卡片与输入栏卡片之间不得出现缝隙，实际 gap=${gapDp}dp (box.bottom=${conversationBox.bottom}, input.top=${inputContainer.top})",
            gapDp <= 1f,
        )
        assertTrue(
            "附件条应位于输入栏卡片容器内部，实际 attachments.top=${attachments.top}, container.top=${inputContainer.top}",
            attachments.top >= inputContainer.top - 1.dp,
        )
        assertTrue(
            "附件条底缘不得超出输入栏卡片容器，实际 attachments.bottom=${attachments.bottom}, container.bottom=${inputContainer.bottom}",
            attachments.bottom <= inputContainer.bottom + 1.dp,
        )
        assertTrue(
            "附件条应位于文本输入框上方，实际 attachments.bottom=${attachments.bottom}, inputField.top=${inputField.top}",
            attachments.bottom <= inputField.top + 1.dp,
        )

        compose.onNodeWithText("347200.png").assertIsDisplayed()
        compose.onNodeWithContentDescription("移除附件：347200.png").performClick()
        assertEquals(listOf("att-1"), removed)
    }

    @Test
    fun expandedPanelStaysSeamlessAcrossDynamicAttachmentAddAndRemove() {
        var attachments by mutableStateOf<List<AssistantCompactAttachment>>(emptyList())
        val controller = AssistantSessionUiController()
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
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
                            controller = controller,
                            timeline = listOf(assistantUserEntry("u1", "测试消息")),
                            attachments = attachments,
                        )
                    }
                }
            }
        }
        compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
        compose.waitForIdle()

        fun assertZeroGap() {
            val box = compose.onNodeWithTag(ASSISTANT_CONVERSATION_BOX_TAG).getUnclippedBoundsInRoot()
            val container = compose.onNodeWithTag(UnifiedComposerTags.CONTAINER).getUnclippedBoundsInRoot()
            val gap = abs(container.top.value - box.bottom.value)
            assertTrue("对话卡片与输入栏卡片必须无缝衔接，实际 gap=${gap}dp", gap <= 1f)
        }

        assertZeroGap()
        compose.onNodeWithTag(AssistantCompactBarTags.ATTACHMENTS).assertDoesNotExist()

        compose.runOnIdle { attachments = listOf(sampleAttachment()) }
        compose.waitForIdle()
        assertZeroGap()
        val containerWithAtt = compose.onNodeWithTag(UnifiedComposerTags.CONTAINER).getUnclippedBoundsInRoot()
        val stripBounds = compose.onNodeWithTag(AssistantCompactBarTags.ATTACHMENTS).getUnclippedBoundsInRoot()
        assertTrue("动态添加附件后附件条仍须内嵌在输入栏卡片内", stripBounds.top >= containerWithAtt.top - 1.dp)

        compose.runOnIdle { attachments = emptyList() }
        compose.waitForIdle()
        assertZeroGap()
        compose.onNodeWithTag(AssistantCompactBarTags.ATTACHMENTS).assertDoesNotExist()
    }

    @Test
    fun compactModeKeepsAttachmentStripAboveFloatingInputCard() {
        renderAssistantRootFixture(
            compose = compose,
            attachments = listOf(sampleAttachment()),
        )

        val inputContainer = compose.onNodeWithTag(UnifiedComposerTags.CONTAINER).getUnclippedBoundsInRoot()
        val attachments = compose.onNodeWithTag(AssistantCompactBarTags.ATTACHMENTS).getUnclippedBoundsInRoot()
        assertTrue(
            "收起态紧凑输入栏附件条应保持在独立卡片上方外部，实际 attachments.bottom=${attachments.bottom}, container.top=${inputContainer.top}",
            attachments.bottom <= inputContainer.top + 1.dp,
        )
    }

    @Test
    fun frozenSelectionModeKeepsAttachmentStripAboveFloatingInputCard() {
        val screenshot = Bitmap.createBitmap(120, 200, Bitmap.Config.ARGB_8888)
        val previews = AssistantLocalPreviews()
        val controller = AssistantSessionUiController()
        try {
            compose.setContent {
                CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                    MaterialTheme {
                        Box(Modifier.size(360.dp, 640.dp)) {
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
                                attachments = listOf(sampleAttachment("crop-1", "crop.png")),
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()

            val inputContainer = compose.onNodeWithTag(UnifiedComposerTags.CONTAINER).getUnclippedBoundsInRoot()
            val attachments = compose.onNodeWithTag(AssistantCompactBarTags.ATTACHMENTS).getUnclippedBoundsInRoot()
            assertTrue(
                "圈选冻结态附件条应保持在浮动输入卡片上方，实际 attachments.bottom=${attachments.bottom}, container.top=${inputContainer.top}",
                attachments.bottom <= inputContainer.top + 1.dp,
            )
        } finally {
            previews.close()
            screenshot.recycle()
        }
    }

    @Test
    fun expandedAssistantConversationSupportsInteractiveDetailsBlock() {
        val assistantReply = assistantUserEntry(
            id = "a-details",
            text = """
                说明如下：
                <details>
                <summary>点击查看助手折叠详情</summary>
                折叠里的 **重要结论**
                </details>
            """.trimIndent(),
        ).copy(sender = "assistant", isUser = false)
        val controller = renderAssistantRootFixture(
            compose = compose,
            timeline = listOf(assistantUserEntry("u1", "请总结"), assistantReply),
        )
        compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
        compose.waitForIdle()

        compose.onNodeWithText("点击查看助手折叠详情").assertIsDisplayed()
        compose.onNodeWithText("折叠里的 重要结论").assertDoesNotExist()

        compose.onNodeWithText("点击查看助手折叠详情").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("折叠里的 重要结论").assertIsDisplayed()

        compose.onNodeWithText("点击查看助手折叠详情").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("折叠里的 重要结论").assertDoesNotExist()
    }

    @Test
    fun expandedPanelKeepsPendingAttachmentsVisibleAndRemovableDuringVoiceRecording() {
        var attachments by mutableStateOf<List<AssistantCompactAttachment>>(emptyList())
        var recording by mutableStateOf<ActiveVoiceRecording?>(null)
        val removed = mutableListOf<String>()
        val controller = AssistantSessionUiController()
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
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
                            controller = controller,
                            timeline = listOf(assistantUserEntry("u1", "语音测试")),
                            attachments = attachments,
                            onRemoveAttachment = { removed += it },
                            recording = recording,
                        )
                    }
                }
            }
        }
        compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
        compose.waitForIdle()

        // 先开始录音，再异步收到导入完成的附件：附件条在录音期间必须保持可见、可移除且与对话区零缝隙
        compose.runOnIdle { recording = ActiveVoiceRecording(elapsedMs = 1_500L, level = 0.4f) }
        compose.waitForIdle()
        compose.runOnIdle { attachments = listOf(sampleAttachment("rec-att", "voice_doc.png")) }
        compose.waitForIdle()

        val conversationBox = compose.onNodeWithTag(ASSISTANT_CONVERSATION_BOX_TAG).getUnclippedBoundsInRoot()
        val inputContainer = compose.onNodeWithTag(UnifiedComposerTags.CONTAINER).getUnclippedBoundsInRoot()
        val stripBounds = compose.onNodeWithTag(AssistantCompactBarTags.ATTACHMENTS).getUnclippedBoundsInRoot()
        val gapDp = abs(inputContainer.top.value - conversationBox.bottom.value)
        assertTrue("录音期间对话区与输入栏卡片也必须零缝隙衔接，实际 gap=${gapDp}dp", gapDp <= 1f)
        assertTrue("录音期间附件条应嵌入输入栏卡片内", stripBounds.top >= inputContainer.top - 1.dp)
        compose.onNodeWithText("voice_doc.png").assertIsDisplayed()
        compose.onNodeWithContentDescription("移除附件：voice_doc.png").performClick()
        assertEquals(listOf("rec-att"), removed)
    }

    @Test
    fun expandedPanelPreservesAttachmentStripHorizontalScrollWhenEnteringRecording() {
        val manyAttachments = (1..12).map { sampleAttachment("att-$it", "doc_$it.png") }
        var recording by mutableStateOf<ActiveVoiceRecording?>(null)
        val controller = AssistantSessionUiController()
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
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
                            controller = controller,
                            timeline = listOf(assistantUserEntry("u1", "多附件滚动测试")),
                            attachments = manyAttachments,
                            recording = recording,
                        )
                    }
                }
            }
        }
        compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
        compose.waitForIdle()

        // 横向滚动到最后一个附件，再切入录音模式：最后一份附件必须仍在可视区内而非跳回开头
        compose.onNodeWithTag(AssistantCompactBarTags.ATTACHMENTS).performScrollToNode(hasText("doc_12.png"))
        compose.waitForIdle()
        compose.onNodeWithText("doc_12.png").assertIsDisplayed()

        compose.runOnIdle { recording = ActiveVoiceRecording(elapsedMs = 1_000L, level = 0.5f) }
        compose.waitForIdle()
        compose.onNodeWithText("doc_12.png").assertIsDisplayed()
    }
}
