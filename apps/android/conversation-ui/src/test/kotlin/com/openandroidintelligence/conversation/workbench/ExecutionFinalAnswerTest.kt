package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExecutionFinalAnswerTest : ExecutionProcessComposeFixture() {
    @Test
    fun `流式到终答持续使用同一张默认收起的过程卡`() {
        val toolOneRunning = NativeExecutionStep("s1", "ev1", "read_file", """{"path":"a.kt"}""", null, NativeExecutionStatus.RUNNING, 1L)
        val toolOneDone = toolOneRunning.copy(output = "ok-a", status = NativeExecutionStatus.COMPLETED, revision = 2L)
        val toolTwoDone = NativeExecutionStep("s2", "ev2", "bash", "ls", "ok-b", NativeExecutionStatus.COMPLETED, 1L)

        var entries by mutableStateOf(
            listOf(
                assistantEntry(
                    key = "turn-1",
                    text = "",
                    streaming = true,
                    generationId = "g-turn",
                    reasoning = listOf(MessageReasoning("r1", "正在排查配置", 0, complete = false)),
                    executionSteps = listOf(toolOneRunning),
                    executionGenerationState = GenerationState.RUNNING,
                ),
            ),
        )
        var generation by mutableStateOf(GenerationState.RUNNING)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries, generation = generation)
            }
        }

        compose.onNodeWithText("1 次工具调用").assertIsDisplayed()
        compose.onNodeWithText("正在思考", substring = true).assertDoesNotExist()
        compose.onNodeWithText("[read_file]").assertDoesNotExist()
        compose.onNodeWithText("""{"path":"a.kt"}""").assertDoesNotExist()

        // 终答更新工具次数，外层卡沿用原来的收起状态。
        compose.runOnIdle {
            entries = completedTurn(toolOneDone, toolTwoDone)
            generation = GenerationState.COMPLETED
        }
        compose.waitForIdle()

        assertFinalProcessDetails()
    }

    private fun assertFinalProcessDetails() {
        compose.onNodeWithText("2 次工具调用").assertIsDisplayed()
        compose.onNodeWithText("所有问题已定位并处理。").assertIsDisplayed()
        compose.onNodeWithText("[read_file]").assertDoesNotExist()
        compose.onNodeWithText("[bash]").assertDoesNotExist()

        // 点击大卡展开：按原顺序显示思考与全部工具卡，且内部工具卡保持默认折叠
        compose.onNodeWithText("2 次工具调用").performClick()
        val thoughtTop = compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val tool1Top = compose.onNodeWithText("[read_file]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val tool2Top = compose.onNodeWithText("[bash]").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        val finalTop = compose.onNodeWithText("所有问题已定位并处理。").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue(thoughtTop < tool1Top && tool1Top < tool2Top && tool2Top < finalTop)
        compose.onNodeWithText("ok-a").assertDoesNotExist()
        compose.onNodeWithText("ok-b").assertDoesNotExist()
    }

    private fun completedTurn(toolOneDone: NativeExecutionStep, toolTwoDone: NativeExecutionStep) = listOf(
            assistantEntry(
                key = "turn-1",
                text = "所有问题已定位并处理。",
                streaming = false,
                generationId = "g-turn",
                reasoning = listOf(MessageReasoning("r1", "排查完成", 0, complete = true)),
                executionSteps = listOf(toolOneDone, toolTwoDone),
                executionGenerationState = GenerationState.COMPLETED,
            ),
        )

    @Test
    fun `仅思考的两段过程卡由中间回答分隔且没有零工具提示`() {
        val entry = assistantEntry(
            key = "multi-thought",
            text = "<think>第一段分析</think>\n中间过程说明\n<think>第二段分析</think>\n最终结论。",
            streaming = false,
            generationId = "g-thought-only",
            executionGenerationState = GenerationState.COMPLETED,
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("0 次工具调用").assertDoesNotExist()
        val summaries = compose.onAllNodesWithText("思考过程").assertCountEquals(2)
        val middle = compose.onNodeWithText("中间过程说明").assertIsDisplayed()
        val final = compose.onNodeWithText("最终结论。").assertIsDisplayed()
        val positions = listOf(summaries[0], middle, summaries[1], final).map { it.fetchSemanticsNode().boundsInRoot.top }
        assertTrue(positions.zipWithNext().all { (a, b) -> a < b })

        summaries[0].performClick()
        compose.onAllNodesWithText("已思考", substring = true).assertCountEquals(1)
        summaries[1].performClick()
        compose.onAllNodesWithText("已思考", substring = true).assertCountEquals(2)
        middle.assertIsDisplayed()
    }

    @Test
    fun splitNativeToolsAndIndependentFinalAnswerCollapseIntoToolCallsCard() {
        val entries = listOf(
            assistantEntry(
                key = "native-fact-1",
                text = "",
                generationId = "g-split",
                executionGenerationState = GenerationState.COMPLETED,
                executionSteps = listOf(
                    NativeExecutionStep("s1", "ev1", "read_file", "{}", "res1", NativeExecutionStatus.COMPLETED),
                ),
            ),
            assistantEntry(
                key = "native-fact-2",
                text = "",
                generationId = "g-split",
                executionGenerationState = GenerationState.COMPLETED,
                executionSteps = listOf(
                    NativeExecutionStep("s2", "ev2", "grep_code", "{}", "res2", NativeExecutionStatus.COMPLETED),
                ),
            ),
            assistantEntry(
                key = "native-final",
                text = "独立最终回答。",
                generationId = "g-split",
                executionGenerationState = GenerationState.COMPLETED,
            ),
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries, generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("2 次工具调用").assertIsDisplayed()
        compose.onNodeWithText("独立最终回答。").assertIsDisplayed()
        compose.onNodeWithText("[read_file]").assertDoesNotExist()

        compose.onNodeWithText("2 次工具调用").performClick()
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        compose.onNodeWithText("[grep_code]").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "+w411dp-h891dp-420dpi")
    fun thinkingToolsIntermediateNarrativeSecondToolThenAttachmentOnlyFinalAnswerShowsAttachmentOutsideCollapsedCard() {
        val entries = attachmentAnswerWithNarrative()

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries, generation = GenerationState.COMPLETED)
            }
        }

        // 两张工具卡各自收起，过程回答和最终附件直接可见。
        val summaries = compose.onAllNodesWithText("1 次工具调用").assertCountEquals(2)
        compose.onNodeWithText("report.pdf").assertIsDisplayed()
        compose.onNodeWithContentDescription("查看大图：result.png").assertIsDisplayed()
        val progress = compose.onNodeWithText("中间进度说明：正在导出附件。").assertIsDisplayed()
        val firstTop = summaries[0].fetchSemanticsNode().boundsInRoot.top
        val progressTop = progress.fetchSemanticsNode().boundsInRoot.top
        val secondTop = summaries[1].fetchSemanticsNode().boundsInRoot.top
        assertTrue(firstTop < progressTop && progressTop < secondTop)
        compose.onNodeWithText("[read_file]").assertDoesNotExist()
        compose.onNodeWithText("[bash]").assertDoesNotExist()
        compose.onNodeWithText("已思考", substring = true).assertDoesNotExist()

        // 先展开前组，再展开后组，每组保留自己的步骤。
        summaries[0].performClick()
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        progress.assertIsDisplayed()
        compose.onNodeWithText("[bash]").assertDoesNotExist()
        summaries[1].performClick()
        compose.onNodeWithText("[bash]").assertIsDisplayed()
        compose.onNodeWithText("report.pdf").assertIsDisplayed()
    }

    private fun attachmentAnswerWithNarrative(): List<TimelineEntry> {
        val finalFile = TimelineAttachment(draftId = "att-pdf", filename = "report.pdf", mediaType = "application/pdf")
        val finalImage = TimelineAttachment(draftId = "att-img", filename = "result.png", mediaType = "image/png")
        return listOf(
            assistantEntry(
                key = "step-1",
                text = "",
                generationId = "g-att-mid",
                reasoning = listOf(MessageReasoning("r1", "先读取原始指标", 0, complete = true)),
                executionSteps = listOf(
                    NativeExecutionStep("s1", "ev1", "read_file", "{}", "metrics", NativeExecutionStatus.COMPLETED),
                ),
                executionGenerationState = GenerationState.COMPLETED,
            ),
            assistantEntry(
                key = "mid-body",
                text = "中间进度说明：正在导出附件。",
                generationId = "g-att-mid",
                executionGenerationState = GenerationState.COMPLETED,
            ),
            assistantEntry(
                key = "step-2",
                text = "",
                generationId = "g-att-mid",
                executionSteps = listOf(
                    NativeExecutionStep("s2", "ev2", "bash", "render", "done", NativeExecutionStatus.COMPLETED),
                ),
                executionGenerationState = GenerationState.COMPLETED,
            ),
            assistantEntry(
                key = "final-att",
                text = "",
                attachments = listOf(finalFile, finalImage),
                generationId = "g-att-mid",
                executionGenerationState = GenerationState.COMPLETED,
            ),
        )
    }

    @Test
    fun thinkingAndToolThenAttachmentOnlyFinalAnswerWithoutIntermediateNarrativeCollapsesAndShowsAttachmentOutsideCard() {
        val finalImage = TimelineAttachment(draftId = "att-chart", filename = "chart.png", mediaType = "image/png")
        val entries = listOf(
            assistantEntry(
                key = "step-1",
                text = "",
                generationId = "g-att-only",
                reasoning = listOf(MessageReasoning("r1", "直接生成图表", 0, complete = true)),
                executionSteps = listOf(
                    NativeExecutionStep("s1", "ev1", "render_chart", "{}", "ok", NativeExecutionStatus.COMPLETED),
                ),
                executionGenerationState = GenerationState.COMPLETED,
            ),
            assistantEntry(
                key = "final-att",
                text = "",
                attachments = listOf(finalImage),
                generationId = "g-att-only",
                executionGenerationState = GenerationState.COMPLETED,
            ),
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries, generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("1 次工具调用").assertIsDisplayed()
        compose.onNodeWithContentDescription("查看大图：chart.png").assertIsDisplayed()
        compose.onNodeWithText("[render_chart]").assertDoesNotExist()
        compose.onNodeWithText("已思考", substring = true).assertDoesNotExist()

        compose.onNodeWithText("1 次工具调用").performClick()
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("[render_chart]").assertIsDisplayed()
        compose.onNodeWithContentDescription("查看大图：chart.png").assertIsDisplayed()
    }
}
