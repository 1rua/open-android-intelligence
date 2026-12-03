package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** TurnFileChanges 的序列化往返、正文预算与补丁截断回归。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantBridgeProtocolFileChangesTest {
    private val changedLine = "🙂".repeat(400)

    @Test
    fun oversizedFileDiffKeepsMetadataAndComputesCountsBeforeClearingBodies() {
        val content = "x".repeat(300_000)
        val change = FileChangeEntry(
            path = "src/big.txt",
            kind = FileChangeKind.CREATE,
            unifiedDiff = "--- /dev/null\n+++ b/src/big.txt\n@@ -0,0 +1,1 @@\n+$content",
            newText = content,
            sourceStepId = "edit",
        )
        val step = NativeExecutionStep("edit", "event", "apply_patch", "{}", fileChanges = listOf(change))
        val entry = assistantEntry("message", "reply").copy(
            executionSteps = listOf(step),
            timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(step)),
        )
        val previous = assistantEntry("previous", "earlier reply")
        val (budgeted, dropped) = AssistantWireBudget.applyBudget(listOf(previous, entry))
        assertFalse("裁剪补丁正文后，不需要丢弃之前的消息", dropped)
        assertEquals(listOf(previous.key, entry.key), budgeted.map { it.key })

        val payload = encodeState(AssistantStateDto(timeline = listOf(entry.toDto())))

        assertTrue("单行大补丁不能进入 Binder 帧", payload.length * Char.SIZE_BYTES < 32 * 1024)
        val decoded = decodeTimeline(requireNotNull(decodeState(payload))).single()
        val expected = change.copy(addedLines = 1, removedLines = 0, unifiedDiff = null, newText = null)
        assertEquals(listOf(expected), decoded.executionSteps.single().fileChanges)
        val tool = decoded.timelineSteps.single() as ExecutionTimelineStep.ToolCallStep
        assertEquals(listOf(expected), tool.step.fileChanges)
    }

    @Test
    fun fileBodiesShareOneUtf8BudgetAcrossGenerationsAndTimelineSteps() {
        // 首条变更行也需要足够长，让后续文件在整帧预算不足时只能保留元数据。
        val state = AssistantStateDto(
            timeline = listOf(entry("first"), entry("second")),
            turnFileChangesByGeneration = mapOf(
                "first" to AssistantTurnFileChangeSummaryDto(listOf(file("summary-first")), 24, 1, true),
                "second" to AssistantTurnFileChangeSummaryDto(listOf(file("summary-second")), 24, 1, true),
                "empty" to AssistantTurnFileChangeSummaryDto(authoritativeTurnDiff = true),
            ),
        )
        val originalFiles = files(state)
        assertTrue(originalFiles.sumOf { it.unifiedDiff.sizeInBytes() } > 200 * 1024)

        val payload = encodeState(state)
        val decoded = requireNotNull(decodeState(payload))
        val actualFiles = files(decoded)
        assertEquals(files(AssistantWireBudget.applyFileChangesBudget(state)), actualFiles)
        assertEquals(originalFiles.map { it.withoutBodies() }, actualFiles.map { it.withoutBodies() })
        val bodyBytes = actualFiles.sumOf { it.unifiedDiff.sizeInBytes() + it.oldText.sizeInBytes() + it.newText.sizeInBytes() }
        assertTrue(bodyBytes in 1..AssistantWireBudget.MAX_FRAME_FILE_CHANGES_BYTES)
        assertTrue(payload.length * Char.SIZE_BYTES < 256 * 1024)
        assertTrue(actualFiles.any { it.unifiedDiff == null })
        actualFiles.zip(originalFiles).forEach { (actual, original) ->
            assertNull(actual.oldText)
            assertNull(actual.newText)
            actual.unifiedDiff?.let { diff ->
                assertTrue(diff.sizeInBytes() <= AssistantWireBudget.MAX_FILE_CHANGE_DIFF_BYTES)
                assertTrue(requireNotNull(original.unifiedDiff).startsWith(diff))
                assertTrue(diff.endsWith('\n'))
            }
        }
        val metadataOnly = AssistantWireBudget.applyFileChangesBudget(state, metadataOnly = true)
        assertEquals(originalFiles.map { it.withoutBodies() }, files(metadataOnly))
        assertEquals(state.turnFileChangesByGeneration.getValue("empty"), metadataOnly.turnFileChangesByGeneration.getValue("empty"))
    }

    @Test
    fun rawFileTextsAreKeptTogetherWithinThePerFileBudget() {
        val largeTexts = AssistantFileChangeDto(
            path = "large.txt", kind = "MODIFY", oldText = "€".repeat(2_000), newText = "🙂".repeat(2_000),
        )
        val smallTexts = AssistantFileChangeDto(path = "small.txt", kind = "MODIFY", oldText = "null", newText = "")
        val state = AssistantStateDto(turnFileChangesByGeneration = mapOf(
            "turn" to AssistantTurnFileChangeSummaryDto(files = listOf(largeTexts, smallTexts)),
        ))

        val (large, small) = requireNotNull(decodeState(encodeState(state))).turnFileChangesByGeneration.getValue("turn").files
        assertEquals(largeTexts.copy(addedLines = 1, removedLines = 1, oldText = null, newText = null), large)
        assertEquals(smallTexts.copy(addedLines = 0, removedLines = 1), small)
    }

    @Test
    fun authoritativeTurnFileChangesRoundTripAndLegacyFramesDefaultToEmpty() {
        val summary = TurnFileChangeSummary(
            files = listOf(FileChangeEntry(
                path = "src/greeting.txt", kind = FileChangeKind.CREATE, addedLines = 1, removedLines = 0,
                unifiedDiff = "--- /dev/null\n+++ b/src/greeting.txt\n@@ -0,0 +1 @@\n+hello\n", sourceStepId = "edit",
            )),
            totalAddedLines = 1,
            totalRemovedLines = 0,
            authoritativeTurnDiff = true,
        )
        val changes = mapOf("turn-1" to summary, "turn-empty" to TurnFileChangeSummary(emptyList(), null, null, true))
        val wire = changes.mapValues { (_, value) -> value.toAssistantDto() }

        val payload = encodeState(AssistantStateDto(turnFileChangesByGeneration = wire))
        val decoded = requireNotNull(decodeState(payload))
        assertEquals(wire, decoded.turnFileChangesByGeneration)
        assertEquals(changes, decodeTurnFileChanges(decoded))
        assertEquals(0, JSONObject(payload).getJSONObject("turnFileChangesByGeneration").getJSONObject("turn-empty").getJSONArray("files").length())
        assertTrue(decodeTurnFileChanges(requireNotNull(decodeState("""{"version":2,"connected":true}"""))).isEmpty())
    }

    private fun file(id: String) = AssistantFileChangeDto(
        path = "src/$id.txt",
        oldPath = "old/$id.txt",
        kind = "RENAME",
        addedLines = 24,
        removedLines = 1,
        unifiedDiff = "--- a/old/$id.txt\n+++ b/src/$id.txt\n@@ -1 +1,24 @@\n-$changedLine\n" +
            "+$changedLine\n".repeat(24),
        oldText = changedLine,
        newText = "duplicated text",
        sourceStepId = "edit-$id",
    )

    private fun entry(turn: String) = AssistantTimelineEntryDto(
        id = "reply-$turn",
        generationId = turn,
        executionSteps = listOf(AssistantExecutionStepDto(fileChanges = listOf(file("flat-$turn-1"), file("flat-$turn-2")))),
        timelineSteps = listOf(AssistantTimelineStepDto(
            kind = "tool_call", stepId = "edit-$turn",
            tool = AssistantExecutionStepDto(fileChanges = listOf(file("tool-$turn-1"), file("tool-$turn-2"))),
        )),
    )

    private fun files(state: AssistantStateDto): List<AssistantFileChangeDto> =
        state.turnFileChangesByGeneration.values.flatMap { it.files } + state.timeline.flatMap { entry ->
            entry.executionSteps.flatMap { it.fileChanges } + entry.timelineSteps.flatMap { it.tool?.fileChanges.orEmpty() }
        }

    private fun AssistantFileChangeDto.withoutBodies() = copy(unifiedDiff = null, oldText = null, newText = null)

    private fun String?.sizeInBytes() = orEmpty().toByteArray(Charsets.UTF_8).size

    private fun assistantEntry(
        key: String,
        text: String,
        streaming: Boolean = false,
    ): TimelineEntry = TimelineEntry(
        key = key,
        sender = "assistant",
        text = text,
        isUser = false,
        timestamp = 0L,
        pendingAcceptance = false,
        batchGroupId = null,
        isStreaming = streaming,
    )
}
