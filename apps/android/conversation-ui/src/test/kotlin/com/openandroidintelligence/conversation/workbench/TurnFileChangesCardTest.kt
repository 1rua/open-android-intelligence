package com.openandroidintelligence.conversation.workbench

import android.content.ClipboardManager
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantTimelineEntryDto
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.conversation.assistant.decodeTimeline
import com.openandroidintelligence.conversation.assistant.decodeTurnFileChanges
import com.openandroidintelligence.conversation.assistant.encodeState
import com.openandroidintelligence.conversation.assistant.toAssistantDto
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TurnFileChangesCardTest {

    @get:Rule
    val compose = createComposeRule()

    private fun sampleFiveFilesSummary(): TurnFileChangeSummary = TurnFileChangeSummary(
        files = listOf(
            FileChangeEntry(
                path = "apps/android/Main.kt",
                kind = FileChangeKind.CREATE,
                addedLines = 5,
                removedLines = 0,
                unifiedDiff = "--- /dev/null\n+++ b/apps/android/Main.kt\n@@ -0,0 +1,2 @@\n+fun main() {}\n+println(1)",
            ),
            FileChangeEntry(
                path = "apps/android/Settings.kt",
                kind = FileChangeKind.MODIFY,
                addedLines = 3,
                removedLines = 1,
                unifiedDiff = "--- a/apps/android/Settings.kt\n+++ b/apps/android/Settings.kt\n@@ -1,2 +1,4 @@\n keep\n-oldLine\n+newLine",
            ),
            FileChangeEntry(
                path = "apps/android/Legacy.kt",
                kind = FileChangeKind.DELETE,
                addedLines = 0,
                removedLines = 2,
                unifiedDiff = "--- a/apps/android/Legacy.kt\n+++ /dev/null\n@@ -1,2 +0,0 @@\n-bye1\n-bye2",
            ),
            FileChangeEntry(
                path = "apps/android/Renamed.kt",
                oldPath = "apps/android/OldName.kt",
                kind = FileChangeKind.RENAME,
                oldText = "oldVal",
                newText = "newVal",
            ),
            FileChangeEntry(
                path = "apps/android/Opaque.bin",
                kind = FileChangeKind.MODIFY,
            ),
        ),
        totalAddedLines = 8,
        totalRemovedLines = 3,
    )

    @Test
    fun 末条是聚合过程正文时保留文件改动卡及详情入口() {
        val progress = TimelineEntry(
            "mixed", "assistant", "暂存完成", false, 1L, false, null,
            generationId = "turn", replyPhase = ReplyPhase.PROGRESS,
            timelineSteps = listOf(ExecutionTimelineStep.ThinkingStep("t", "检查", 0, true, 0)),
        )
        val summary = sampleFiveFilesSummary().copy(authoritativeTurnDiff = true)
        compose.setContent {
            MaterialTheme {
                MessageTimeline(
                    entries = listOf(progress), generation = GenerationState.COMPLETED, generationId = "turn",
                    turnFileChangesByGeneration = mapOf("turn" to summary),
                )
            }
        }
        compose.onNodeWithText("暂存完成").assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(0)).performClick()
        compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains("apps/android/Main.kt")
    }

    @Test
    fun emptySummaryRendersNothing() {
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    TurnFileChangesCard(
                        summary = TurnFileChangeSummary(emptyList(), null, null),
                        onOpenDiff = { _, _ -> },
                    )
                }
            }
        }

        compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertDoesNotExist()
    }

    @Test
    fun cardShowsFirstThreeFilesBadgesMoreCountAndInvokesRowCallback() {
        val summary = sampleFiveFilesSummary()
        var openedIndex: Int? = null
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    TurnFileChangesCard(
                        summary = summary,
                        onOpenDiff = { _, idx -> openedIndex = idx },
                    )
                }
            }
        }

        compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertIsDisplayed()
        compose.onNodeWithText("改动了 5 个文件").assertIsDisplayed()
        compose.onNodeWithText("+8").assertIsDisplayed()
        compose.onNodeWithText("-3").assertIsDisplayed()

        // 仅展示前 3 条文件，第 4 条不内联渲染
        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(0)).assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(1)).assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(2)).assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(3)).assertDoesNotExist()

        compose.onNodeWithText("Main.kt").assertIsDisplayed()
        compose.onNodeWithText("新建").assertIsDisplayed()
        compose.onNodeWithText("Settings.kt").assertIsDisplayed()
        compose.onNodeWithText("Legacy.kt").assertIsDisplayed()
        compose.onNodeWithText("删除").assertIsDisplayed()
        // MODIFY 不冗标
        compose.onNodeWithText("修改").assertDoesNotExist()

        // 底部显示查看改动与还有 2 个文件
        compose.onNodeWithText("查看改动").assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.FOOTER).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag(TurnFileChangesCardTags.MORE_COUNT, useUnmergedTree = true)
            .assertTextContains("还有 2 个文件")

        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(1)).performClick()
        assertEquals(1, openedIndex)
    }

    @Test
    fun cardWithThreeOrFewerFilesHidesMoreCount() {
        val twoFiles = TurnFileChangeSummary(
            files = sampleFiveFilesSummary().files.take(2),
            totalAddedLines = null,
            totalRemovedLines = null,
        )
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    TurnFileChangesCard(summary = twoFiles, onOpenDiff = { _, _ -> })
                }
            }
        }

        compose.onNodeWithText("改动了 2 个文件").assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.MORE_COUNT).assertDoesNotExist()
    }

    @Test
    fun modalDiffSheetHostOpensAtClickedFileSwitchesChipsAndShowsHonestEmptyState() {
        val summary = sampleFiveFilesSummary()
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    val state = rememberFileDiffSheetState()
                    FileDiffSheetHost(state = state, useModalBottomSheet = true) { openFileDiff ->
                        TurnFileChangesCard(summary = summary, onOpenDiff = openFileDiff)
                    }
                }
            }
        }

        // 点击第 2 个文件行直接定位打开 Settings.kt
        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(1)).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(FileDiffSheetTags.MODAL_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains("apps/android/Settings.kt")
        compose.onNodeWithTag(FileDiffSheetTags.DIFF_LIST).assertIsDisplayed()
        compose.onNodeWithTag(FileDiffSheetTags.fileChip(1)).assertIsSelected().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag(FileDiffSheetTags.COPY_BUTTON).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("+newLine").assertIsDisplayed()
        compose.onNodeWithText("-oldLine").assertIsDisplayed()
        compose.onNodeWithTag(FileDiffSheetTags.COPY_BUTTON).performClick()
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        assertEquals(summary.files[1].unifiedDiff, clipboard?.primaryClip?.getItemAt(0)?.text?.toString())

        // 切换到无 diff 正文的第 5 个文件，诚实提示且隐藏复制按钮
        compose.onNodeWithTag(FileDiffSheetTags.FILE_CHIP_ROW).performScrollToIndex(4)
        compose.waitForIdle()
        compose.onNodeWithTag(FileDiffSheetTags.fileChip(4)).performClick()
        compose.onNodeWithTag(FileDiffSheetTags.fileChip(4)).assertIsSelected()
        compose.waitForIdle()
        compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains("apps/android/Opaque.bin")
        compose.onNodeWithTag(FileDiffSheetTags.EMPTY_DIFF).assertIsDisplayed()
        compose.onNodeWithText("该后端未提供详细差异内容").assertIsDisplayed()
        compose.onNodeWithTag(FileDiffSheetTags.COPY_BUTTON).assertDoesNotExist()
    }

    @Test
    fun bridgedDiffOpensAfterTimelineAggregationAndCopiesOnlyCompleteBody() {
        val fullPatch = "--- /dev/null\n+++ b/full.txt\n@@ -0,0 +1 @@\n+complete\n"
        val decoded = bridgedFileChanges(fullPatch)
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    MessageTimeline(
                        entries = decodeTimeline(decoded),
                        generation = GenerationState.COMPLETED,
                        generationId = "turn",
                        turnFileChangesByGeneration = decodeTurnFileChanges(decoded),
                    )
                }
            }
        }

        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(0)).performClick()
        val copyButton = compose.onNodeWithTag(FileDiffSheetTags.COPY_BUTTON)
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        copyButton.assertIsEnabled().performClick()
        assertEquals(fullPatch, clipboard?.primaryClip?.getItemAt(0)?.text?.toString())

        // 同一路径的后续完整区块参与聚合后，前一块的裁剪状态仍应有效。
        compose.onNodeWithTag(FileDiffSheetTags.fileChip(1)).performClick()
        compose.onNodeWithText("+preview start").assertIsDisplayed()
        copyButton.assertIsDisplayed().assertIsNotEnabled().performTouchInput { click() }
        assertEquals(fullPatch, clipboard?.primaryClip?.getItemAt(0)?.text?.toString())

        compose.onNodeWithTag(FileDiffSheetTags.FILE_CHIP_ROW).performScrollToIndex(2)
        compose.onNodeWithTag(FileDiffSheetTags.fileChip(2)).performClick()
        compose.onNodeWithTag(FileDiffSheetTags.EMPTY_DIFF).assertIsDisplayed()
        copyButton.assertDoesNotExist()
    }

    private fun bridgedFileChanges(fullPatch: String): AssistantStateDto {
        fun create(path: String, patch: String) = FileChangeEntry(path, kind = FileChangeKind.CREATE, unifiedDiff = patch)
        val preview = "--- /dev/null\n+++ b/preview.txt\n@@ -0,0 +1,200 @@\n+preview start\n" +
            ("+" + "x".repeat(64) + "\n").repeat(199)
        val extra = "--- a/preview.txt\n+++ b/preview.txt\n@@ -200,0 +201 @@\n+extra\n"
        val missing = "--- /dev/null\n+++ b/absent.txt\n@@ -0,0 +1 @@\n+" + "x".repeat(8 * 1024) + "\n"
        val files = listOf(
            create("full.txt", fullPatch),
            create("./preview.txt", preview),
            FileChangeEntry("preview.txt", kind = FileChangeKind.MODIFY, unifiedDiff = extra),
            create("absent.txt", missing),
        )
        val summary = TurnFileChangeSummary(files, totalAddedLines = 203, totalRemovedLines = 0, authoritativeTurnDiff = true)
        val reply = AssistantTimelineEntryDto(id = "reply", sender = "assistant", text = "Done", generationId = "turn")
        val state = AssistantStateDto(timeline = listOf(reply), turnFileChangesByGeneration = mapOf("turn" to summary.toAssistantDto()))
        return requireNotNull(decodeState(encodeState(state)))
    }

    @Test
    fun overlayDiffSheetHostRendersInWindowBuildsDiffFromOldNewAndDismissesOnScrim() {
        val summary = sampleFiveFilesSummary()
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    val state = rememberFileDiffSheetState()
                    FileDiffSheetHost(
                        state = state,
                        useModalBottomSheet = false,
                        modifier = Modifier.fillMaxSize(),
                    ) { openFileDiff ->
                        TurnFileChangesCard(summary = summary, onOpenDiff = openFileDiff)
                    }
                }
            }
        }

        compose.onNodeWithTag(TurnFileChangesCardTags.FOOTER).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(FileDiffSheetTags.OVERLAY_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(FileDiffSheetTags.MODAL_SHEET).assertDoesNotExist()

        // 切换到重命名条目（无 unifiedDiff，但提供 oldText/newText，应实时生成 Diff 并显示 oldPath -> path）
        compose.onNodeWithTag(FileDiffSheetTags.FILE_CHIP_ROW).performScrollToIndex(3)
        compose.waitForIdle()
        compose.onNodeWithTag(FileDiffSheetTags.fileChip(3)).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH)
            .assertTextContains("apps/android/OldName.kt → apps/android/Renamed.kt")
        compose.onNodeWithText("-oldVal").assertIsDisplayed()
        compose.onNodeWithText("+newVal").assertIsDisplayed()

        // 点击上方可见遮罩区域关闭浮层
        compose.onNodeWithTag(FileDiffSheetTags.OVERLAY_SCRIM).performTouchInput {
            click(Offset(centerX, 24f))
        }
        compose.waitForIdle()
        compose.onNodeWithTag(FileDiffSheetTags.OVERLAY_SHEET).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-w411dp-h891dp-420dpi")
    fun englishLocaleRendersEnglishPluralsAndActionLabels() {
        val summary = sampleFiveFilesSummary()
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    TurnFileChangesCard(summary = summary, onOpenDiff = { _, _ -> })
                }
            }
        }

        compose.onNodeWithText("5 files changed").assertIsDisplayed()
        compose.onNodeWithText("View changes").assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.MORE_COUNT, useUnmergedTree = true)
            .assertTextContains("2 more files")
    }

    @Test
    fun messageTimelineRendersPureDiffTurnCardWithoutEmptyBubbleAndOpensDiffSheet() {
        val pureDiff = TurnFileChangeSummary(
            files = listOf(sampleFiveFilesSummary().files.first()),
            totalAddedLines = 5,
            totalRemovedLines = 0,
            authoritativeTurnDiff = true,
        )
        val user = TimelineEntry(
            key = "u-pure",
            sender = "user",
            text = "直接帮我改代码",
            isUser = true,
            timestamp = 1L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = "gen-pure",
        )
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    MessageTimeline(
                        entries = listOf(user),
                        generation = GenerationState.COMPLETED,
                        generationId = "gen-pure",
                        turnFileChangesByGeneration = mapOf("gen-pure" to pureDiff),
                    )
                }
            }
        }

        compose.onNodeWithText("直接帮我改代码").assertIsDisplayed()
        compose.onNodeWithTag("message-bubble:turn-file-changes:gen-pure").assertDoesNotExist()
        compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(0)).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(FileDiffSheetTags.MODAL_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains("apps/android/Main.kt")
    }
}
