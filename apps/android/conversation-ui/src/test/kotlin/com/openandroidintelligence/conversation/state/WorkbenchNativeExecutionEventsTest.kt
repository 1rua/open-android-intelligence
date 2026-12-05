package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.workbench.ExecutionStep
import com.openandroidintelligence.conversation.workbench.TimelineDisplayItem
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchNativeExecutionEventsTest {
    @Test fun `无缓存历史末页未返回时工具事实不提前发布时间线`() = runTest {
        val finalPage = CompletableDeferred<TimelinePage>()
        val host = Host().apply {
            readPage = { _, page ->
                if (page.cursor == null) TimelinePage(listOf(historyAnswer("latest", 300)), "older")
                else finalPage.await()
            }
        }
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            host.events.emit(update("earlier-turn", 1, step("historical-tool", 1))
                .copy(presentationOrigin = StreamPresentationOrigin.LIVE))
            runCurrent()
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            val prompt = TimelineMessage("user-a", "user", listOf(MessagePart.Text("历史问题")), 50,
                conversationId = ConversationId("a"), clientMessageId = ClientMessageId("client-a"),
                generationId = "earlier-turn")
            finalPage.complete(TimelinePage(listOf(prompt, historyAnswer("older", 100)), null))
            runCurrent()
            val entries = rows(controller)
            assertEquals(listOf("user-a", "older", "latest"), entries.filterNot { it.executionFact }.map { it.key })
            val fact = entries.single { it.executionFact }
            assertEquals("historical-tool", fact.executionSteps.single().stepId)
            assertEquals(StreamPresentationOrigin.SNAPSHOT, fact.presentation?.toolOrigins?.get("historical-tool"))
            assertTrue(entries.filterNot { it.executionFact }.all { it.presentation?.origin == StreamPresentationOrigin.SNAPSHOT })
        } finally { controller.close() }
    }

    @Test fun `快速切回同一会话仍等待新的历史请求`() = runTest {
        val stale = CompletableDeferred<TimelinePage>()
        val current = CompletableDeferred<TimelinePage>()
        var aReads = 0
        val host = Host().apply {
            readPage = { id, _ ->
                when {
                    id == "b" -> TimelinePage(emptyList(), null)
                    ++aReads == 1 -> withContext(NonCancellable) { stale.await() }
                    else -> current.await()
                }
            }
        }
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            controller.openThread("b"); runCurrent()
            controller.openThread("a"); runCurrent()
            stale.complete(TimelinePage(listOf(historyAnswer("stale", 100)), null))
            runCurrent()
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            current.complete(TimelinePage(listOf(historyAnswer("current", 200)), null))
            runCurrent()
            assertEquals(listOf("current"), rows(controller).map { it.key })
        } finally { controller.close() }
    }

    @Test fun `首屏已收录的轮次直出而就绪后的新轮次保留实时来源`() = runTest {
        val previous = historyAnswer("previous", 100).copy(state = "STREAMING", generationId = "before-open")
        val host = Host().apply { history = listOf(previous) }
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            host.events.emit(VerifiedConversationEvent.TimelineUpsert(
                "tail-of-old-turn", 200, 2, previous.copy(parts = listOf(MessagePart.Text("旧回复的补齐文本"))),
                StreamPresentationOrigin.LIVE,
            ))
            runCurrent()
            assertEquals(StreamPresentationOrigin.SNAPSHOT,
                rows(controller).single { it.key == "previous" }.presentation?.origin)
            host.events.emit(VerifiedConversationEvent.TimelineUpsert(
                "new-live-turn", 300, 1, historyAnswer("fresh", 300).copy(state = "STREAMING", generationId = "after-open"),
                StreamPresentationOrigin.LIVE,
            ))
            runCurrent()
            assertEquals(StreamPresentationOrigin.LIVE, rows(controller).single { it.key == "fresh" }.presentation?.origin)
        } finally { controller.close() }
    }

    @Test fun `本地只有部分记录时等待完整历史`() = runTest {
        val remote = CompletableDeferred<TimelinePage>()
        val host = Host().apply { readPage = { _, _ -> remote.await() } }
        val persistence = MemoryPersistence(TimelinePage(listOf(historyAnswer("partial", 100)), null, hasCompleteHistory = false))
        val controller = controller(host, persistence)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            remote.complete(TimelinePage(listOf(historyAnswer("complete", 200)), null))
            runCurrent()
            assertEquals(listOf("partial", "complete"), rows(controller).map { it.key })
        } finally { controller.close() }
    }

    @Test fun `在线从远端读到部分缓存时保留重试入口直至历史收齐`() = runTest {
        val partial = TimelinePage(listOf(historyAnswer("partial", 100)), null, hasCompleteHistory = false)
        val complete = TimelinePage(listOf(historyAnswer("complete", 200)), null)
        var reads = 0
        val host = Host().apply { readPage = { _, _ -> if (++reads < 3) partial else complete } }
        val controller = controller(host, MemoryPersistence(partial))
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            assertEquals(Loadable.Failed("HISTORY_INCOMPLETE", isHistoryReadFailure = true), controller.state.value.timeline)
            controller.retryTimeline(); runCurrent()
            assertEquals(Loadable.Failed("HISTORY_INCOMPLETE", isHistoryReadFailure = true), controller.state.value.timeline)
            controller.retryTimeline(); runCurrent()
            assertEquals(listOf("partial", "complete"), rows(controller).map { it.key })
        } finally { controller.close() }
    }

    @Test fun `前台重试失败发布错误且再次重试能提交历史`() = runTest {
        val first = CompletableDeferred<TimelinePage>()
        var reads = 0
        val host = Host().apply {
            readPage = { _, _ ->
                when (++reads) {
                    1 -> first.await()
                    2 -> error("HISTORY_UNAVAILABLE")
                    else -> TimelinePage(listOf(historyAnswer("complete", 200)), null)
                }
            }
        }
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            controller.onForegrounded(); runCurrent()
            assertEquals(Loadable.Failed("HISTORY_UNAVAILABLE", isHistoryReadFailure = true), controller.state.value.timeline)
            controller.retryTimeline(); runCurrent()
            assertEquals(listOf("complete"), rows(controller).map { it.key })
        } finally { controller.close() }
    }

    @Test fun `历史请求期间已观测的无正文轮次不能在就绪后补播`() = runTest {
        val remote = CompletableDeferred<TimelinePage>()
        val host = Host().apply {
            readPage = { _, _ -> remote.await() }
            ownedGeneration = MutableStateFlow(GenerationSnapshot(null, GenerationState.IDLE))
        }
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            host.ownedGeneration?.value = GenerationSnapshot("before-ready", GenerationState.RUNNING, "a")
            runCurrent()
            remote.complete(TimelinePage(emptyList(), null))
            runCurrent()
            assertEquals(Loadable.Empty, controller.state.value.timeline)
            host.events.emit(VerifiedConversationEvent.TimelineUpsert(
                "live-after-ready", 300, 1, historyAnswer("first", 300).copy(state = "STREAMING", generationId = "before-ready"),
                StreamPresentationOrigin.LIVE,
            ))
            runCurrent()
            assertEquals(StreamPresentationOrigin.SNAPSHOT, rows(controller).single().presentation?.origin)
        } finally { controller.close() }
    }

    @Test fun `实时匿名工具由快照补名时仍按快照直接展示`() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            val step = step("named-later", 1, NativeExecutionStatus.RUNNING).copy(toolName = "")
            val row = historyAnswer("active", 300).copy(state = "STREAMING", generationId = "new-generation",
                executionSteps = listOf(step))
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("anonymous", 300, 1, row, StreamPresentationOrigin.LIVE))
            runCurrent()
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("hydrated-name", 301, 2,
                row.copy(executionSteps = listOf(step.copy(toolName = "read_file", revision = 2))),
                StreamPresentationOrigin.SNAPSHOT))
            runCurrent()
            val revealed = rows(controller).single { it.key == "active" }
            assertEquals("read_file", revealed.executionSteps.single().toolName)
            assertEquals(StreamPresentationOrigin.SNAPSHOT, revealed.presentation?.toolOrigins?.get("named-later"))
        } finally { controller.close() }
    }

    private fun historyAnswer(id: String, timestamp: Long) = TimelineMessage(
        id, "assistant", listOf(MessagePart.Text("历史正文 $id")), timestamp,
        state = "CONFIRMED", conversationId = ConversationId("a"),
    )

    @Test fun 普通正文首次恢复就带匹配生成终态且没有伪造工具步骤() = runTest {
        val host = Host().apply {
            generationState.value = GenerationState.COMPLETED
            history = listOf(
                TimelineMessage("answer", "assistant", listOf(MessagePart.Text("完整正文")), 200,
                    state = "STREAMING", conversationId = ConversationId("a"), generationId = "g"),
            )
        }
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            val answer = rows(controller).single { it.key == "answer" }
            assertEquals(GenerationState.COMPLETED, answer.executionGenerationState)
            assertTrue("明确终态只补 UI 元数据，不伪造执行步骤", answer.executionSteps.isEmpty())
            assertFalse(answer.executionFact)
        } finally { controller.close() }
    }

    @Test fun 普通正文生成终态不会被下一生成状态覆盖() = runTest {
        val host = Host().apply {
            history = listOf(
                TimelineMessage("answer", "assistant", listOf(MessagePart.Text("完整正文")), 200,
                    state = "STREAMING", conversationId = ConversationId("a"), generationId = "g"),
            )
        }
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            host.generationState.value = GenerationState.FAILED; runCurrent()
            assertEquals(GenerationState.FAILED, rows(controller).single { it.key == "answer" }.executionGenerationState)
            host.generationId.value = "next-generation"
            host.generationState.value = GenerationState.RUNNING; runCurrent()
            assertEquals(GenerationState.FAILED, rows(controller).single { it.key == "answer" }.executionGenerationState)
            assertEquals(GenerationState.RUNNING, controller.state.value.generation)
        } finally { controller.close() }
    }

    @Test fun offlineCompletedHistoryDoesNotReopenAnUnfinishedToolStep() = runTest {
        val call = step("old-call", 1, NativeExecutionStatus.RUNNING).copy(sourceMessageId = "old-tool", occurredAt = 150L)
        val host = Host().apply {
            generationId.value = null
            generationState.value = GenerationState.IDLE
            history = listOf(
                TimelineMessage("user-a", "user", listOf(MessagePart.Text("历史问题")), 100, state = "completed",
                    conversationId = ConversationId("a"), clientMessageId = ClientMessageId("client-a"), generationId = "old"),
                TimelineMessage("old-tool", "assistant", emptyList(), 150, conversationId = ConversationId("a"),
                    generationId = "old", executionSteps = listOf(call)),
            )
        }
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            val run = runs(controller).single()
            assertFalse("历史原提问已有权威终态，不能因工具缺结果重新运行", run.isStreaming)
            assertEquals(NativeExecutionStatus.UNKNOWN, (run.steps.single() as ExecutionStep.ToolCall).block.executionStatus)
        } finally { controller.close() }
    }

    @Test fun resultWithoutOptionalSourceFieldsKeepsTheOriginalCallPosition() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            val call = step("call", 1, NativeExecutionStatus.RUNNING).copy(sourceMessageId = "source", occurredAt = 150L)
            host.events.emit(update("g", 1, call)); runCurrent()
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("steer", 200, 1,
                TimelineMessage("steer", "user", listOf(MessagePart.Text("继续")), 200, conversationId = ConversationId("a"),
                    clientMessageId = ClientMessageId("steer"), generationId = "g")))
            runCurrent()
            val key = rows(controller).single { it.executionFact }.key
            host.events.emit(update("g", 2, step("call", 2))); runCurrent()
            val fact = rows(controller).single { it.executionFact }
            assertEquals(key, fact.key)
            assertEquals("source", fact.executionSteps.single().sourceMessageId)
            assertEquals(150L, fact.executionSteps.single().occurredAt)
            assertEquals("result", fact.executionSteps.single().output)
            assertTrue(rows(controller).indexOf(fact) < rows(controller).indexOfFirst { it.key == "steer" })
        } finally { controller.close() }
    }

    @Test fun failedGenerationRemainsFailedWhenAnotherGenerationStarts() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            host.events.emit(update("g", 1, step("failed", 1, NativeExecutionStatus.FAILED))); runCurrent()
            host.generationState.value = GenerationState.FAILED; runCurrent()
            host.generationId.value = "new-generation"
            host.generationState.value = GenerationState.RUNNING; runCurrent()
            assertEquals(GenerationState.FAILED, rows(controller).single { it.executionFact }.executionGenerationState)
            assertEquals(GenerationState.RUNNING, controller.state.value.generation)
        } finally { controller.close() }
    }

    @Test fun terminalReceiptForSteeringInputCannotFinishTheOriginalGeneration() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            controller.editDraft("继续原任务")
            controller.sendDraft(MessageDeliveryMode.STEER); runCurrent()
            val input = rows(controller).single { it.text == "继续原任务" }
            host.events.emit(update("g", 1, step("before", 1, NativeExecutionStatus.RUNNING)))
            host.events.emit(VerifiedConversationEvent.MessageStatus("steering-delivered", 200, ConversationId("a"),
                "steering-native", requireNotNull(input.clientMessageId), AgentMessageStatus.COMPLETED, 1, null, "g"))
            runCurrent()
            assertEquals(GenerationState.RUNNING, controller.state.value.generation)
            assertEquals(GenerationState.RUNNING, rows(controller).single { it.executionFact }.executionGenerationState)
        } finally { controller.close() }
    }

    @Test fun splitLiveExecutionSegmentsShareOnlyTheirOwnGenerationLifecycle() = runTest {
        val host = Host()
        val controller = controller(host)
        try {
            runCurrent(); controller.openThread("a"); runCurrent()
            val before = step("before", 1).copy(sourceMessageId = "source-before", occurredAt = 150L)
            val after = step("after", 2, NativeExecutionStatus.RUNNING).copy(sourceMessageId = "source-after", occurredAt = 250L)
            host.events.emit(update("g", 1, before)); runCurrent()
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("steer", 200, 1,
                TimelineMessage("steer", "user", listOf(MessagePart.Text("继续")), 200, conversationId = ConversationId("a"),
                    clientMessageId = ClientMessageId("steer"), generationId = "g")))
            host.events.emit(update("g", 2, before, after)); runCurrent()
            assertEquals(listOf(GenerationState.RUNNING, GenerationState.RUNNING),
                rows(controller).filter { it.executionFact }.map { it.executionGenerationState })
            val keys = rows(controller).filter { it.executionFact }.map { it.key }
            host.generationState.value = GenerationState.COMPLETED; runCurrent()
            assertEquals(listOf(GenerationState.COMPLETED, GenerationState.COMPLETED),
                rows(controller).filter { it.executionFact }.map { it.executionGenerationState })
            host.generationId.value = "new-generation"
            host.generationState.value = GenerationState.RUNNING; runCurrent()
            assertEquals(keys, rows(controller).filter { it.executionFact }.map { it.key })
            assertEquals(listOf(GenerationState.COMPLETED, GenerationState.COMPLETED),
                rows(controller).filter { it.executionFact }.map { it.executionGenerationState })
        } finally { controller.close() }
    }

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

    private fun step(id: String, revision: Long, status: NativeExecutionStatus = NativeExecutionStatus.COMPLETED) =
        NativeExecutionStep(id, "step-$id-$revision", "read_file", "{}", if (status == NativeExecutionStatus.COMPLETED) "result" else null,
            status, revision)

    private fun update(generation: String, revision: Long, vararg steps: NativeExecutionStep) =
        VerifiedConversationEvent.ExecutionStepsUpdated("execution-$generation-$revision", 300, ConversationId("a"),
            generation, revision, steps.toList(), "client-a", "user-a")

    private fun rows(controller: WorkbenchController) = (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty()
    private fun runs(controller: WorkbenchController) = TimelineDisplayModel().build(rows(controller), controller.state.value.generation)
        .filterIsInstance<TimelineDisplayItem.Execution>().map { it.run }

    private fun TestScope.controller(host: Host, storage: WorkbenchPersistence? = null) = WorkbenchController(
        this, host, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
        }, { ConversationScope("profile", "gateway", "account", "install") },
        persistence = storage, persistenceDispatcher = UnconfinedTestDispatcher(testScheduler), authoritativeMessageIds = true,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    private class Host : ConversationRepository, GenerationTracker {
        var history: List<TimelineMessage>? = null
        var readPage: (suspend (String, PageRequest) -> TimelinePage)? = null
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 32)
        var ownedGeneration: MutableStateFlow<GenerationSnapshot>? = null
        override val generationSnapshot get() = ownedGeneration
        override val generationId = MutableStateFlow<String?>("g")
        override val generationState = MutableStateFlow(GenerationState.RUNNING)
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
            listOf("a", "b").map { ConversationSummary(ConversationId(it), it, 0) }, null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = error("not creating")
        override suspend fun timeline(conversationId: String, page: PageRequest) = readPage?.invoke(conversationId, page) ?: TimelinePage(history ?: listOf(
            TimelineMessage("user-$conversationId", "user", listOf(MessagePart.Text("问题")), 100,
                conversationId = ConversationId(conversationId), clientMessageId = ClientMessageId("client-$conversationId"))), null)
        override suspend fun steerMessage(conversationId: String, message: OutgoingMessage) =
            MessageAcceptance(message.clientMessageId.value, message.clientMessageId.value, "g", MessageDeliveryMode.STEER, authoritative = false)
        override suspend fun submitMessage(message: OutgoingMessage) = error("tool observations cannot send messages")
        override suspend fun submitBatch(batch: MessageBatch) = error("tool observations cannot send batches")
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        override fun observeEvents(scope: ConversationScope) = events
    }

    private class MemoryPersistence(private val cached: TimelinePage? = null) : AwaitableWorkbenchPersistence {
        override suspend fun loadTimeline(conversationId: String) = cached
        override suspend fun loadKnownMediaMessages(): List<TimelineMessage> = emptyList()
        override suspend fun saveCheckpoint(checkpoint: WorkbenchCheckpoint) = save(checkpoint)
        override suspend fun saveSendAtomsDurably(conversationId: String, atoms: List<LocalSendAtom>) = saveSendAtoms(conversationId, atoms)
        override suspend fun flush() = Unit
        override suspend fun closeStore() = Unit
        var checkpoint: WorkbenchCheckpoint? = null
        private val atoms = mutableMapOf<String, List<LocalSendAtom>>()
        override fun load() = checkpoint
        override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
        override fun loadSendAtoms(conversationId: String) = atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) { this.atoms[conversationId] = atoms }
    }
}
