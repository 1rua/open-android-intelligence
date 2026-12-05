package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalOption
import com.openandroidintelligence.conversation.model.ApprovalRequest
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.TimelineEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 验证 [TimelineDisplayModel] 轮次文件变动后处理挂载，不破坏列表项数量与既有 key 契约。 */
class TimelineTurnFileChangesTest {

    private fun userEntry(key: String, text: String, generationId: String? = null) = TimelineEntry(
        key = key,
        sender = "user",
        text = text,
        isUser = true,
        timestamp = 0L,
        pendingAcceptance = false,
        batchGroupId = null,
        generationId = generationId,
    )

    private fun assistantEntry(
        key: String,
        text: String = "",
        generationId: String? = null,
        steps: List<NativeExecutionStep> = emptyList(),
        streaming: Boolean = false,
        executionFact: Boolean = false,
        executionGenerationState: GenerationState? = null,
    ) = TimelineEntry(
        key = key,
        sender = "assistant",
        text = text,
        isUser = false,
        timestamp = 0L,
        pendingAcceptance = false,
        batchGroupId = null,
        isStreaming = streaming,
        generationId = generationId,
        executionSteps = steps,
        executionFact = executionFact,
        executionGenerationState = executionGenerationState,
    )

    private fun approvalEntry(
        key: String,
        generationId: String?,
        waiting: Boolean,
    ): TimelineEntry {
        val request = ApprovalRequest(
            approvalId = ApprovalId(key),
            conversationId = null,
            command = "apply_patch",
            reason = "edit file",
            options = listOf(ApprovalOption(choice = ApprovalChoice.ONCE)),
            timeoutSeconds = 30L,
            requestedAt = 0L,
        )
        return TimelineEntry(
            key = key,
            sender = "system",
            text = "",
            isUser = false,
            timestamp = 0L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = generationId,
            approval = if (waiting) {
                ApprovalCardState.Waiting(request)
            } else {
                ApprovalCardState.Resolved(request, com.openandroidintelligence.conversation.model.ApprovalOutcome.ALLOWED_ONCE, 100L)
            },
        )
    }

    private fun editStep(
        stepId: String,
        status: NativeExecutionStatus = NativeExecutionStatus.COMPLETED,
        fileChanges: List<FileChangeEntry>,
        sourceMessageId: String? = null,
    ) = NativeExecutionStep(
        stepId = stepId,
        eventId = "evt-$stepId",
        toolName = "edit_file",
        arguments = "{}",
        output = "ok",
        status = status,
        sourceMessageId = sourceMessageId,
        fileChanges = fileChanges,
    )

    @Test
    fun attachesToTrailingFinalSingleInSplitExecutionAndPreservesSizeAndKeys() {
        val fileChange = FileChangeEntry(
            path = "src/App.kt",
            kind = FileChangeKind.MODIFY,
            addedLines = 4,
            removedLines = 1,
        )
        val withoutChanges = listOf(
            userEntry("u1", "update App.kt", generationId = "gen-1"),
            assistantEntry(
                key = "tool-1",
                generationId = "gen-1",
                executionFact = true,
                steps = listOf(editStep("call-1", fileChanges = emptyList(), sourceMessageId = "src-1")),
            ),
            assistantEntry(
                key = "ans-1",
                text = "已更新 App.kt。",
                generationId = "gen-1",
            ),
        )
        val withChanges = listOf(
            userEntry("u1", "update App.kt", generationId = "gen-1"),
            assistantEntry(
                key = "tool-1",
                generationId = "gen-1",
                executionFact = true,
                steps = listOf(editStep("call-1", fileChanges = listOf(fileChange), sourceMessageId = "src-1")),
            ),
            assistantEntry(
                key = "ans-1",
                text = "已更新 App.kt。",
                generationId = "gen-1",
            ),
        )

        val baseline = TimelineDisplayModel().build(withoutChanges, generation = GenerationState.COMPLETED, generationId = "gen-1")
        val items = TimelineDisplayModel().build(withChanges, generation = GenerationState.COMPLETED, generationId = "gen-1")

        // 严禁改变 items.size 与任何既有 key
        assertEquals(baseline.size, items.size)
        assertEquals(baseline.map { it.key }, items.map { it.key })

        assertEquals(3, items.size)
        val execution = items[1] as TimelineDisplayItem.Execution
        val finalSingle = items[2] as TimelineDisplayItem.Single
        assertNull(execution.run.turnFileChanges)
        val attached = assertNotNull(finalSingle.turnFileChanges)
        assertEquals(listOf("src/App.kt"), attached.files.map { it.path })
        assertEquals(4, attached.totalAddedLines)
        assertEquals(1, attached.totalRemovedLines)
    }

