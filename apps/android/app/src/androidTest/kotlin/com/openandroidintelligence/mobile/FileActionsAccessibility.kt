package com.openandroidintelligence.mobile

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.workbench.AttachmentLibraryScreen
import com.openandroidintelligence.conversation.workbench.FileDiffSheetHost
import com.openandroidintelligence.conversation.workbench.FileDiffSheetTags
import com.openandroidintelligence.conversation.workbench.TurnFileChangesCard
import com.openandroidintelligence.conversation.workbench.TurnFileChangesCardTags
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals

/** 经真实的文件行和底部弹层选择文件，关闭后回到汇总卡片。 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal fun AccessibilityGateInstrumentedTest.checkFileChangeActions() {
    val files = listOf("src/A.kt", "src/B.kt").map { path ->
        FileChangeEntry(
            path = path, kind = FileChangeKind.MODIFY, addedLines = 1, removedLines = 1,
            unifiedDiff = "--- a/$path\n+++ b/$path\n@@ -1 +1 @@\n-old\n+new",
        )
    }
    val summary = TurnFileChangeSummary(files, totalAddedLines = 2, totalRemovedLines = 2)
    compose.setContent {
        OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
            Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                FileDiffSheetHost { openFileDiff ->
                    TurnFileChangesCard(summary = summary, onOpenDiff = openFileDiff)
                }
            }
        }
    }

    val row = compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(1))
    compose.onNodeWithTag(TurnFileChangesCardTags.FOOTER).assertAccessibleControl(Role.Button)
    row.assertAccessibleControl(Role.Button).tryPerformAccessibilityChecks().performClick()
    val detail = compose.onNodeWithTag(FileDiffSheetTags.DETAIL_CONTENT)
    detail.assertIsDisplayed().tryPerformAccessibilityChecks()
    val path = compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH)
    path.assertTextContains(files[1].path)
    val first = compose.onNodeWithTag(FileDiffSheetTags.fileChip(0))
    val second = compose.onNodeWithTag(FileDiffSheetTags.fileChip(1))
    second.assertAccessibleControl(Role.Tab).assertIsSelected()
    first.assertAccessibleControl(Role.Tab).assertIsNotSelected().performClick().assertIsSelected()
    second.assertIsNotSelected()
    path.assertTextContains(files[0].path)
    compose.onNodeWithTag(FileDiffSheetTags.COPY_BUTTON).assertAccessibleControl(Role.Button)
    compose.onNodeWithTag(FileDiffSheetTags.CLOSE_BUTTON).assertAccessibleControl(Role.Button).performClick()
    detail.assertDoesNotExist()
    row.assertIsDisplayed()
}

/** 使用本地草稿检查附件操作，选择器和上传仅记录宿主收到的事件。 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal fun AccessibilityGateInstrumentedTest.checkAttachmentLibraryActions() {
    val file = AttachmentDraft(
        AttachmentDraftId("draft"), "A.pdf", "application/pdf", 42, "0".repeat(64), AttachmentState.RETRYABLE_FAILURE,
    )
    val drafts = mutableStateOf(listOf(file))
    val events = mutableListOf<String>()
    compose.setContent {
        OpenAndroidIntelligenceTheme(darkTheme = true, dynamicColor = false, reduceMotion = true) {
            Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                AttachmentLibraryScreen(
                    attachments = drafts.value,
                    onPickGallery = { events += "相册" },
                    onPickDocument = { events += "文档" },
                    onPickCamera = { events += "相机" },
                    onRetryAttachment = { events += "重试 $it" },
                    onRemoveAttachment = { id ->
                        events += "移除 $id"
                        drafts.value = drafts.value.filterNot { it.id.value == id }
                    },
                    onClose = { events += "关闭" },
                )
            }
        }
    }
    for (label in listOf("选择图片", "选择文件", "拍摄照片")) {
        compose.onNodeWithText(label).assertAccessibleControl(Role.Button).tryPerformAccessibilityChecks().performClick()
    }
    val retry = compose.activity.getString(UiR.string.conv_composer_cd_retry_upload)
    val remove = compose.activity.getString(UiR.string.conv_composer_cd_remove_attachment)
    compose.onNodeWithContentDescription(retry).assertAccessibleControl(Role.Button).performClick()
    compose.onNodeWithContentDescription(remove).assertAccessibleControl(Role.Button).performClick()
    compose.onNodeWithText(file.filename).assertDoesNotExist()
    compose.onNodeWithText("还没有选择附件").assertIsDisplayed().tryPerformAccessibilityChecks()
    compose.onNodeWithContentDescription("关闭附件库").assertAccessibleControl(Role.Button).performClick()
    compose.runOnIdle {
        assertEquals(listOf("相册", "文档", "相机", "重试 draft", "移除 draft", "关闭"), events)
    }
}
