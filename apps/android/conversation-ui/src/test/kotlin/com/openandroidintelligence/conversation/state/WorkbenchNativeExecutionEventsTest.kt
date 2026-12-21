package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.workbench.ExecutionStep
import com.openandroidintelligence.conversation.workbench.TimelineDisplayItem
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchNativeExecutionEventsTest : WorkbenchNativeExecutionEventsFixture() {
    @Test fun liveResultUpdatesTheExistingHistoricalToolWithoutADuplicateCardOrPositionChange() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            val call = step("call", 1, NativeExecutionStatus.RUNNING).copy(sourceMessageId = "tool-source", occurredAt = 150L)
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("tool-history", 150, 1,
                TimelineMessage("tool-source", "assistant", emptyList(), 150, conversationId = ConversationId("a"),
                    generationId = "g", executionSteps = listOf(call))))
            host.events.emit(update("g", 2, call.copy(revision = 2, output = "completed result", status = NativeExecutionStatus.COMPLETED)))
            runCurrent()
            val tool = runs(controller).single().steps.single() as ExecutionStep.ToolCall
            assertEquals("completed result", tool.block.output)
            assertEquals(NativeExecutionStatus.COMPLETED, tool.block.executionStatus)
            assertEquals(1, rows(controller).count { it.executionSteps.any { step -> step.stepId == "call" } })
            assertEquals("tool-source", rows(controller).last().key)
        } finally { controller.close() }
    }

    @Test fun liveToolSourcesStayOnTheirOwnSidesOfSteeringAcrossSnapshots() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            val before = step("before", 1).copy(sourceMessageId = "tool-before", occurredAt = 150L)
            val after = step("after", 2, NativeExecutionStatus.RUNNING).copy(sourceMessageId = "tool-after", occurredAt = 250L)
            host.events.emit(update("g", 1, before)); runCurrent()
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("steering-user", 200, 1,
                TimelineMessage("steering-user", "user", listOf(MessagePart.Text("继续检查")), 200,
                    conversationId = ConversationId("a"), clientMessageId = ClientMessageId("steering-client"), generationId = "g")))
            host.events.emit(update("g", 2, before, after)); runCurrent()
            val timeline = rows(controller)
            assertEquals(listOf("before", "steering-user", "after"), timeline.drop(1).map {
                if (it.executionFact) it.executionSteps.joinToString(",") { step -> step.stepId } else it.key
            })
            val keys = timeline.filter { it.executionFact }.map { it.key }
            host.events.emit(update("g", 3, before, after.copy(revision = 3, status = NativeExecutionStatus.COMPLETED, output = "finished")))
            runCurrent()
            assertEquals(keys, rows(controller).filter { it.executionFact }.map { it.key })
            assertEquals("finished", rows(controller).last().executionSteps.single().output)
        } finally { controller.close() }
    }

    @Test fun liveStepsProduceOneCardBeforeTheRealAnswerWithoutPersistingAFakeMessage() = runTest {
        val host = Host()
        val storage = MemoryPersistence()
        val controller = controller(host, storage)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            host.events.emit(update("g", 1, step("one", 1, NativeExecutionStatus.RUNNING)))
            runCurrent()
            val fact = rows(controller).single { it.executionFact }
            assertEquals("system", fact.sender)
            assertEquals("g", fact.generationId)
            assertTrue("A tool event cannot create an Assistant message identity", rows(controller).none { it.sender == "assistant" })
            assertTrue("View-only execution rows cannot enter authoritative message persistence",
                storage.checkpoint?.messages.orEmpty().none { it.executionSteps.isNotEmpty() })
            assertTrue(runs(controller).single().isStreaming)

            host.events.emit(VerifiedConversationEvent.TimelineUpsert("answer-event", 200, 1,
                TimelineMessage("real-answer", "assistant", listOf(MessagePart.Text("真实答案")), 200,
                    generationId = "g", conversationId = ConversationId("a"), contentRevision = 1)))
            host.events.emit(update("g", 2, step("one", 2), step("two", 2)))
            runCurrent()
            val display = TimelineDisplayModel().build(rows(controller), controller.state.value.generation)
            assertEquals(1, display.filterIsInstance<TimelineDisplayItem.Execution>().size)
            assertEquals(2, runs(controller).single().stepCount)
            val answer = display.indexOfFirst { it is TimelineDisplayItem.Single && it.entry.key == "real-answer" }
            val execution = display.indexOfFirst { it is TimelineDisplayItem.Execution }
            assertTrue(execution >= 0 && execution < answer)
            assertEquals(listOf("real-answer"), rows(controller).filter { it.sender == "assistant" }.map { it.key })
        } finally { controller.close() }
    }

    @Test fun `没有用户锚点的活动轮收到首个工具立即出现且等待名称时仍然计数`() = runTest {
        val host = Host().apply { history = emptyList() }
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            val first = step("first", 1, NativeExecutionStatus.RUNNING).copy(toolName = "", orderSequence = 7)
            host.events.emit(update("g", 1, first).copy(clientMessageId = null, userMessageId = null)); runCurrent()
            assertEquals(1, runs(controller).single().toolCallCount)
            val waiting = runs(controller).single().steps.single() as ExecutionStep.ToolCall
            assertFalse(waiting.hasVisibleCard)

            val second = step("second", 2, NativeExecutionStatus.RUNNING).copy(orderSequence = 8)
            host.events.emit(update("g", 2, first.copy(toolName = "read_file", revision = 2), second)
                .copy(clientMessageId = null, userMessageId = null)); runCurrent()
            assertEquals(listOf("first", "second"), runs(controller).single().steps
                .filterIsInstance<ExecutionStep.ToolCall>().map { it.nativeStepId })

            host.events.emit(update("old", 1, step("late", 1).copy(orderSequence = 1))
                .copy(clientMessageId = null, userMessageId = null)); runCurrent()
            assertEquals("g", runs(controller).single().generationId)
        } finally { controller.close() }
    }

    @Test fun executionVersionsDoNotSuppressContentAndLateSnapshotsCannotReopenFinishedSteps() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            host.events.emit(update("g", 20, step("one", 20)))
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("answer-content-one", 200, 1,
                TimelineMessage("answer", "assistant", listOf(MessagePart.Text("正文版本一")), 200,
                    generationId = "g", conversationId = ConversationId("a"), contentRevision = 1)))
            host.events.emit(update("g", 19, step("one", 19, NativeExecutionStatus.RUNNING)))
            runCurrent()
            assertEquals("正文版本一", rows(controller).single { it.key == "answer" }.text)
            val step = runs(controller).single().steps.single() as ExecutionStep.ToolCall
            assertEquals(NativeExecutionStatus.COMPLETED, step.block.executionStatus)
            assertTrue("原任务仍执行；已完成的步骤不能结束整个任务", runs(controller).single().isStreaming)
            assertFalse((runs(controller).single().steps.single() as ExecutionStep.ToolCall).entryIsStreaming)
        } finally { controller.close() }
    }

    @Test fun stepsKeepTheirConversationAndPromptAnchorAcrossThreadSwitches() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            controller.openThread("b"); runCurrent()
            host.events.emit(update("old", 1, step("one", 1, NativeExecutionStatus.RUNNING)))
            runCurrent()
            assertTrue("A's tool facts cannot enter B", rows(controller).none { it.executionFact })
            controller.openThread("a"); runCurrent()
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("next-user", 200, 1,
                TimelineMessage("user-next", "user", listOf(MessagePart.Text("下一轮问题")), 200,
                    conversationId = ConversationId("a"), clientMessageId = ClientMessageId("next"))))
            runCurrent()
            val timeline = rows(controller)
            assertEquals("old", timeline.single { it.executionFact }.generationId)
            assertTrue("A late observation keeps the exact original prompt anchor",
                timeline.indexOfFirst { it.executionFact } < timeline.indexOfFirst { it.key == "user-next" })
        } finally { controller.close() }
    }

    @Test fun terminalGenerationShowsUnfinishedStepsAsUnknownWithoutClosingANewerRun() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            host.events.emit(update("old", 1, step("one", 1, NativeExecutionStatus.RUNNING)))
            runCurrent()
            host.generationId.value = "new"
            host.generationState.value = GenerationState.RUNNING
            runCurrent()
            host.events.emit(VerifiedConversationEvent.MessageStatus("old-terminal", 300, ConversationId("a"),
                "user-a", ClientMessageId("client-a"), AgentMessageStatus.COMPLETED, 2, null, "old"))
            runCurrent()
            val oldRun = runs(controller).single()
            assertFalse(oldRun.isStreaming)
            assertEquals(NativeExecutionStatus.UNKNOWN, (oldRun.steps.single() as ExecutionStep.ToolCall).block.executionStatus)
            assertEquals(GenerationState.RUNNING, controller.state.value.generation)
            assertEquals("new", host.generationId.value)
            host.events.emit(update("old", 2, step("one", 2)))
            runCurrent()
            assertEquals(NativeExecutionStatus.COMPLETED,
                (runs(controller).single().steps.single() as ExecutionStep.ToolCall).block.executionStatus)
            assertEquals(GenerationState.RUNNING, controller.state.value.generation)
        } finally { controller.close() }
    }

    @Test fun newerSnapshotsCannotReassignThePromptOrReopenACompletedStep() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            host.events.emit(update("g", 1, step("one", 1)))
            host.events.emit(update("g", 2, step("one", 2, NativeExecutionStatus.RUNNING)))
            host.events.emit(update("g", 3, step("other", 3)).copy(clientMessageId = "another-client"))
            runCurrent()
            val run = runs(controller).single()
            assertEquals(1, run.stepCount)
            assertEquals(NativeExecutionStatus.COMPLETED,
                (run.steps.single() as ExecutionStep.ToolCall).block.executionStatus)
            assertEquals("client-a", rows(controller).single { it.executionFact }.clientMessageId?.value)
            assertTrue("原任务仍执行；完成步骤不等于任务完成", run.isStreaming)
            assertFalse((run.steps.single() as ExecutionStep.ToolCall).entryIsStreaming)
        } finally { controller.close() }
    }

    @Test fun terminalArrivingBeforeStepsKeepsLateStartsUnknownAndDeletionClearsFacts() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            host.events.emit(VerifiedConversationEvent.MessageStatus("done-before-tools", 300, ConversationId("a"),
                "user-a", ClientMessageId("client-a"), AgentMessageStatus.COMPLETED, 2, null, "old"))
            host.events.emit(update("old", 1, step("one", 1, NativeExecutionStatus.RUNNING)))
            runCurrent()
            assertEquals(NativeExecutionStatus.UNKNOWN,
                (runs(controller).single().steps.single() as ExecutionStep.ToolCall).block.executionStatus)
            host.events.emit(VerifiedConversationEvent.ConversationsChanged("delete-a", 400, ConversationId("a"), deleted = true))
            runCurrent()
            assertTrue(rows(controller).none { it.executionFact })
        } finally { controller.close() }
    }

    @Test fun provisionalGenerationUpgradesIntoRealGenerationWithoutBottomDuplicateAndPreservesMetadata() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            val runningStep = NativeExecutionStep(
                stepId = "call-upgrade-1",
                eventId = "ev-1",
                toolName = "bash",
                arguments = """{"cmd":"git status"}""",
                output = null,
                status = NativeExecutionStatus.RUNNING,
                revision = 1L,
            )
            host.events.emit(update("request:req-1", 1, runningStep))
            runCurrent()

            // 真实 generation 携带结果快照（即使带占位工具名与空参数），应合并到单卡并保留原工具名与参数，绝不在底部新增第二张卡
            val completedPlaceholder = NativeExecutionStep(
                stepId = "call-upgrade-1",
                eventId = "ev-2",
                toolName = "tool",
                arguments = "",
                output = "clean working tree",
                status = NativeExecutionStatus.COMPLETED,
                revision = 2L,
            )
            host.events.emit(update("turn-real-1", 2, completedPlaceholder))
            runCurrent()

            val factRows = rows(controller).filter { it.executionFact }
            assertEquals("临时 generation 升级到真实 generation 不得产生重复卡片", 1, factRows.size)
            val merged = factRows.single().executionSteps.single()
            assertEquals("bash", merged.toolName)
            assertEquals("""{"cmd":"git status"}""", merged.arguments)
            assertEquals("clean working tree", merged.output)
            assertEquals(NativeExecutionStatus.COMPLETED, merged.status)
        } finally { controller.close() }
    }

    @Test fun embeddedAssistantToolMergesProvisionalExecutionFactInPlaceWithoutDuplicateBottomCard() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            emitAssistantTool(host)
            runCurrent()

            // 随后临时 remote-execution generation 发来同一 stepId 的完成结果：应原地回写原助手消息行，绝不生成底部孤立 execution-fact 卡
            host.events.emit(
                update(
                    "remote-execution:a",
                    2,
                    NativeExecutionStep(
                        stepId = "call-embed-1",
                        eventId = "ev-embed-2",
                        toolName = "tool",
                        arguments = "",
                        output = "# OAI",
                        status = NativeExecutionStatus.COMPLETED,
                        revision = 2L,
                    ),
                ),
            )
            runCurrent()

            val allRows = rows(controller)
            assertTrue("已内嵌在助手行的工具不得在底部生成第二张 execution-fact 卡片", allRows.none { it.executionFact })
            val assistantRow = allRows.single { it.key == "asst-embed-1" }
            val updated = assistantRow.executionSteps.single()
            assertEquals("read_file", updated.toolName)
            assertEquals("""{"path":"README.md"}""", updated.arguments)
            assertEquals("# OAI", updated.output)
            assertEquals(NativeExecutionStatus.COMPLETED, updated.status)
        } finally { controller.close() }
    }

    private suspend fun emitAssistantTool(host: Host) {
        val embeddedStep = NativeExecutionStep(
            stepId = "call-embed-1",
            eventId = "ev-embed-1",
            toolName = "read_file",
            arguments = """{"path":"README.md"}""",
            output = null,
            status = NativeExecutionStatus.RUNNING,
            revision = 1L,
            sourceMessageId = "asst-embed-1",
        )
        host.events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                "asst-upsert-1",
                200L,
                1L,
                TimelineMessage(
                    id = "asst-embed-1",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("读取文件中")),
                    timestamp = 200L,
                    state = "STREAMING",
                    conversationId = ConversationId("a"),
                    generationId = "turn-embed-1",
                    executionSteps = listOf(embeddedStep),
                    timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(embeddedStep, bodyOffset = 0, orderIndex = 0)),
                ),
            ),
        )
    }

    @Test fun reconnectLowerOrEqualRevisionTerminalUpgradesRunningStepAndNormalizesWhitespaceStepId() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            val initialRunning = NativeExecutionStep(
                stepId = "  call-reconn-1  ",
                eventId = "ev-run-10",
                toolName = "bash",
                arguments = """{"cmd":"./gradlew test"}""",
                output = null,
                status = NativeExecutionStatus.RUNNING,
                revision = 10L,
            )
            host.events.emit(update("turn-reconn", 10, initialRunning))
            runCurrent()

            // 重连后投影修订号从低值（1）重新开始并推送终态结果（stepId 无首尾空白）：必须原地升级为 COMPLETED 且不产生重复卡
            val lowRevCompleted = NativeExecutionStep(
                stepId = "call-reconn-1",
                eventId = "ev-done-1",
                toolName = "tool",
                arguments = "",
                output = "BUILD SUCCESSFUL",
                status = NativeExecutionStatus.COMPLETED,
                revision = 1L,
            )
            host.events.emit(update("turn-reconn", 1, lowRevCompleted))
            runCurrent()

            val factRows = rows(controller).filter { it.executionFact }
            assertEquals("空白 stepId 与重连低修订号终态不得产生重复卡片", 1, factRows.size)
            val merged = factRows.single().executionSteps.single()
            assertEquals("call-reconn-1", merged.stepId)
            assertEquals("bash", merged.toolName)
            assertEquals("""{"cmd":"./gradlew test"}""", merged.arguments)
            assertEquals("BUILD SUCCESSFUL", merged.output)
            assertEquals(NativeExecutionStatus.COMPLETED, merged.status)
        } finally { controller.close() }
    }
}
