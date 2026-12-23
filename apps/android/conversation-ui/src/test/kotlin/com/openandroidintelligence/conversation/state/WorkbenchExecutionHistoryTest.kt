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
class WorkbenchExecutionHistoryTest : WorkbenchNativeExecutionEventsFixture() {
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

    @Test fun `重开生成中的会话保留首屏和补拉基线及此后的实时后缀`() = runTest {
        val first = historyAnswer("continued", 100).copy(
            state = "STREAMING", generationId = "continuing", contentRevision = 1,
            timelineSteps = listOf(ExecutionTimelineStep.ThinkingStep("thought", "思考", complete = false)),
        )
        val host = Host().apply {
            readPage = { id, _ -> TimelinePage(listOf(first).filter { id == "a" }, null) }
        }
        val controller = controller(host)
        fun result() = rows(controller).single { it.key == first.id }
        suspend fun publish(message: TimelineMessage, origin: StreamPresentationOrigin) {
            val revision = requireNotNull(message.contentRevision)
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("continued-$revision", 100, revision, message, origin))
            runCurrent()
        }
        try {
            runCurrent()
            controller.openThread("a"); runCurrent()
            controller.openThread("b"); runCurrent()
            controller.openThread("a"); runCurrent()
            val baseline = result().text
            assertEquals(StreamPresentationOrigin.SNAPSHOT, result().presentation?.origin)
            val appended = first.copy(parts = listOf(MessagePart.Text(baseline + "实时新增")), contentRevision = 2,
                executionSteps = listOf(step("cached-tool", 1)))
            publish(appended, StreamPresentationOrigin.LIVE)
            assertEquals(StreamPresentationOrigin.LIVE, result().presentation?.origin)
            assertEquals(baseline.length, result().presentation?.snapshotTextLength)
            assertEquals(StreamPresentationOrigin.SNAPSHOT, result().presentation?.toolOrigins?.get("cached-tool"))

            val recovered = appended.copy(parts = listOf(MessagePart.Text(baseline + "实时新增与断线补文")), contentRevision = 3)
            publish(recovered, StreamPresentationOrigin.SNAPSHOT)
            assertEquals(StreamPresentationOrigin.SNAPSHOT, result().presentation?.origin)
            val continuation = recovered.copy(contentRevision = 4,
                timelineSteps = listOf(ExecutionTimelineStep.ThinkingStep("thought", "思考后继续推理", complete = false)))
            publish(continuation, StreamPresentationOrigin.LIVE)
            assertEquals("思考后继续推理", result().timelineSteps.filterIsInstance<ExecutionTimelineStep.ThinkingStep>().single().text)
            assertEquals(StreamPresentationOrigin.LIVE, result().presentation?.origin)
            assertEquals(result().text.length, result().presentation?.snapshotTextLength)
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
}

@OptIn(ExperimentalCoroutinesApi::class)
abstract class WorkbenchNativeExecutionEventsFixture {
    internal fun step(id: String, revision: Long, status: NativeExecutionStatus = NativeExecutionStatus.COMPLETED) =
        NativeExecutionStep(id, "step-$id-$revision", "read_file", "{}", if (status == NativeExecutionStatus.COMPLETED) "result" else null,
            status, revision)

    internal fun update(generation: String, revision: Long, vararg steps: NativeExecutionStep) =
        VerifiedConversationEvent.ExecutionStepsUpdated("execution-$generation-$revision", 300, ConversationId("a"),
            generation, revision, steps.toList(), "client-a", "user-a")

    internal fun rows(controller: WorkbenchController) = (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty()

    internal fun runs(controller: WorkbenchController) = TimelineDisplayModel().build(rows(controller), controller.state.value.generation)
        .filterIsInstance<TimelineDisplayItem.Execution>().map { it.run }

    internal fun TestScope.controller(host: Host, storage: WorkbenchPersistence? = null) = WorkbenchController(
        this, host, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
        }, { ConversationScope("profile", "gateway", "account", "install") },
        persistence = storage, persistenceDispatcher = UnconfinedTestDispatcher(testScheduler), authoritativeMessageIds = true,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    internal class Host : ConversationRepository, GenerationTracker {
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

    internal class MemoryPersistence(private val cached: TimelinePage? = null) : AwaitableWorkbenchPersistence {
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