    @Test
    fun attachesToExecutionWhenTurnEndsInExecutionRun() {
        val step = editStep(
            stepId = "call-only",
            fileChanges = listOf(FileChangeEntry(path = "README.md", kind = FileChangeKind.CREATE, addedLines = 10, removedLines = 0)),
        )
        val items = TimelineDisplayModel().build(
            entries = listOf(
                assistantEntry(
                    key = "exec-1",
                    text = "<think>thinking</think>\n全部处理完毕。",
                    generationId = "gen-exec",
                    steps = listOf(step),
                ),
            ),
            generation = GenerationState.COMPLETED,
            generationId = "gen-exec",
        )

        assertEquals(1, items.size)
        val execution = items.single() as TimelineDisplayItem.Execution
        val summary = assertNotNull(execution.run.turnFileChanges)
        assertEquals(listOf("README.md"), summary.files.map { it.path })
        assertEquals(10, summary.totalAddedLines)
    }

    @Test
    fun hidesFileChangesWhileTurnIsStillActiveStreamingOrHasRunningTool() {
        val stepCompleted = editStep("call-1", NativeExecutionStatus.COMPLETED, listOf(FileChangeEntry("a.kt", kind = FileChangeKind.MODIFY, addedLines = 2)))
        val stepRunning = editStep("call-2", NativeExecutionStatus.RUNNING, listOf(FileChangeEntry("b.kt", kind = FileChangeKind.MODIFY, addedLines = 1)))

        val runningTurn = TimelineDisplayModel().build(
            listOf(assistantEntry("t1", generationId = "gen-live", executionFact = true, steps = listOf(stepCompleted))),
            generation = GenerationState.RUNNING,
            generationId = "gen-live",
        )
        assertNull((runningTurn.single() as TimelineDisplayItem.Execution).run.turnFileChanges)

        val streamingAnswer = TimelineDisplayModel().build(
            listOf(
                assistantEntry("t1", generationId = "gen-stream", executionFact = true, steps = listOf(stepCompleted)),
                assistantEntry("a1", text = "正在输出…", generationId = "gen-stream", streaming = true),
            ),
            generation = null,
        )
        assertNull((streamingAnswer[0] as TimelineDisplayItem.Execution).run.turnFileChanges)
        assertNull((streamingAnswer[1] as TimelineDisplayItem.Single).turnFileChanges)

        val runningTool = TimelineDisplayModel().build(
            listOf(assistantEntry("t1", generationId = "gen-tool", executionFact = true, steps = listOf(stepCompleted, stepRunning))),
            generation = null,
        )
        assertNull((runningTool.single() as TimelineDisplayItem.Execution).run.turnFileChanges)

        val unknownOutcome = TimelineDisplayModel().build(
            listOf(
                assistantEntry("t1", generationId = "gen-unknown", executionFact = true, steps = listOf(stepCompleted)),
                assistantEntry("a1", text = "done", generationId = "gen-unknown"),
            ),
            generation = GenerationState.OUTCOME_UNKNOWN,
            generationId = "gen-unknown",
        )
        assertNull((unknownOutcome[1] as TimelineDisplayItem.Single).turnFileChanges)

        val waitingApproval = TimelineDisplayModel().build(
            listOf(
                assistantEntry("t1", generationId = "gen-apr", executionFact = true, steps = listOf(stepCompleted)),
                approvalEntry("apr-1", generationId = "gen-apr", waiting = true),
            ),
            generation = null,
        )
        assertNull((waitingApproval[0] as TimelineDisplayItem.Execution).run.turnFileChanges)
    }

    @Test
    fun keepsPreviousCompletedTurnChangesWhileLatestTurnIsRunning() {
        val turn1Step = editStep(
            stepId = "call-turn-1",
            fileChanges = listOf(FileChangeEntry(path = "first.kt", kind = FileChangeKind.MODIFY, addedLines = 3, removedLines = 1)),
        )
        val turn2Step = editStep(
            stepId = "call-turn-2",
            fileChanges = listOf(FileChangeEntry(path = "second.kt", kind = FileChangeKind.CREATE, addedLines = 5, removedLines = 0)),
        )
        val items = TimelineDisplayModel().build(
            entries = listOf(
                userEntry("u1", "turn 1", generationId = "gen-1"),
                assistantEntry("t1", generationId = "gen-1", executionFact = true, steps = listOf(turn1Step)),
                assistantEntry("a1", text = "第一轮完成", generationId = "gen-1"),
                userEntry("u2", "turn 2", generationId = "gen-2"),
                assistantEntry("t2", generationId = "gen-2", executionFact = true, steps = listOf(turn2Step)),
            ),
            generation = GenerationState.RUNNING,
            generationId = "gen-2",
        )

        val turn1Final = items.filterIsInstance<TimelineDisplayItem.Single>().first { it.entry.key == "a1" }
        val turn2Exec = items.filterIsInstance<TimelineDisplayItem.Execution>().last()
        assertEquals(listOf("first.kt"), assertNotNull(turn1Final.turnFileChanges).files.map { it.path })
        assertNull(turn2Exec.run.turnFileChanges)
    }

