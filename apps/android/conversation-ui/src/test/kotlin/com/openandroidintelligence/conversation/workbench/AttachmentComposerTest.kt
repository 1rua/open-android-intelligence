package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.GenerationState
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
// 底部弹层点击坐标依赖真实窗口布局。
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AttachmentComposerTest {
    @get:Rule val compose = createComposeRule()

    @Test fun sharedComposerPreviewsAttachmentMetadataAndSendsAnAttachmentOnlyDraft() {
        var sends = 0
        render(draft(AttachmentState.VERIFIED), onSend = { sends++ })
        compose.onNodeWithText("气泡附件.pdf").assertIsDisplayed()
        compose.onNodeWithText("已就绪，可发送").assertIsDisplayed()
        compose.onNodeWithContentDescription("发送").assertIsEnabled().performClick()
        assertEquals(1, sends)
    }

    @Test fun retryAndRemoveReachTheIdentityOfTheDisplayedAttachment() {
        var retry: String? = null
        var removed: String? = null
        render(draft(AttachmentState.RETRYABLE_FAILURE), onRetry = { retry = it }, onRemove = { removed = it })
        compose.onNodeWithText("上传失败，可重试").assertIsDisplayed()
        compose.onNodeWithContentDescription("重试上传").performClick()
        assertEquals("bubble-draft", retry)
        compose.onNodeWithContentDescription("移除附件").performClick()
        assertEquals("bubble-draft", removed)
    }

    @Test fun unknownUploadOffersVerificationAndRemoval() {
        render(draft(AttachmentState.OUTCOME_UNKNOWN))
        compose.onNodeWithText("上传结果未确认，请核实").assertIsDisplayed()
        compose.onNodeWithContentDescription("核实附件上传结果").assertIsDisplayed()
        compose.onNodeWithContentDescription("移除附件").assertIsDisplayed()
    }

    @Test fun offlineAttachmentOnlyDraftKeepsItsPreviewAndDisablesSend() {
        render(draft(AttachmentState.VERIFIED), canSend = false)
        compose.onNodeWithText("气泡附件.pdf").assertIsDisplayed()
        compose.onNodeWithContentDescription("发送").assertIsNotEnabled()
    }

    @Test fun uploadingKeepsProgressSemanticsWithoutAnimatingWhenSystemMotionIsOff() {
        lateinit var host: View
        // 挂载前关闭自动推进，否则测试框架会自行取消所有循环动效。
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(durationScale = 0f)) {
                MaterialTheme {
                    host = LocalView.current
                    AttachmentDraftChip(draft(AttachmentState.UPLOADING), onRemove = {}, onRetry = {})
                }
            }
        }
        compose.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate),
        ).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(64)
        fun frame() = compose.runOnIdle {
            Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888).also { host.draw(Canvas(it)) }
        }
        val start = frame()
        compose.mainClock.advanceTimeBy(300)
        assertTrue("减少动态时附件进度必须保持静止", start.sameAs(frame()))
        compose.mainClock.autoAdvance = true
    }

    @Test fun holdingAndCancellingAnAttachmentChoicePreservesItsBoundsAndTheSheet() {
        val selected = mutableListOf<ComposerAttachmentSource>()
        var dismissals = 0
        compose.setContent {
            MaterialTheme {
                ComposerAttachmentSheetContent(onDismiss = { dismissals++ }, onPick = { selected += it })
            }
        }
        val choice = compose.onNodeWithTag(ComposerAttachmentSheetTags.CAMERA)
        val resting = choice.fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        choice.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(320)
        val pressed = choice.fetchSemanticsNode().boundsInRoot
        choice.performTouchInput { cancel() }
        compose.mainClock.autoAdvance = true
        assertEquals(resting, pressed)
        compose.runOnIdle {
            assertTrue(selected.isEmpty())
            assertEquals(0, dismissals)
        }
    }

    @Test fun changingConversationDismissesTheOldSourceSheetBeforeAnyPickerCanStart() {
        val owner = mutableStateOf("first")
        val picks = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                ComposerBar(
                    "保留的文字", {}, GenerationState.IDLE, true, {}, {},
                    onPickCamera = { picks += "camera" }, onPickGallery = { picks += "gallery" },
                    onPickDocument = { picks += "document" }, onVoiceInput = {}, editorKey = owner.value,
                )
            }
        }
        compose.onNodeWithTag("chat-composer-attach").performClick()
        compose.onNodeWithTag(ComposerAttachmentSheetTags.SHEET).assertIsDisplayed()
        compose.runOnIdle { owner.value = "second" }
        compose.onNodeWithTag(ComposerAttachmentSheetTags.SHEET).assertDoesNotExist()
        compose.runOnIdle { assertTrue(picks.isEmpty()) }
    }

    @Test fun everySystemPickerChoiceReachesTheHostCallback() = selectEverySystemPickerChoice()

    @Test
    @Config(qualifiers = "w320dp-h470dp-mdpi")
    fun compactPickerExpandsToReachEverySystemChoice() = selectEverySystemPickerChoice(expandSheet = true)

    private fun selectEverySystemPickerChoice(expandSheet: Boolean = false) {
        val selected = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                ComposerBar("", {}, GenerationState.IDLE, false, {}, {},
                    onPickCamera = { selected += "camera" }, onPickGallery = { selected += "gallery" },
                    onPickDocument = { selected += "document" }, onVoiceInput = {}, voiceInputEnabled = false)
            }
        }
        listOf("拍照", "相册选择", "文档选择").forEach { title ->
            compose.onNodeWithContentDescription("添加附件").performClick()
            // ModalBottomSheet is hosted in its own window and animates in. Wait for it to
            // become interactive before selecting an option, then let its dismiss transition
            // finish before reopening it for the next choice.
            compose.waitForIdle()
            if (expandSheet) {
                // Compact windows open a partial sheet; drag its visible surface up to expand it.
                compose.onNode(isDialog()).performTouchInput {
                    swipeUp(startY = height * 0.75f, endY = height * 0.15f)
                }
                compose.waitForIdle()
            }
            compose.onNodeWithText(title).assertIsDisplayed().performClick()
            compose.waitForIdle()
        }
        assertEquals(listOf("camera", "gallery", "document"), selected)
    }

    private fun render(
        attachment: AttachmentDraft,
        canSend: Boolean = true,
        onSend: () -> Unit = {},
        onRetry: (String) -> Unit = {},
        onRemove: (String) -> Unit = {},
    ) {
        compose.setContent {
            MaterialTheme {
                ComposerBar("", {}, GenerationState.IDLE, canSend, onSend, {}, {}, {}, {}, {},
                    attachments = listOf(attachment), onRetryAttachment = onRetry, onRemoveAttachment = onRemove,
                    voiceInputEnabled = false)
            }
        }
    }

    private fun draft(state: AttachmentState) = AttachmentDraft(
        AttachmentDraftId("bubble-draft"), "气泡附件.pdf", "application/pdf", 3, "0".repeat(64), state,
    )
}
