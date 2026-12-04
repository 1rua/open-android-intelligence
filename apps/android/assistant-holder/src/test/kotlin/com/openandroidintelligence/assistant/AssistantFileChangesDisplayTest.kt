package com.openandroidintelligence.assistant

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantStateFrames
import com.openandroidintelligence.conversation.assistant.AssistantWireBudget
import com.openandroidintelligence.conversation.assistant.toAssistantDto
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.workbench.FileDiffSheetTags
import com.openandroidintelligence.conversation.workbench.TurnFileChangesCardTags
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantFileChangesDisplayTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun replyWithOnlyDirectDiffShowsRetainedFilesAfterFrameTruncation() {
        val reply = assistantTurnEntryWithoutStepFiles(LATEST, "Patch applied")
        assertTruncatedAuthorityDisplayed(reply)
    }

    @Test
    fun replyWithToolChangesShowsRetainedDirectDiffWithoutTheToolsTemporaryFile() {
        val reply = assistantTurnEntryWithStepFileChange(LATEST, "src/tool-only.kt").copy(text = "Patch applied")
        assertTruncatedAuthorityDisplayed(reply)
    }

    private fun assertTruncatedAuthorityDisplayed(reply: TimelineEntry) {
        val retained = assistantSampleFileChange(FINAL_PATH)
        val excess = List(48) { index ->
            FileChangeEntry("src/" + "x".repeat(5_000) + "$index.kt", kind = FileChangeKind.MODIFY)
        }
        val state = budgetedState(listOf(reply), mapOf(LATEST to summary(listOf(retained) + excess)))
        val preview = state.turnFileChangesByGeneration.getValue(LATEST)
        assertTrue(preview.authoritativeTurnDiff && preview.filesTruncated)
        assertTrue(preview.files.size in 1 until excess.size + 1)
        val truncationNotice = RuntimeEnvironment.getApplication().getString(UiR.string.assistant_bridge_content_omitted)

        withRenderedAssistantSessionContent(compose, state, viewportHeight = 840.dp) {
            compose.onNodeWithText(truncationNotice).assertIsDisplayed()
            compose.onNodeWithText(reply.text).assertIsDisplayed()
            openFirstRetainedFile()
            compose.onNode(
                hasText("tool-only.kt") and hasAnyAncestor(hasTestTag(FileDiffSheetTags.FILE_CHIP_ROW)),
            ).assertDoesNotExist()
        }
    }

    @Test
    fun longHistoryKeepsTheLatestPatchBodyAndOpensItFromTheAssistant() {
        val old = List(6) { index -> oldSummary(index) }
        val recent = assistantSampleFileChange(FINAL_PATH)
        val summaries = (old + (LATEST to summary(listOf(recent))) + oldSummary(6)).toMap()
        val oldReplies = List(230) { index ->
            assistantTurnEntryWithoutStepFiles("history-$index", "Historical reply $index")
                .copy(timestamp = index.toLong())
        }
        val repliesWithChanges = List(7) { index ->
            assistantTurnEntryWithoutStepFiles("old-$index", "Older patch $index")
                .copy(timestamp = 230L + index)
        }
        val entries = oldReplies + repliesWithChanges + assistantTurnEntryWithoutStepFiles(LATEST, "Latest reply")
            .copy(timestamp = 238L)
        val state = budgetedState(entries, summaries)
        assertTrue(state.timelineTruncated)
        assertEquals(recent.unifiedDiff, state.turnFileChangesByGeneration.getValue(LATEST).files.single().unifiedDiff)

        withRenderedAssistantSessionContent(compose, state) {
            openFirstRetainedFile()
            compose.onNodeWithTag(FileDiffSheetTags.DIFF_LIST).assertIsDisplayed()
            compose.onNodeWithTag(FileDiffSheetTags.EMPTY_DIFF).assertDoesNotExist()
        }
    }

    private fun openFirstRetainedFile() {
        val retainedFile = hasText(FINAL_PATH.substringAfterLast('/'))
        compose.onNode(hasTestTag(TurnFileChangesCardTags.CARD) and hasAnyDescendant(retainedFile)).assertIsDisplayed()
        compose.onNode(hasTestTag(TurnFileChangesCardTags.fileRow(0)) and (retainedFile or hasAnyDescendant(retainedFile)))
            .performClick()
        compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains(FINAL_PATH)
    }

    private fun oldSummary(index: Int): Pair<String, TurnFileChangeSummary> {
        val file = assistantSampleFileChange("src/old-$index.kt")
        val prefix = "@@ -0,0 +1,1 @@\n+"
        val diff = prefix + "a".repeat(AssistantWireBudget.MAX_FILE_CHANGE_DIFF_BYTES - prefix.length - 1) + "\n"
        return "old-$index" to summary(listOf(file.copy(unifiedDiff = diff)))
    }

    private fun budgetedState(
        entries: List<TimelineEntry>,
        summaries: Map<String, TurnFileChangeSummary>,
    ): AssistantState {
        val dto = AssistantStateDto(
            connected = true,
            sessionId = "assistant-session",
            activeThread = "thread",
            generation = GenerationState.COMPLETED.name,
            generationId = LATEST,
            turnFileChangesByGeneration = summaries.mapValues { (_, summary) -> summary.toAssistantDto() },
        )
        val frame = checkNotNull(AssistantStateFrames.build("client-token", dto, entries, protectedMessageId = null))
        return checkNotNull(parseAssistantState(checkNotNull(frame.data.getString("state"))))
    }

    private fun summary(files: List<FileChangeEntry>) = TurnFileChangeSummary(
        files = files, totalAddedLines = 2, totalRemovedLines = 1, authoritativeTurnDiff = true,
    )

    private companion object {
        const val LATEST = "latest"
        const val FINAL_PATH = "src/retained.kt"
    }
}
