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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalRequest
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 真实时间线宿主下的过程卡、执行步骤与独立终答。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExecutionProcessComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private fun assistantEntry(
        key: String,
        text: String,
        streaming: Boolean = false,
        attachments: List<TimelineAttachment> = emptyList(),
        generationId: String? = null,
        reasoning: List<MessageReasoning> = emptyList(),
        executionSteps: List<NativeExecutionStep> = emptyList(),
        executionGenerationState: GenerationState? = null,
    ) = TimelineEntry(
        key = key,
        sender = "assistant",
        text = text,
        isUser = false,
        timestamp = 0L,
        pendingAcceptance = false,
        batchGroupId = null,
        attachments = attachments,
        isStreaming = streaming,
        generationId = generationId,
        reasoning = reasoning,
        executionSteps = executionSteps,
        executionGenerationState = executionGenerationState,
    )

    private fun runOf(vararg entries: TimelineEntry): AssistantExecutionRun {
        val item = TimelineDisplayModel().build(entries.toList()).single()
        assertTrue(item is TimelineDisplayItem.Execution, "期望生成执行段，实际为 $item")
        return (item as TimelineDisplayItem.Execution).run
    }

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
            generationId = generationId,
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

        compose.onNodeWithText("2 次工具调用").assertIsDisplayed()
        val toolCard = compose.onNodeWithText("[bash]")
        if (insertApproval) {
            val sourceId = confirmedSecond.executionSteps.single().sourceMessageId
            val secondProcess = hasTestTag(processRevealKey("execution:$generationId:$sourceId"))
            compose.onNode(secondProcess).assertDoesNotExist()
            compose.runOnIdle {
                now = 1_400L
                entries = listOf(confirmedFirst, approval, confirmedSecond)
            }
            compose.onNodeWithTag(ApprovalCardTags.ROOT).assertExists()
            compose.onAllNodesWithText("1 次工具调用").assertCountEquals(2)
            compose.onNode(hasAnyAncestor(secondProcess) and hasText("1 次工具调用"))
                .performScrollTo().performClick()
            toolCard.performScrollTo().assertIsDisplayed()
        }

        compose.runOnIdle {
            now = 3_500L
            val completed = confirmedSecond.copy(
                executionSteps = listOf(confirmedSecond.executionSteps.single().copy(
                    status = NativeExecutionStatus.COMPLETED,
                    output = "执行结果",
                )),
            )
            entries = if (insertApproval) listOf(confirmedFirst, approval, completed) else listOf(confirmedFirst, completed)
        }
        if (!insertApproval) compose.onNodeWithText("2 次工具调用").performClick()
        toolCard.performScrollTo()
        toolCard.assertTextContains("已完成 · 3.5 秒").assertIsDisplayed()
    }

    // 单消息外层是不等圆角气泡，使用原生图形执行裁切区域内的真实点击。
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `单消息直渲中新增实时工具逐帧撑开布局并在状态更新时保留展开态`() {
        assertLiveToolEntrance(aggregate = false)
    }

    private fun assertLiveToolEntrance(aggregate: Boolean) {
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
        fun afterProcessTop() = compose.onNodeWithTag("after-process").fetchSemanticsNode().boundsInRoot.top

        compose.onNodeWithText("[read_file]").assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").performClick()
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        val oldTop = afterProcessTop()

        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            entry = entry.copy(
                executionSteps = listOf(existing, fresh),
                presentation = StreamPresentationMetadata(live, 2, mapOf("existing" to snapshot, "fresh" to live)),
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
            entry = entry.copy(
                key = if (aggregate) "authoritative-turn" else entry.key,
                generationId = "turn-authoritative",
                executionSteps = listOf(existing, fresh.copy(
                    stepId = "fresh", status = NativeExecutionStatus.COMPLETED, output = "调用结果",
                )),
            )
        }
        compose.onNodeWithText("调用结果").assertIsDisplayed()
        compose.onAllNodesWithText("[bash]").assertCountEquals(1)
        assertEquals(emptySet(), tracker.snapshotPendingKeys())
    }

    @Test
    fun completedGenerationDoesNotShowLiveCursorWhenToolMarkupIsUnclosed() {
        val entry = assistantEntry("tool", "<tool_call name=\"read_file\"><command>Reading config.yaml...</command>", streaming = true)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").performClick()
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        compose.onNodeWithText("执行已中断", substring = true).assertIsDisplayed()
        compose.onNodeWithText("正在输出", substring = true).assertDoesNotExist()
        compose.onNodeWithText("执行中", substring = true).assertDoesNotExist()
    }

    @Test
    fun completedPlainActivityLogDoesNotKeepAStreamingCursor() {
        val entry = assistantEntry("log", "Reading config.yaml...", streaming = true)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("Reading config.yaml...", substring = true).assertIsDisplayed()
        compose.onNodeWithText("正在输出", substring = true).assertDoesNotExist()
    }

    @Test
    fun `实时思考在展开过程卡后显示`() {
        val entry = assistantEntry("a1", "<think>正在分析设备状态", streaming = true)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry), generation = GenerationState.RUNNING)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("正在思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("正在分析设备状态", substring = true).assertIsDisplayed()
        compose.onNodeWithText("已完成", substring = true).assertDoesNotExist()
    }

    @Test
    fun realtimeNarrativeAfterToolCallRendersCompactMarkdown() {
        val entry = assistantEntry(
            "a1",
            "<tool_call name=\"adb_shell\"><command>dumpsys battery</command></tool_call>\n\n正在读取电池信息",
            streaming = true,
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry), generation = GenerationState.RUNNING)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").performClick()
        compose.onNodeWithText("执行成功", substring = true).assertIsDisplayed()
        compose.onNodeWithText("正在读取电池信息", substring = true).assertIsDisplayed()
    }

    @Test
    fun normalEntryKeepsOrdinaryMarkdownRendering() {
        val entry = assistantEntry("a1", "# 遥测总览\n\n系统运行正常")

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("遥测总览", substring = true).assertIsDisplayed()
        compose.onNodeWithText("系统运行正常", substring = true).assertIsDisplayed()
        compose.onNodeWithText("正在思考", substring = true).assertDoesNotExist()
    }

    @Test
    fun blankCompletedEntryWithoutAttachmentsShowsNoFallbackText() {
        val entry = assistantEntry("a1", "")

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("此消息没有可显示的文本").assertDoesNotExist()
    }

    @Test
    fun `历史思考默认收起并可逐层展开`() {
        val entries = listOf(
            assistantEntry("a1", "<think>先检查设备连接</think>"),
            assistantEntry("a2", "最终回答：已完成。"),
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries, generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("最终回答：已完成。", substring = true).assertIsDisplayed()
        compose.onNodeWithText("先检查设备连接", substring = true).assertDoesNotExist()

        compose.onNodeWithText("已思考", substring = true).performClick()
        compose.onNodeWithText("先检查设备连接", substring = true).assertIsDisplayed()
    }

    @Test
    fun `没有终答时仍可查看过程步骤`() {
        val entry = assistantEntry(
            "a1",
            "<tool_call name=\"adb_shell\"><command>pm list packages</command></tool_call>",
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry), generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("此消息没有可显示的文本").assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").performClick()
        compose.onNodeWithText("[adb_shell]").assertIsDisplayed()
        compose.onNodeWithText("执行成功", substring = true).assertIsDisplayed()

        compose.onNodeWithText("[adb_shell]").performClick()
        compose.onNodeWithText("pm list packages", substring = true).assertIsDisplayed()
    }

    @Test
    fun interruptedRunShowsInterruptedThoughtCardAndWarningIcon() {
        val entry = assistantEntry("a1", "<think>断流思考")

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry), generation = GenerationState.CANCELLED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("思考已中断", substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("思考已中断").assertIsDisplayed()
        compose.onNodeWithText("断流思考", substring = true).assertDoesNotExist()

        compose.onNodeWithText("思考已中断", substring = true).performClick()
        compose.onNodeWithText("断流思考", substring = true).assertIsDisplayed()
    }

    @Test
    fun failedToolStepShowsFailureSuffixAndDetailsOnExpand() {
        val entry = assistantEntry(
            "a1",
            "<tool_call name=\"adb_shell\"><command>bad</command>" +
                "<result status=\"failed\">boom</result></tool_call>",
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry), generation = GenerationState.FAILED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").performClick()
        compose.onNodeWithText("[adb_shell]").assertIsDisplayed()
        compose.onNodeWithText("boom", substring = true).assertIsDisplayed()
        compose.onNodeWithText("bad", substring = true).assertDoesNotExist()

        compose.onNodeWithText("[adb_shell]").performClick()
        compose.onNodeWithText("bad", substring = true).assertIsDisplayed()
    }

    @Test
    fun userExpandedStepCardStaysExpandedAcrossStreamingUpdates() {
        var entries by mutableStateOf(
            listOf(
                assistantEntry("a1", "<think>先检查设备连接</think>"),
                assistantEntry("a2", "第一版回答", streaming = true),
            ),
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries, generation = GenerationState.RUNNING)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("已思考", substring = true).performClick()
        compose.onNodeWithText("先检查设备连接", substring = true).assertIsDisplayed()

        compose.runOnIdle {
            entries = listOf(
                assistantEntry("a1", "<think>先检查设备连接</think>"),
                assistantEntry("a2", "第二版回答，仍在流式输出", streaming = true),
            )
        }
        compose.waitForIdle()

        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("先检查设备连接", substring = true).assertIsDisplayed()
        compose.onNodeWithText("第二版回答，仍在流式输出", substring = true).assertIsDisplayed()
    }

    @Test
    fun runningExecutionKeepsLiveIndicatorOnlyOnActiveSteps() {
        val legacyEntry = assistantEntry("legacy-live", "<think>继续思考", streaming = true, generationId = "g-legacy")
        val nativeEntry = assistantEntry(
            key = "native-source",
            text = "",
            generationId = "running-generation",
            executionGenerationState = GenerationState.RUNNING,
            executionSteps = listOf(
                NativeExecutionStep(
                    stepId = "finished-step",
                    eventId = "completed-event",
                    toolName = "read_file",
                    arguments = "{}",
                    output = "已有工具结果",
                    status = NativeExecutionStatus.COMPLETED,
                ),
            ),
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(legacyEntry, nativeEntry), generation = GenerationState.RUNNING)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("正在思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("1 次工具调用").performClick()
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        compose.onNodeWithText("已完成", substring = true).assertIsDisplayed()
    }

    @Test
    fun `先展开过程卡后思考子卡仍按自身终态自动收起`() {
        var entries by mutableStateOf(
            listOf(assistantEntry("automatic", "<think>自动收起前的思考详情", streaming = true)),
        )
        var generation by mutableStateOf(GenerationState.RUNNING)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries, generation = generation)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("正在思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("自动收起前的思考详情", substring = true).assertIsDisplayed()

        compose.runOnIdle {
            entries = listOf(assistantEntry("automatic", "<think>自动收起前的思考详情</think>最终回答"))
            generation = GenerationState.COMPLETED
        }
        compose.waitForIdle()

        compose.onNodeWithText("已执行", substring = true).assertDoesNotExist()
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("自动收起前的思考详情", substring = true).assertDoesNotExist()
        compose.onNodeWithText("最终回答").assertIsDisplayed()
    }

    @Test
    fun manualStepChoiceSurvivesStreamingAndGenerationCompletion() {
        var entries by mutableStateOf(
            listOf(assistantEntry("manual", "<think>手动选择保留的思考详情", streaming = true)),
        )
        var generation by mutableStateOf(GenerationState.RUNNING)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries, generation = generation)
            }
        }

        compose.onNodeWithText("思考过程").performClick()
        // 手动收起单张思考卡后，后续流式增量不能重新展开。
        compose.onNodeWithText("正在思考", substring = true).assertIsDisplayed().performClick()
        compose.onNodeWithText("手动选择保留的思考详情", substring = true).assertDoesNotExist()

        compose.runOnIdle {
            entries = listOf(assistantEntry("manual", "<think>手动选择保留的思考详情与增量", streaming = true))
        }
        compose.waitForIdle()
        compose.onNodeWithText("手动选择保留的思考详情与增量", substring = true).assertDoesNotExist()

        // 用户重新展开后，即使思考闭合与生成结束也保留选择；最终正文继续独立展示。
        compose.onNodeWithText("正在思考", substring = true).performClick()
        compose.onNodeWithText("手动选择保留的思考详情与增量", substring = true).assertIsDisplayed()

        compose.runOnIdle {
            entries = listOf(assistantEntry("manual", "<think>手动选择保留的思考详情与增量</think>最终回答第一版"))
            generation = GenerationState.COMPLETED
        }
        compose.waitForIdle()
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("手动选择保留的思考详情与增量", substring = true).assertIsDisplayed()
        compose.onNodeWithText("最终回答第一版").assertIsDisplayed()

        compose.runOnIdle {
            entries = listOf(assistantEntry("manual", "<think>手动选择保留的思考详情与增量</think>最终回答第二版"))
        }
        compose.waitForIdle()
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("手动选择保留的思考详情与增量", substring = true).assertIsDisplayed()
        compose.onNodeWithText("最终回答第二版").assertIsDisplayed()
    }

    @Test
    fun `展开过程卡后可查看过程附件`() {
        val attachment = TimelineAttachment(draftId = "att-1", filename = "log.txt", mediaType = "text/plain")
        val run = runOf(
            assistantEntry("a1", "<think>思考</think>"),
            assistantEntry("a2", "", streaming = true, attachments = listOf(attachment)),
        )

        compose.setContent {
            MaterialTheme {
                AssistantExecutionTurnBody(
                    run = run,
                    processAttachmentsSlot = { entry -> Text("过程附件:${entry.key}") },
                )
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("思考过程").performClick()
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("过程附件:a2", substring = true).assertIsDisplayed()
    }

    @Test
    fun collapsedThoughtCardExposesAccessibleStateDescription() {
        val entries = listOf(
            assistantEntry("a1", "<think>思考</think>"),
            assistantEntry("a2", "回答"),
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries, generation = GenerationState.COMPLETED)
            }
        }

        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已收起"),
        ).assertIsDisplayed()

        compose.onNodeWithText("思考过程").performClick()

        compose.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开"),
        ).assertIsDisplayed()
    }

    @Test
    fun inactiveStreamingEmptyEntryDoesNotMountEmptyMessageBubble() {
        val entry = assistantEntry("empty_inactive_stream", "", streaming = true)

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry), generation = GenerationState.RUNNING)
            }
        }

        compose.onNodeWithTag("message-bubble:empty_inactive_stream").assertDoesNotExist()
    }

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
            entries = listOf(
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
            generation = GenerationState.COMPLETED
        }
        compose.waitForIdle()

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

    @Test
    fun zeroToolMultiThoughtTurnCollapsesIntoThoughtProcessCardWithoutZeroToolLabel() {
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
        compose.onNodeWithText("思考过程").assertIsDisplayed()
        compose.onNodeWithText("最终结论。").assertIsDisplayed()
        compose.onNodeWithText("中间过程说明").assertDoesNotExist()

        compose.onNodeWithText("思考过程").performClick()
        compose.onAllNodesWithText("已思考", substring = true).assertCountEquals(2)
        compose.onNodeWithText("中间过程说明").assertIsDisplayed()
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
        val finalFile = TimelineAttachment(draftId = "att-pdf", filename = "report.pdf", mediaType = "application/pdf")
        val finalImage = TimelineAttachment(draftId = "att-img", filename = "result.png", mediaType = "image/png")
        val entries = listOf(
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

        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries, generation = GenerationState.COMPLETED)
            }
        }

        // 过程卡默认收起，最终附件在过程卡外直接可见，而中间正文与思考/工具都收在过程卡内
        compose.onNodeWithText("2 次工具调用").assertIsDisplayed()
        compose.onNodeWithText("report.pdf").assertIsDisplayed()
        compose.onNodeWithContentDescription("查看大图：result.png").assertIsDisplayed()
        compose.onNodeWithText("中间进度说明：正在导出附件。").assertDoesNotExist()
        compose.onNodeWithText("[read_file]").assertDoesNotExist()
        compose.onNodeWithText("[bash]").assertDoesNotExist()
        compose.onNodeWithText("已思考", substring = true).assertDoesNotExist()

        // 展开过程卡后可按原顺序查看思考、第一次工具、中间正文与第二次工具
        compose.onNodeWithText("2 次工具调用").performClick()
        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        compose.onNodeWithText("中间进度说明：正在导出附件。").assertIsDisplayed()
        compose.onNodeWithText("[bash]").assertIsDisplayed()
        compose.onNodeWithText("report.pdf").assertIsDisplayed()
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