    @Test
    fun mergesMultiSegmentTurnAndPrefersAuthoritativeTurnDiff() {
        val stepA = editStep(
            stepId = "call-a",
            fileChanges = listOf(FileChangeEntry(path = "a.kt", kind = FileChangeKind.MODIFY, addedLines = 1, removedLines = 0)),
        )
        val stepB = editStep(
            stepId = "call-b",
            fileChanges = listOf(FileChangeEntry(path = "b.kt", kind = FileChangeKind.MODIFY, addedLines = 2, removedLines = 1)),
        )
        val entries = listOf(
            assistantEntry("t-a", generationId = "gen-multi", executionFact = true, steps = listOf(stepA)),
            approvalEntry("apr-resolved", generationId = "gen-multi", waiting = false),
            assistantEntry("t-b", generationId = "gen-multi", executionFact = true, steps = listOf(stepB)),
            assistantEntry("final-msg", text = "两段修改均已完成", generationId = "gen-multi"),
        )

        val fromSteps = TimelineDisplayModel().build(entries, generation = GenerationState.COMPLETED, generationId = "gen-multi")
        val finalSingle = fromSteps.last() as TimelineDisplayItem.Single
        assertEquals(listOf("a.kt", "b.kt"), assertNotNull(finalSingle.turnFileChanges).files.map { it.path })
        assertTrue(fromSteps.dropLast(1).all { item ->
            when (item) {
                is TimelineDisplayItem.Execution -> item.run.turnFileChanges == null
                is TimelineDisplayItem.Single -> item.turnFileChanges == null
                is TimelineDisplayItem.Question -> true
            }
        })

        // 当提供权威整轮 Diff 时，优先使用权威结果
        val authoritative = TurnFileChangeSummary(
            files = listOf(FileChangeEntry(path = "net.kt", kind = FileChangeKind.RENAME, oldPath = "old.kt", addedLines = 6, removedLines = 2)),
            totalAddedLines = 6,
            totalRemovedLines = 2,
            authoritativeTurnDiff = true,
        )
        val fromAuthoritative = TimelineDisplayModel().build(
            entries = entries,
            generation = GenerationState.COMPLETED,
            generationId = "gen-multi",
            turnFileChangesByGeneration = mapOf("gen-multi" to authoritative),
        )
        val authAttached = assertNotNull((fromAuthoritative.last() as TimelineDisplayItem.Single).turnFileChanges)
        assertEquals(listOf("net.kt"), authAttached.files.map { it.path })
        assertTrue(authAttached.authoritativeTurnDiff)
    }

    @Test
    fun omitsCardWhenNoChangesFailedOnlyOrCancelledOut() {
        val failedStep = editStep(
            stepId = "call-fail",
            status = NativeExecutionStatus.FAILED,
            fileChanges = listOf(FileChangeEntry(path = "bad.kt", kind = FileChangeKind.MODIFY, addedLines = 3)),
        )
        val cancelOutA = editStep(
            stepId = "call-create",
            fileChanges = listOf(FileChangeEntry(path = "temp.kt", kind = FileChangeKind.CREATE, addedLines = 5)),
        )
        val cancelOutB = editStep(
            stepId = "call-delete",
            fileChanges = listOf(FileChangeEntry(path = "temp.kt", kind = FileChangeKind.DELETE, removedLines = 5)),
        )

        val items = TimelineDisplayModel().build(
            entries = listOf(
                assistantEntry("t1", generationId = "gen-empty", executionFact = true, steps = listOf(failedStep, cancelOutA, cancelOutB)),
                assistantEntry("a1", text = "没有净改动", generationId = "gen-empty"),
            ),
            generation = GenerationState.COMPLETED,
            generationId = "gen-empty",
        )

        assertTrue(items.all { item ->
            when (item) {
                is TimelineDisplayItem.Execution -> item.run.turnFileChanges == null
                is TimelineDisplayItem.Single -> item.turnFileChanges == null
                is TimelineDisplayItem.Question -> true
            }
        })
    }

    @Test
    fun attachesForUnboundTurnWithoutGenerationId() {
        val step = editStep(
            stepId = "unbound-1",
            fileChanges = listOf(FileChangeEntry(path = "legacy.kt", kind = FileChangeKind.MODIFY, addedLines = 2, removedLines = 2)),
        )
        val items = TimelineDisplayModel().build(
            entries = listOf(
                userEntry("u1", "legacy prompt"),
                assistantEntry("t1", executionFact = true, steps = listOf(step)),
                assistantEntry("a1", text = "改好了"),
            ),
        )

        val exec = items.last() as TimelineDisplayItem.Execution
        val summary = assertNotNull(exec.run.turnFileChanges)
        assertEquals(listOf("legacy.kt"), summary.files.map { it.path })
    }

