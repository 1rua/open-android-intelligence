package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.conversation.assistant.decodeTimeline
import com.openandroidintelligence.conversation.assistant.encodeState
import com.openandroidintelligence.conversation.assistant.toDto
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope

/**
 * 端到端验证统一异构执行时间线：
 * 1. WorkbenchController 实时流 Reducer 不再将工具事实整体插队到思考上方；
 * 2. TimelineDisplayModel / MessageTimeline / AssistantMessageContent 按单循环渲染交错步骤；
 * 3. 流式思考刷字呈现与跨进程桥接协议均完整保留顺序语义。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UnifiedExecutionTimelineOrderTest : UnifiedExecutionTimelineOrderFixture() {
    @Test
    fun `WorkbenchController实时接收跨事件思考与工具并经MessageTimeline严格交错渲染`() = runTest {
        val host = FakeHost()
        val controller = orderedController(host)
        try {
            runCurrent()
            controller.openThread("a")
            runCurrent()

            // 所有事件故意共用同一时间戳 200L，验证仅靠 orderSequence 即可精准保序
            emitThought(host, 1, "先读取配置", 1L)
            val toolARunning = startTool(host)
            emitThought(host, 2, "再执行检查命令", 3L)
            finishTools(host, toolARunning)
            emitAnswer(host)
            host.generationState.value = GenerationState.COMPLETED
            runCurrent()
            assertRenderedOrder(controller)
        } finally {
            controller.close()
        }
    }

    private fun TestScope.orderedController(host: FakeHost) = WorkbenchController(
        scope = this,
        repository = host,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("test"), emptyList())
        },
        scopeFactory = { ConversationScope("profile", "gateway", "account", "install") },
        persistenceDispatcher = UnconfinedTestDispatcher(testScheduler),
        authoritativeMessageIds = true,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    private suspend fun emitThought(host: FakeHost, number: Int, thought: String, order: Long) {
        host.events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "ev-t$number",
                occurredAt = 200L,
                revision = number.toLong(),
                message = TimelineMessage(
                    id = "thought-$number",
                    sender = "assistant",
                    parts = emptyList(),
                    timestamp = 200L,
                    conversationId = ConversationId("a"),
                    generationId = "g1",
                    reasoning = listOf(MessageReasoning("r$number", thought, 0, true)),
                    timelineSteps = listOf(ExecutionTimelineStep.ThinkingStep("r$number", thought, 0, true, 0)),
                    orderSequence = order,
                ),
            ),
        )
    }

    private suspend fun startTool(host: FakeHost): NativeExecutionStep {
        val toolARunning = NativeExecutionStep(
            stepId = "tool-a",
            eventId = "ev-a1",
            toolName = "read_config",
            arguments = "{\"path\":\"a.yml\"}",
            output = null,
            status = NativeExecutionStatus.RUNNING,
            revision = 1L,
            occurredAt = 200L,
            orderSequence = 2L,
        )
        host.events.emit(
            VerifiedConversationEvent.ExecutionStepsUpdated(
                eventId = "exec-1",
                occurredAt = 200L,
                conversationId = ConversationId("a"),
                generationId = "g1",
                executionRevision = 1L,
                steps = listOf(toolARunning),
                clientMessageId = "client-a",
                userMessageId = "user-a",
            ),
        )
        return toolARunning
    }

    private suspend fun finishTools(host: FakeHost, toolARunning: NativeExecutionStep) {
        val toolADone = toolARunning.copy(
            eventId = "ev-a2",
            output = "cfg ok",
            status = NativeExecutionStatus.COMPLETED,
            revision = 2L,
        )
        val toolBDone = NativeExecutionStep(
            stepId = "tool-b",
            eventId = "ev-b1",
            toolName = "run_check",
            arguments = "{\"cmd\":\"check\"}",
            output = "check ok",
            status = NativeExecutionStatus.COMPLETED,
            revision = 2L,
            occurredAt = 200L,
            orderSequence = 4L,
        )
        host.events.emit(
            VerifiedConversationEvent.ExecutionStepsUpdated(
                eventId = "exec-2",
                occurredAt = 200L,
                conversationId = ConversationId("a"),
                generationId = "g1",
                executionRevision = 2L,
                steps = listOf(toolADone, toolBDone),
                clientMessageId = "client-a",
                userMessageId = "user-a",
            ),
        )
    }

    private suspend fun emitAnswer(host: FakeHost) {
        host.events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "ev-final",
                occurredAt = 200L,
                revision = 3L,
                message = TimelineMessage(
                    id = "final-answer",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("配置与检查全部通过。")),
                    timestamp = 200L,
                    conversationId = ConversationId("a"),
                    generationId = "g1",
                    orderSequence = 5L,
                ),
            ),
        )
    }

    private fun assertRenderedOrder(controller: WorkbenchController) {
        val entries = (controller.state.value.timeline as Loadable.Ready).value
        val display = TimelineDisplayModel().build(entries, GenerationState.COMPLETED)
        val executionRun = display.filterIsInstance<TimelineDisplayItem.Execution>().single().run
        assertEquals(
            listOf("thought", "read_config", "thought", "run_check"),
            executionRun.steps.map { step ->
                when (step) {
                    is ExecutionStep.Thought -> "thought"
                    is ExecutionStep.ToolCall -> step.block.toolName
                    else -> "other"
                }
            },
        )
        assertTrue(executionRun.hasFinalAnswer)

        compose.setContent {
            MaterialTheme {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    MessageTimeline(entries = entries, generation = GenerationState.COMPLETED)
                }
            }
        }

        compose.onNodeWithText("2 次工具调用").assertIsDisplayed().performClick()
        val thoughts = compose.onAllNodesWithText("已思考", substring = true).fetchSemanticsNodes()
        assertEquals(2, thoughts.size)
        val thought1Top = thoughts[0].positionInRoot.y
        val toolATop = compose.onNodeWithText("[read_config]").fetchSemanticsNode().positionInRoot.y
        val thought2Top = thoughts[1].positionInRoot.y
        val toolBTop = compose.onNodeWithText("[run_check]").fetchSemanticsNode().positionInRoot.y
        val finalTop = compose.onNodeWithText("配置与检查全部通过。").fetchSemanticsNode().positionInRoot.y

        assertTrue(thought1Top < toolATop, "思考1 < 工具A ($thought1Top vs $toolATop)")
        assertTrue(toolATop < thought2Top, "工具A < 思考2 ($toolATop vs $thought2Top)")
        assertTrue(thought2Top < toolBTop, "思考2 < 工具B ($thought2Top vs $toolBTop)")
        assertTrue(toolBTop < finalTop, "工具B < 最终回答 ($toolBTop vs $finalTop)")
    }

    @Test
    fun `跨进程桥接协议编解码完整保留timelineSteps与orderSequence`() {
        val toolA = NativeExecutionStep(
            stepId = "tool-a",
            eventId = "ev-a",
            toolName = "read_file",
            arguments = "{\"path\":\"a.kt\"}",
            output = "ok",
            status = NativeExecutionStatus.COMPLETED,
            revision = 2L,
            orderSequence = 12L,
        )
        val original = TimelineEntry(
            key = "bridge-turn",
            sender = "assistant",
            text = "结论",
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = "g-bridge",
            executionSteps = listOf(toolA),
            timelineSteps = listOf(
                ExecutionTimelineStep.ThinkingStep("r1", "先思考", 0, true, 0),
                ExecutionTimelineStep.ToolCallStep(toolA, 0, 1),
                ExecutionTimelineStep.ThinkingStep("r2", "再思考", 0, true, 2),
            ),
            orderSequence = 10L,
        )

        val encoded = encodeState(AssistantStateDto(timeline = listOf(original.toDto())))
        val decodedState = requireNotNull(decodeState(encoded))
        val restored = decodeTimeline(decodedState).single()

        assertEquals(original.orderSequence, restored.orderSequence)
        assertEquals(3, restored.timelineSteps.size)
        assertEquals(original.timelineSteps[0], restored.timelineSteps[0])
        val restoredTool = restored.timelineSteps[1] as ExecutionTimelineStep.ToolCallStep
        assertEquals("tool-a", restoredTool.step.stepId)
        assertEquals("read_file", restoredTool.step.toolName)
        assertEquals("""{"path":"a.kt"}""", restoredTool.step.arguments)
        assertEquals("ok", restoredTool.step.output)
        assertEquals(NativeExecutionStatus.COMPLETED, restoredTool.step.status)
        assertEquals(2L, restoredTool.step.revision)
        assertEquals(12L, restoredTool.step.orderSequence)
        assertEquals(0, restoredTool.bodyOffset)
        assertEquals(1, restoredTool.orderIndex)
        assertEquals(original.timelineSteps[2], restored.timelineSteps[2])
    }

    @Test
    fun `同时间戳无orderSequence时按到达序将工具穿插在两次思考之间`() = runTest {
        val host = FakeHost()
        val controller = orderedController(host)
        try {
            runCurrent()
            controller.openThread("a")
            runCurrent()

            // 所有事件时间戳完全相同且故意不传 orderSequence，验证仅凭真实到达顺序不跳过比较
            emitEventsWithoutOrder(host)
            host.generationState.value = GenerationState.COMPLETED
            runCurrent()
            assertArrivalOrder(controller)
            // 切换到会话 b 再切回会话 a，验证同时间戳到达序与已有 orderSequence 均不丢失
            controller.openThread("b")
            runCurrent()
            controller.openThread("a")
            runCurrent()
            assertArrivalOrder(controller)
        } finally {
            controller.close()
        }
    }

    private suspend fun emitEventsWithoutOrder(host: FakeHost) {
        host.events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "arr-t1",
                occurredAt = 500L,
                revision = 1L,
                message = TimelineMessage(
                    id = "arr-thought-1",
                    sender = "assistant",
                    parts = emptyList(),
                    timestamp = 500L,
                    conversationId = ConversationId("a"),
                    generationId = "g1",
                    reasoning = listOf(MessageReasoning("r1", "到达一", 0, true)),
                ),
            ),
        )
        host.events.emit(
            VerifiedConversationEvent.ExecutionStepsUpdated(
                eventId = "arr-tool",
                occurredAt = 500L,
                conversationId = ConversationId("a"),
                generationId = "g1",
                executionRevision = 1L,
                steps = listOf(
                    NativeExecutionStep("arr-s1", "ev1", "grep_tool", "{}", "ok", NativeExecutionStatus.COMPLETED, 1L, occurredAt = 500L),
                ),
                clientMessageId = "client-a",
                userMessageId = "user-a",
            ),
        )
        host.events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "arr-t2",
                occurredAt = 500L,
                revision = 2L,
                message = TimelineMessage(
                    id = "arr-thought-2",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("到达收尾")),
                    timestamp = 500L,
                    conversationId = ConversationId("a"),
                    generationId = "g1",
                    reasoning = listOf(MessageReasoning("r2", "到达二", 0, true)),
                ),
            ),
        )
    }

    private fun assertArrivalOrder(controller: WorkbenchController) {
        val entries = (controller.state.value.timeline as Loadable.Ready).value
        val run = TimelineDisplayModel().build(entries, GenerationState.COMPLETED)
            .filterIsInstance<TimelineDisplayItem.Execution>().single().run
        assertEquals(
            listOf("到达一", "grep_tool", "到达二"),
            run.steps.mapNotNull { step ->
                when (step) {
                    is ExecutionStep.Thought -> step.block.thought
                    is ExecutionStep.ToolCall -> step.block.toolName
                    else -> null
                }
            },
        )
    }

    @Test
    fun `AssistantWireBudget截断超长正文时同步重映射bodyOffset不劈开截断标记`() {
        val hugePrefix = "前".repeat(25_000)
        val hugeSuffix = "后".repeat(20_000)
        val fullText = hugePrefix + hugeSuffix
        val tool = NativeExecutionStep("t-budget", "ev-b", "read_file", "{}", "ok", NativeExecutionStatus.COMPLETED)
        val entry = TimelineEntry(
            key = "budget-entry",
            sender = "assistant",
            text = fullText,
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = false,
            generationId = "g-budget",
            reasoning = listOf(MessageReasoning("r-mid", "中段思考", hugePrefix.length, true)),
            timelineSteps = listOf(
                ExecutionTimelineStep.ThinkingStep("r-mid", "中段思考", hugePrefix.length, true, 0),
                ExecutionTimelineStep.ToolCallStep(tool, fullText.length, 1),
            ),
        )
        val trailingLatest = TimelineEntry(
            key = "latest-entry",
            sender = "assistant",
            text = "最新一条",
            isUser = false,
            timestamp = 2_000L,
            pendingAcceptance = false,
            batchGroupId = null,
        )

        val (budgeted, _) = com.openandroidintelligence.conversation.assistant.AssistantWireBudget.applyBudget(
            listOf(entry, trailingLatest),
        )
        val truncatedEntry = budgeted.first()
        val markerIndex = truncatedEntry.text.indexOf(com.openandroidintelligence.conversation.assistant.TEXT_TRUNCATION_MARKER)
        assertTrue(markerIndex > 0)
        val markerEnd = markerIndex + com.openandroidintelligence.conversation.assistant.TEXT_TRUNCATION_MARKER.length

        val midThoughtOffset = truncatedEntry.timelineSteps[0].bodyOffset
        val endToolOffset = truncatedEntry.timelineSteps[1].bodyOffset
        assertEquals(markerEnd, midThoughtOffset, "落在被截除中段的步骤应吸附到截断标记末尾，不得落入标记内部")
        assertEquals(truncatedEntry.text.length, endToolOffset, "落在原正文末尾的步骤应映射到截断后正文末尾")
    }

    private class FakeHost : ConversationRepository, GenerationTracker {
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 32)
        override val generationId = MutableStateFlow<String?>("g1")
        override val generationState = MutableStateFlow(GenerationState.RUNNING)
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
            ConversationPage(listOf("a", "b").map { ConversationSummary(ConversationId(it), it, 0) }, null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = error("unused")
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(
            listOf(
                TimelineMessage(
                    id = "user-$conversationId",
                    sender = "user",
                    parts = listOf(MessagePart.Text("帮我排查")),
                    timestamp = 100L,
                    conversationId = ConversationId(conversationId),
                    clientMessageId = ClientMessageId("client-$conversationId"),
                    orderSequence = 0L,
                ),
            ),
            null,
        )
        override suspend fun submitMessage(message: OutgoingMessage) = error("unused")
        override suspend fun submitBatch(batch: MessageBatch) = error("unused")
        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        override fun observeEvents(scope: ConversationScope) = events
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
abstract class UnifiedExecutionTimelineOrderFixture {
    @get:Rule
    val compose = createComposeRule()
}
