package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalRequest
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveExecutionToolTest : ExecutionProcessComposeFixture() {
    @Test
    fun `聚合执行段中新增实时工具逐帧撑开布局并在身份交接时保留展开态`() {
        assertLiveToolEntrance(aggregate = true)
    }

    @Test
    fun `迟到的审批拆开过程段后工具仍显示累计耗时`() =
        assertToolTimingAcrossTimelineChange(insertApproval = true, promoteTurn = false)

    @Test
    fun `临时轮次直接切换为正式终态后工具仍显示已观察耗时`() =
        assertToolTimingAcrossTimelineChange(insertApproval = false, promoteTurn = true)

    @Test
    fun `审批拆段与轮次升级同时发生后工具仍显示累计耗时`() =
        assertToolTimingAcrossTimelineChange(insertApproval = true, promoteTurn = true)

    private fun assertToolTimingAcrossTimelineChange(insertApproval: Boolean, promoteTurn: Boolean) {
        val turn = ToolTimingTurn(promoteTurn)
        turn.mount()
        compose.onNodeWithText("2 次工具调用").assertIsDisplayed()
        val toolCard = compose.onNodeWithText("[bash]")
        if (insertApproval) {
            val sourceId = turn.confirmedSecond.executionSteps.single().sourceMessageId
            val secondProcess = hasTestTag(processRevealKey("execution:${turn.generationId}:$sourceId"))
            compose.onNode(secondProcess).assertDoesNotExist()
            compose.runOnIdle {
                turn.now = 1_400L
                turn.entries = listOf(turn.confirmedFirst, turn.approval, turn.confirmedSecond)
            }
            compose.onNodeWithTag(ApprovalCardTags.ROOT).assertExists()
            compose.onAllNodesWithText("1 次工具调用").assertCountEquals(2)
            compose.onNode(hasAnyAncestor(secondProcess) and hasText("1 次工具调用"))
                .performScrollTo().performClick()
            toolCard.performScrollTo().assertIsDisplayed()
        }

        compose.runOnIdle {
            turn.now = 3_500L
            val completed = turn.confirmedSecond.copy(
                executionSteps = listOf(turn.confirmedSecond.executionSteps.single().copy(
                    status = NativeExecutionStatus.COMPLETED,
                    output = "执行结果",
                )),
            )
            turn.entries = if (insertApproval) listOf(turn.confirmedFirst, turn.approval, completed) else listOf(turn.confirmedFirst, completed)
        }
        if (!insertApproval) compose.onNodeWithText("2 次工具调用").performClick()
        toolCard.performScrollTo()
        toolCard.assertTextContains("已完成 · 3.5 秒").assertIsDisplayed()
    }

    private inner class ToolTimingTurn(private val promoteTurn: Boolean) {
        val generationId = "real-turn"
        val initialGenerationId = if (promoteTurn) "request:turn" else generationId
        val firstTool = NativeExecutionStep(
            "call-first", "event-first", "read_file", "{}",
            status = NativeExecutionStatus.COMPLETED, sourceMessageId = "source-first",
        )
        val secondTool = NativeExecutionStep(
            "call-second", "event-second", "bash", "{}",
            status = NativeExecutionStatus.RUNNING, sourceMessageId = "source-second",
        )
        val first = assistantEntry("fact-first", "", generationId = initialGenerationId, executionSteps = listOf(firstTool))
            .copy(executionFact = true)
        val second = assistantEntry("fact-second", "", generationId = initialGenerationId, executionSteps = listOf(secondTool))
            .copy(executionFact = true)
        fun TimelineEntry.promote(): TimelineEntry = if (promoteTurn) copy(
            key = "confirmed-$key",
            generationId = this@ToolTimingTurn.generationId,
            executionSteps = executionSteps.map { it.copy(sourceMessageId = "confirmed-${it.sourceMessageId}") },
        ) else this
        val confirmedFirst = first.promote()
        val confirmedSecond = second.promote()
        val approval = TimelineEntry(
            "late-approval", "system", "", false, 0L, false, null,
            approval = ApprovalCardState.Waiting(ApprovalRequest(
                approvalId = ApprovalId("late-approval"), conversationId = null,
                command = "需要审批的命令", reason = "", options = emptyList(), timeoutSeconds = 30L, requestedAt = 0L,
            )),
        )
        var entries by mutableStateOf(listOf(first, second))
        var now = 0L
        val timing = ExecutionTimingStore { now }

        fun mount() {
            compose.setContent {
                val items = rememberTimelineDisplayItems(entries)
                CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                    MaterialTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            items.forEach { item ->
                                key(item.key) { TimelineDisplayRow(item, onDecide = { _, _ -> }, timing = timing) }
                            }
                        }
                    }
                }
            }
        }
    }

    // 单消息外层是不等圆角气泡，使用原生图形执行裁切区域内的真实点击。
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `单消息直渲中新增实时工具逐帧撑开布局并在状态更新时保留展开态`() {
        assertLiveToolEntrance(aggregate = false)
    }

    private fun assertLiveToolEntrance(aggregate: Boolean) {
        val turn = LiveTurn(aggregate)
        turn.mount()
        fun afterProcessTop() = compose.onNodeWithTag("after-process").fetchSemanticsNode().boundsInRoot.top

        compose.onNodeWithText("[read_file]").assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").performClick()
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        val oldTop = afterProcessTop()

        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            turn.entry = turn.entry.copy(
                executionSteps = listOf(turn.existing, turn.fresh),
                presentation = StreamPresentationMetadata(turn.live, 2, mapOf("existing" to turn.snapshot, "fresh" to turn.live)),
            )
        }
        val tops = List(8) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            afterProcessTop()
        }
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("[bash]").assertIsDisplayed()
        val fullTop = afterProcessTop()
        assertTrue(tops.filter { it > oldTop && it < fullTop }.distinct().size > 1,
            "新工具应逐帧为下方内容让位，初始=$oldTop，逐帧=$tops，最终=$fullTop")

        compose.onNodeWithText("[bash]").performClick()
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("ls").assertIsDisplayed()
        compose.runOnIdle {
            turn.entry = turn.entry.copy(
                key = if (aggregate) "authoritative-turn" else turn.entry.key,
                generationId = "turn-authoritative",
                executionSteps = listOf(turn.existing, turn.fresh.copy(
                    stepId = "fresh", status = NativeExecutionStatus.COMPLETED, output = "调用结果",
                )),
            )
        }
        compose.onNodeWithText("调用结果").assertIsDisplayed()
        compose.onAllNodesWithText("[bash]").assertCountEquals(1)
        assertEquals(emptySet(), turn.tracker.snapshotPendingKeys())
    }

    private inner class LiveTurn(private val aggregate: Boolean) {
        val existing = NativeExecutionStep("existing", "event-existing", "read_file", "first")
        val fresh = NativeExecutionStep(" fresh ", "event-fresh", "bash", "ls", status = NativeExecutionStatus.RUNNING)
        val snapshot = StreamPresentationOrigin.SNAPSHOT
        val live = StreamPresentationOrigin.LIVE
        var entry by mutableStateOf(assistantEntry(
            key = "tool-turn",
            text = "",
            generationId = "request:tool-turn",
            executionSteps = listOf(existing),
        ).copy(presentation = StreamPresentationMetadata(snapshot, 1, mapOf("existing" to snapshot))))
        val tracker = ToolCardRevealTracker(clockMillis = { 0L })
        val timing = ExecutionTimingStore { 0L }

        fun mount() {
            compose.setContent {
                val item = if (aggregate) {
                    rememberTimelineDisplayItems(listOf(entry)).single()
                } else {
                    TimelineDisplayItem.Single(entry)
                }
                remember(item) { tracker.sync(listOf(item)) }
                CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                    MaterialTheme {
                        Column {
                            key(item.key) {
                                TimelineDisplayRow(item, { _, _ -> }, timing, toolCardRevealTracker = tracker)
                            }
                            Text("下方内容", Modifier.testTag("after-process"))
                        }
                    }
                }
            }
        }
    }
}
