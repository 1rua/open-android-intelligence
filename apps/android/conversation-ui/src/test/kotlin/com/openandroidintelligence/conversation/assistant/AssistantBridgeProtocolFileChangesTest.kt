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
    private val changedLine = "🙂".repeat(750)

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
        val expected = change.copy(addedLines = 1, removedLines = 0, unifiedDiff = null, newText = null, diffBodyTruncated = true)
        assertEquals(listOf(expected), decoded.executionSteps.single().fileChanges)
        val tool = decoded.timelineSteps.single() as ExecutionTimelineStep.ToolCallStep
        assertEquals(listOf(expected), tool.step.fileChanges)
    }

    @Test
    fun oversizedSingleHunkKeepsChangedLinesAndOriginalCounts() {
        val firstLine = "+first change\n"
        val patch = "--- /dev/null\n+++ b/single.txt\n@@ -0,0 +1,200 @@\n" + firstLine +
            ("+" + changedLine + "\n").repeat(199)
        val decoded = roundTripSinglePatch("single.txt", patch)
        val preview = decodeTurnFileChanges(decoded).getValue("turn").files.single()
        val body = requireNotNull(preview.unifiedDiff)

        assertTrue(decoded.bridgeContentOmitted)
        assertTrue(preview.diffBodyTruncated)
        assertEquals(200, preview.addedLines)
        assertEquals(0, preview.removedLines)
        assertTrue(body.lineSequence().any { it == firstLine.trimEnd() })
        assertTrue(patch.startsWith(body) && body.endsWith('\n'))
        assertTrue(body.sizeInBytes() <= 8 * 1024)
    }

    @Test
    fun diffPreviewKeepsCrLfAndDoesNotSplitAtALiteralCarriageReturn() {
        val header = "--- /dev/null\r\n+++ b/carriage.txt\r\n@@ -0,0 +1,2 @@\r\n"
        val keptLine = "+kept\r@@ literal\r\n"
        val cutLine = "+cut\r@@ " + "x".repeat(8 * 1024) + "\r\n"
        val decoded = roundTripSinglePatch("carriage.txt", header + keptLine + cutLine)
        val preview = decodeTurnFileChanges(decoded).getValue("turn").files.single()

        assertEquals(header + keptLine, preview.unifiedDiff)
        assertTrue(preview.diffBodyTruncated)
        assertTrue(decoded.bridgeContentOmitted)
    }

    private fun roundTripSinglePatch(path: String, patch: String): AssistantStateDto {
        val file = AssistantFileChangeDto(path = path, kind = "CREATE", unifiedDiff = patch)
        val summary = AssistantTurnFileChangeSummaryDto(files = listOf(file), authoritativeTurnDiff = true)
        return requireNotNull(decodeState(encodeState(AssistantStateDto(turnFileChangesByGeneration = mapOf("turn" to summary)))))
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
        assertTrue(decoded.bridgeContentOmitted)
        assertEquals(files(AssistantWireBudget.applyFileChangesBudget(state)), actualFiles)
        assertEquals(originalFiles.map { it.withoutBodies() }, actualFiles.map { it.withoutBodies() })
        val bodyBytes = actualFiles.sumOf { it.unifiedDiff.sizeInBytes() + it.oldText.sizeInBytes() + it.newText.sizeInBytes() }
        assertTrue(bodyBytes in 1..AssistantWireBudget.MAX_FRAME_FILE_CHANGES_BYTES)
        assertTrue(payload.length * Char.SIZE_BYTES < 256 * 1024)
        assertTrue(actualFiles.any { it.unifiedDiff == null })
        actualFiles.zip(originalFiles).forEach { (actual, original) ->
            assertNull(actual.oldText)
            assertNull(actual.newText)
            assertTrue(actual.diffBodyTruncated)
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
    fun currentAndLastCompletedRoundsGetBodiesBeforeOlderEntriesDespiteSummaryInsertionOrder() {
        val current = "current"
        val latestCompleted = "latest-completed"
        val older = (0 until 7).associate { index -> "old-$index" to fullBudgetSummary("old-$index") }
        val newest = AssistantTurnFileChangeSummaryDto(
            listOf(AssistantFileChangeDto(path = "latest.kt", kind = "MODIFY", unifiedDiff = "@@ -1 +1 @@\n-old\n+latest\n")),
            totalAddedLines = 1, totalRemovedLines = 1, authoritativeTurnDiff = true,
        )
        val state = AssistantStateDto(
            generationId = current,
            timeline = older.keys.map(::entry) + AssistantTimelineEntryDto(id = latestCompleted, generationId = latestCompleted),
            turnFileChangesByGeneration = older + (latestCompleted to newest) + (current to fullBudgetSummary(current)),
        )

        val decoded = requireNotNull(decodeState(encodeState(state)))
        val summaries = decoded.turnFileChangesByGeneration

        assertEquals(fullBudgetSummary(current).files.single().unifiedDiff, summaries.getValue(current).files.single().unifiedDiff)
        assertEquals(newest.files.single().unifiedDiff, summaries.getValue(latestCompleted).files.single().unifiedDiff)
        assertTrue(summaries.getValue("old-0").files.single().unifiedDiff == null)
    }

    private fun fullBudgetSummary(id: String): AssistantTurnFileChangeSummaryDto {
        val prefix = "@@ -0,0 +1,1 @@\n+"
        val body = prefix + "x".repeat(AssistantWireBudget.MAX_FILE_CHANGE_DIFF_BYTES - prefix.length - 1) + "\n"
        return AssistantTurnFileChangeSummaryDto(
            listOf(AssistantFileChangeDto(path = "$id.kt", kind = "CREATE", unifiedDiff = body, addedLines = 1, removedLines = 0)),
            totalAddedLines = 1, totalRemovedLines = 0, authoritativeTurnDiff = true,
        )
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
        assertEquals(largeTexts.copy(addedLines = 1, removedLines = 1).withoutBodies(), large)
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

    @Test
    fun oversizedMetadataKeepsRecentTurnsAndExplicitEmptyAuthoritativeDiff() {
        val changes = (0 until 100).associate { turn -> "turn-$turn" to longPathSummary(turn) } +
            ("turn-empty" to AssistantTurnFileChangeSummaryDto(authoritativeTurnDiff = true))
        val timeline = changes.map { (generation, summary) ->
            val tool = AssistantExecutionStepDto(fileChanges = summary.files)
            AssistantTimelineEntryDto(
                id = generation, generationId = generation,
                executionSteps = listOf(tool), timelineSteps = listOf(AssistantTimelineStepDto("tool_call", "edit", tool = tool)),
            )
        }
        val state = AssistantStateDto(generationId = "turn-empty", timeline = timeline, turnFileChangesByGeneration = changes)

        val payload = encodeState(state)
        val decoded = requireNotNull(decodeState(payload))

        assertEquals(payload, encodeState(state))
        assertTrue(payload.length * Char.SIZE_BYTES < 512 * 1024)
        assertTrue(decoded.timelineTruncated)
        assertEquals("turn-empty", decoded.timeline.last().generationId)
        assertEquals(changes.getValue("turn-empty"), decoded.turnFileChangesByGeneration["turn-empty"])
        assertEquals(changes.getValue("turn-99").files.map { it.withoutBodies() },
            decoded.turnFileChangesByGeneration.getValue("turn-99").files)
        assertFalse(decoded.turnFileChangesByGeneration.containsKey("turn-0"))
        assertFalse(decoded.timeline.any { it.generationId == "turn-0" })
        assertTrue(files(decoded).all { it == it.withoutBodies() })
    }

    @Test
    fun wholeFrameRemovesDiffBodiesBeforeDroppingHistoryThatStillFits() {
        val summary = AssistantTurnFileChangeSummaryDto((0 until 8).map { file("$it") }, 192, 8, true)
        val timeline = listOf(
            AssistantTimelineEntryDto(id = "older", text = "a".repeat(245_000)),
            AssistantTimelineEntryDto(id = "latest", generationId = "turn"),
        )
        val state = AssistantStateDto(timeline = timeline, turnFileChangesByGeneration = mapOf("turn" to summary))

        val decoded = requireNotNull(decodeState(encodeState(state)))

        assertEquals(timeline, decoded.timeline)
        assertFalse(decoded.timelineTruncated)
        assertEquals(summary.copy(files = summary.files.map { it.withoutBodies() }),
            decoded.turnFileChangesByGeneration.getValue("turn"))
    }

    @Test
    fun aSingleOversizedTurnKeepsAuthorityAndMarksIncompleteFileList() {
        val summary = longPathSummary(0).copy(files = (0 until 40).map { index ->
            AssistantFileChangeDto(path = "$index/" + "\\".repeat(6_000), addedLines = 1, removedLines = 0)
        })
        val state = AssistantStateDto(generationId = "turn", turnFileChangesByGeneration = mapOf("turn" to summary))

        val payload = encodeState(state)
        val decoded = requireNotNull(decodeState(payload))
        val preview = decoded.turnFileChangesByGeneration.getValue("turn")

        assertTrue(payload.length * Char.SIZE_BYTES < 512 * 1024)
        assertTrue(preview.files.size in 1 until summary.files.size)
        assertTrue(preview.authoritativeTurnDiff)
        assertTrue(preview.filesTruncated)
        assertTrue(decoded.bridgeContentOmitted)
        assertEquals(summary.files.take(preview.files.size), preview.files)
    }

    @Test
    fun wholeFrameCountsEscapedTextOutsideFileChanges() {
        val state = AssistantStateDto(
            sessionId = "session",
            timeline = listOf(AssistantTimelineEntryDto(id = "latest", text = "hello")),
            notice = AssistantNoticeDto("TEST", "\n".repeat(200_000)),
        )

        val payload = encodeState(state)
        val decoded = requireNotNull(decodeState(payload))

        assertTrue(payload.length * Char.SIZE_BYTES < 512 * 1024)
        assertEquals(state.sessionId, decoded.sessionId)
        assertEquals(state.timeline, decoded.timeline)
    }

    private fun longPathSummary(turn: Int) = AssistantTurnFileChangeSummaryDto(
        files = (0 until 40).map { index ->
            file("$turn/$index").copy(
                path = "$turn/$index/" + "a".repeat(160), oldPath = "$turn/$index/" + "b".repeat(160),
                unifiedDiff = "@@ -1 +1 @@\n-old\n+new\n",
            )
        },
        totalAddedLines = 40, totalRemovedLines = 40, authoritativeTurnDiff = true,
    )

    private fun file(id: String) = AssistantFileChangeDto(
        path = "src/$id.txt",
        oldPath = "old/$id.txt",
        kind = "RENAME",
        addedLines = 24,
        removedLines = 1,
        unifiedDiff = "--- a/old/$id.txt\n+++ b/src/$id.txt\n@@ -1 +1 @@\n-$changedLine\n+$changedLine\n" +
            "@@ -5,0 +6,23 @@\n" + "+$changedLine\n".repeat(23),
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

    private fun AssistantFileChangeDto.withoutBodies() =
        copy(unifiedDiff = null, oldText = null, newText = null, diffBodyTruncated = true)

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