    @Test
    fun insertsStandalonePureDiffItemInChronologicalOrderAndHidesWhileStreaming() {
        val diffOne = TurnFileChangeSummary(
            files = listOf(FileChangeEntry(path = "src/PureOne.kt", kind = FileChangeKind.MODIFY, addedLines = 3, removedLines = 1)),
            totalAddedLines = 3,
            totalRemovedLines = 1,
            authoritativeTurnDiff = true,
        )
        val diffTwo = TurnFileChangeSummary(
            files = listOf(FileChangeEntry(path = "src/PureTwo.kt", kind = FileChangeKind.CREATE, addedLines = 5, removedLines = 0)),
            totalAddedLines = 5,
            totalRemovedLines = 0,
            authoritativeTurnDiff = true,
        )
        val entries = listOf(
            userEntry("u1", "apply first patch", generationId = "gen-pure-1"),
            userEntry("u2", "apply second patch", generationId = "gen-pure-2"),
        )

        // 第二轮仍在流式生成时，已结束的第一轮纯 Diff 应插入在 u1 与 u2 之间，第二轮暂不显示
        val whileSecondActive = TimelineDisplayModel().build(
            entries = entries,
            generation = GenerationState.RUNNING,
            generationId = "gen-pure-2",
            turnFileChangesByGeneration = linkedMapOf("gen-pure-1" to diffOne, "gen-pure-2" to diffTwo),
        )
        assertEquals(listOf("u1", "turn-file-changes:gen-pure-1", "u2"), whileSecondActive.map { it.key })
        val firstStandalone = whileSecondActive[1] as TimelineDisplayItem.Single
        assertEquals("", firstStandalone.entry.text)
        assertEquals(listOf("src/PureOne.kt"), assertNotNull(firstStandalone.turnFileChanges).files.map { it.path })

        // 第二轮完成后，两轮纯 Diff 均按时间顺序落位
        val afterSecondCompleted = TimelineDisplayModel().build(
            entries = entries,
            generation = GenerationState.COMPLETED,
            generationId = "gen-pure-2",
            turnFileChangesByGeneration = linkedMapOf("gen-pure-1" to diffOne, "gen-pure-2" to diffTwo),
        )
        assertEquals(
            listOf("u1", "turn-file-changes:gen-pure-1", "u2", "turn-file-changes:gen-pure-2"),
            afterSecondCompleted.map { it.key },
        )
        val secondStandalone = afterSecondCompleted[3] as TimelineDisplayItem.Single
        assertEquals(listOf("src/PureTwo.kt"), assertNotNull(secondStandalone.turnFileChanges).files.map { it.path })
    }

    @Test
    fun pureDiffTurnAttachesToBlankAssistantEntryAndSupportsEmptyEntriesList() {
        val diff = TurnFileChangeSummary(
            files = listOf(FileChangeEntry(path = "src/Silent.kt", kind = FileChangeKind.MODIFY, addedLines = 2, removedLines = 0)),
            totalAddedLines = 2,
            totalRemovedLines = 0,
            authoritativeTurnDiff = true,
        )
        val blankEntryItems = TimelineDisplayModel().build(
            entries = listOf(
                userEntry("u1", "edit silently", generationId = "gen-blank"),
                assistantEntry("a-blank", text = "", generationId = "gen-blank", executionGenerationState = GenerationState.COMPLETED),
            ),
            generation = GenerationState.COMPLETED,
            generationId = "gen-blank",
            turnFileChangesByGeneration = mapOf("gen-blank" to diff),
        )
        assertEquals(listOf("u1", "a-blank"), blankEntryItems.map { it.key })
        assertEquals(listOf("src/Silent.kt"), assertNotNull((blankEntryItems[1] as TimelineDisplayItem.Single).turnFileChanges).files.map { it.path })

        // 即使 entries 为空，已结束的纯 Diff 轮次仍应展示，活跃流式轮次不提前展示
        val activeOnly = TimelineDisplayModel().build(
            entries = emptyList(),
            generation = GenerationState.RUNNING,
            generationId = "gen-only",
            turnFileChangesByGeneration = mapOf("gen-only" to diff),
        )
        assertTrue(activeOnly.isEmpty())

        val finishedOnly = TimelineDisplayModel().build(
            entries = emptyList(),
            generation = GenerationState.COMPLETED,
            generationId = "gen-only",
            turnFileChangesByGeneration = mapOf("gen-only" to diff),
        )
        assertEquals(listOf("turn-file-changes:gen-only"), finishedOnly.map { it.key })
        assertEquals(listOf("src/Silent.kt"), assertNotNull((finishedOnly.single() as TimelineDisplayItem.Single).turnFileChanges).files.map { it.path })
    }
}
