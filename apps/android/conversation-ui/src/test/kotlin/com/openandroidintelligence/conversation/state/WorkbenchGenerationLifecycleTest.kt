package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchGenerationLifecycleTest : WorkbenchGenerationLifecycleFixture() {
    @Test fun oldCompletionCannotSettleANewHermesSubmissionWithoutAGeneration() = runTest {
        assertOldTerminalKeepsNewSubmission(cancelled = false)
    }

    @Test fun oldCancellationCannotSettleANewHermesSubmissionWithoutAGeneration() = runTest {
        assertOldTerminalKeepsNewSubmission(cancelled = true)
    }

    private suspend fun TestScope.assertOldTerminalKeepsNewSubmission(cancelled: Boolean) {
        for (requestInFlight in listOf(false, true)) {
            val repository = Repository().apply {
                nativeAcceptance = true
                if (requestInFlight) sendGate = CompletableDeferred()
            }
            val controller = controller(repository)
            runCurrent()
            repository.events.emit(question())
            repository.events.emit(stream("old_progress", "gen_a", "旧轮次的部分回复"))
            runCurrent()
            repository.generationState.value = GenerationState.OUTCOME_UNKNOWN
            runCurrent()
            // 相同正文也必须使用本次主动发送的 client 身份。
            controller.editDraft("问题")
            controller.sendDraft()
            runCurrent()
            val newClient = repository.sent.single().clientMessageId
            assertNotEquals(ClientMessageId("cm_question"), newClient)
            assertNull(repository.generationId.value)
            assertEquals(GenerationState.QUEUED, controller.state.value.generation)

            repository.events.emit(if (cancelled) VerifiedConversationEvent.GenerationCancelled(
                "old_cancelled", 4, "gen_a", ConversationId("conv_a"),
            ) else terminal("gen_a", AgentMessageStatus.COMPLETED))
            runCurrent()

            assertEquals("旧终态不能结束等待首个 generation 的新请求",
                GenerationState.QUEUED, controller.state.value.generation)
            assertTrue(rows(controller).any { it.key == "old_progress" && !it.isStreaming })
            if (!cancelled) assertEquals(AgentMessageStatus.COMPLETED,
                rows(controller).single { it.clientMessageId == ClientMessageId("cm_question") }.messageStatus)
            assertNotEquals(AgentMessageStatus.COMPLETED,
                rows(controller).single { it.clientMessageId == newClient }.messageStatus)
            repository.sendGate?.complete(Unit)
            runCurrent()
            controller.close()
        }
    }

    @Test fun matchingClientTerminalSettlesANewHermesSubmissionWithoutATrackedGeneration() = runTest {
        for (status in listOf(AgentMessageStatus.COMPLETED, AgentMessageStatus.FAILED)) {
            val repository = Repository().apply { nativeAcceptance = true }
            val controller = controller(repository)
            runCurrent()
            controller.editDraft("新问题")
            controller.sendDraft()
            runCurrent()
            val newClient = repository.sent.single().clientMessageId
            assertNull(repository.generationId.value)
            val failure = if (status == AgentMessageStatus.FAILED) ConversationFailure(
                origin = ConversationFailureOrigin.REMOTE,
                code = "HERMES_REJECTED",
                message = "远端拒绝本次请求",
                details = "远端返回的原始详情",
            ) else null
            repository.events.emit(terminal("gen_new", status).copy(
                messageId = "new_user", clientMessageId = newClient, failure = failure,
            ))
            runCurrent()
            assertEquals(if (status == AgentMessageStatus.COMPLETED) GenerationState.COMPLETED else GenerationState.FAILED,
                controller.state.value.generation)
            val timeline = rows(controller)
            val userRow = timeline.single { it.isUser }
            assertEquals(newClient, userRow.clientMessageId)
            assertEquals(status, userRow.messageStatus)
            assertEquals("新问题", userRow.text)
            val diagnostics = timeline.filter { it.failureDiagnostic }
            if (failure == null) {
                assertTrue("完成回执不应产生失败诊断", diagnostics.isEmpty())
            } else {
                val diagnostic = diagnostics.single()
                assertNotEquals(userRow.key, diagnostic.key)
                assertEquals(newClient, diagnostic.clientMessageId)
                assertEquals("gen_new", diagnostic.generationId)
                assertEquals(failure, diagnostic.failure)
            }
            controller.close()
        }
    }

    @Test fun cancellationForTheMatchingClientGenerationSettlesWithoutATrackedGeneration() = runTest {
        val repository = Repository().apply { nativeAcceptance = true }
        val controller = controller(repository)
        runCurrent()
        controller.editDraft("新问题")
        controller.sendDraft()
        runCurrent()
        val newClient = repository.sent.single().clientMessageId
        repository.events.emit(terminal("gen_new", AgentMessageStatus.DELIVERED).copy(
            eventId = "new_delivered", messageId = "new_user", clientMessageId = newClient,
        ))
        runCurrent()
        assertNull(repository.generationId.value)
        repository.events.emit(VerifiedConversationEvent.GenerationCancelled(
            "new_cancelled", 4, "gen_new", ConversationId("conv_a"),
        ))
        runCurrent()
        assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        controller.close()
    }

    @Test fun aMatchingClientCannotSettleWithAnotherClientsSourceMessage() = runTest {
        val repository = Repository().apply { nativeAcceptance = true }
        val controller = controller(repository)
        runCurrent()
        repository.events.emit(question())
        runCurrent()
        controller.editDraft("新问题")
        controller.sendDraft()
        runCurrent()
        val newClient = repository.sent.single().clientMessageId
        repository.events.emit(terminal("gen_new", AgentMessageStatus.COMPLETED).copy(
            clientMessageId = newClient,
        ))
        runCurrent()
        assertEquals(GenerationState.QUEUED, controller.state.value.generation)
        controller.close()
    }

    @Test fun anOldTerminalWithoutAGenerationCannotSettleTheNewTrackedGeneration() = runTest {
        val repository = Repository().apply { nativeAcceptance = true }
        val controller = controller(repository)
        runCurrent()
        controller.editDraft("旧消息"); controller.sendDraft(); runCurrent()
        val oldClient = repository.sent.single().clientMessageId
        repository.generationState.value = GenerationState.OUTCOME_UNKNOWN
        runCurrent()
        controller.editDraft("新消息"); controller.sendDraft(); runCurrent()
        repository.generationId.value = "gen_new"
        repository.generationState.value = GenerationState.RUNNING
        runCurrent()

        repository.events.emit(terminal(null, AgentMessageStatus.COMPLETED).copy(
            messageId = "old_user", clientMessageId = oldClient,
        ))
        runCurrent()

        assertEquals(GenerationState.RUNNING, controller.state.value.generation)
        assertEquals("gen_new", repository.generationId.value)
        assertEquals(AgentMessageStatus.COMPLETED, rows(controller).single { it.clientMessageId == oldClient }.messageStatus)
        controller.close()
    }

    @Test fun anOldTerminalCannotSettleTheNewDraftBeforeItsSubmissionCoroutineRuns() = runTest {
        for (keepOldGeneration in listOf(false, true)) {
            for (cancelled in listOf(false, true)) {
                val repository = Repository().apply { nativeAcceptance = true }
                val controller = controller(repository)
                runCurrent()
                repository.events.emit(question()); runCurrent()
                repository.generationId.value = if (keepOldGeneration) "gen_a" else null
                repository.generationState.value = GenerationState.OUTCOME_UNKNOWN
                runCurrent()
                // 旧回执先进入消费队列，点击新发送后才处理；请求尚未调用仓库。
                repository.events.emit(if (cancelled) VerifiedConversationEvent.GenerationCancelled(
                    "old_cancelled", 4, "gen_a", ConversationId("conv_a"),
                ) else terminal("gen_a", AgentMessageStatus.COMPLETED))
                controller.editDraft("新消息")
                controller.sendDraft()
                runCurrent()

                assertEquals("旧编号尚未清除也不能结束新消息", GenerationState.QUEUED,
                    controller.state.value.generation)
                assertEquals(1, repository.sent.size)
                if (!cancelled) assertEquals(AgentMessageStatus.COMPLETED,
                    rows(controller).single { it.clientMessageId == ClientMessageId("cm_question") }.messageStatus)
                controller.close()
            }
        }
    }

    @Test fun unknownCancellationKeepsProgressAndReportsUncertainty() = runTest {
        val repository=Repository()
        val controller=controller(repository)
        advanceUntilIdle()
        repository.generationId.value="gen_a"
        repository.events.emit(stream("progress","gen_a","正在执行"))
        runCurrent()
        controller.stopGeneration()
        repository.cancelResult.complete(CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN,"STOP_UNCONFIRMED"))
        advanceUntilIdle()
        assertEquals(GenerationState.OUTCOME_UNKNOWN,controller.state.value.generation)
        assertTrue(rows(controller).single().isStreaming)
        assertEquals(UiR.string.conv_state_outcome_unknown.toString(),controller.state.value.notice)
    }

    @Test fun completionClosesProgressEvenWhenFinalContentHasADifferentIdAndText() = runTest {
        val repository=Repository()
        val controller=controller(repository)
        advanceUntilIdle()
        repository.generationId.value="gen_a"
        repository.events.emit(stream("progress","gen_a","正在查找资料"))
        repository.events.emit(stream("answer","gen_a","最终结论","CONFIRMED"))
        runCurrent()
        assertEquals("单条assistant完成不代表整个run完成",GenerationState.RUNNING,controller.state.value.generation)
        repository.generationId.value=null
        repository.events.emit(terminal("gen_a",AgentMessageStatus.COMPLETED))
        advanceUntilIdle()
        assertEquals(GenerationState.COMPLETED,controller.state.value.generation)
        assertFalse(rows(controller).any { it.isStreaming })
        assertEquals(listOf("最终结论"),rows(controller).filterNot { it.isUser }.map { it.text })
        repository.events.emit(stream("late_delta","gen_a","迟到分片"))
        advanceUntilIdle()
        assertFalse(rows(controller).any { it.isStreaming || it.text=="迟到分片" })
    }

    @Test fun oldGenerationCompletionDoesNotClearTheNextGenerationProgress() = runTest {
        val repository=Repository()
        val controller=controller(repository)
        advanceUntilIdle()
        repository.generationId.value="gen_b"
        repository.events.emit(stream("progress_b","gen_b","B还在运行"))
        runCurrent()
        repository.events.emit(terminal("gen_a",AgentMessageStatus.COMPLETED))
        advanceUntilIdle()
        assertEquals(GenerationState.RUNNING,controller.state.value.generation)
        assertTrue(rows(controller).single().isStreaming)
    }

    @Test fun failureAndCancellationBothCloseTheMatchingProgress() = runTest {
        for (cancelled in listOf(false,true)) {
            val repository=Repository()
            val controller=controller(repository)
            advanceUntilIdle()
            repository.generationId.value="gen_a"
            repository.events.emit(stream("progress","gen_a","部分回答"))
            runCurrent()
            repository.generationId.value=null
            repository.events.emit(if(cancelled) VerifiedConversationEvent.GenerationCancelled("cancelled",4,"gen_a",ConversationId("conv_a"))
                else terminal("gen_a",AgentMessageStatus.FAILED))
            advanceUntilIdle()
            assertEquals(if(cancelled) GenerationState.CANCELLED else GenerationState.FAILED,controller.state.value.generation)
            assertFalse(rows(controller).any { it.isStreaming })
            controller.close()
        }
    }

    @Test fun failedSnapshotSettlesPartialReplyAndRejectsLateProgress() = runTest {
        val repository = Repository().apply { useSnapshot = true }
        val controller = controller(repository)
        runCurrent()
        repository.publishSnapshot("gen_a", GenerationState.RUNNING)
        runCurrent()
        repository.events.emit(stream("partial", "gen_a", "已收到的正文"))
        runCurrent()
        repository.publishSnapshot("gen_a", GenerationState.FAILED)
        runCurrent()
        assertEquals(GenerationState.FAILED, controller.state.value.generation)
        assertFalse(rows(controller).any { it.isStreaming })
        assertTrue(rows(controller).any { it.text == "已收到的正文" })

        repository.publishSnapshot("gen_a", GenerationState.RUNNING)
        runCurrent()
        repository.events.emit(stream("late_with_turn", "gen_a", "同轮迟到分片"))
        repository.events.emit(stream("late_without_turn", null, "无轮次迟到分片"))
        runCurrent()
        assertEquals(GenerationState.FAILED, controller.state.value.generation)
        assertFalse(rows(controller).any { it.isStreaming || it.key.startsWith("late_") })
        controller.close()
    }

    @Test fun legacyTerminalBlocksLateUnidentifiedProgressButAllowsTheNextLocalTurn() = runTest {
        for (status in listOf(AgentMessageStatus.COMPLETED,AgentMessageStatus.FAILED)) {
            val repository=Repository()
            val controller=controller(repository)
            runCurrent()
            repository.events.emit(stream("legacy_first",null,"旧轮部分输出")); runCurrent()
            repository.events.emit(terminal(null,status)); runCurrent()
            val terminalState=controller.state.value.generation
            repository.events.emit(stream("legacy_first",null,"旧轮追加输出").copy(eventId="late_same_id",revision=2)); runCurrent()
            repository.events.emit(stream("legacy_late_new_id",null,"旧轮另一迟到分片")); runCurrent()
            assertEquals(terminalState,controller.state.value.generation)
            assertFalse(rows(controller).any { it.isStreaming })
            controller.editDraft("明确开始下一轮"); controller.sendDraft(); runCurrent()
            repository.events.emit(stream("legacy_next_turn",null,"新轮合法输出")); runCurrent()
            assertEquals(GenerationState.RUNNING,controller.state.value.generation)
            assertTrue(rows(controller).any { it.text=="新轮合法输出" && it.isStreaming })
            repository.events.emit(stream("legacy_first",null,"新轮开始后重放旧消息").copy(eventId="late_old_turn",revision=3)); runCurrent()
            assertFalse(rows(controller).any { it.text=="新轮开始后重放旧消息" })
            controller.close()
        }
    }

    @Test fun legacyTerminalBarrierIsThreadScopedAndANewerRemoteUserMessageCanOpenTheNextTurn() = runTest {
        val repository=Repository()
        val controller=controller(repository)
        runCurrent()
        repository.events.emit(stream("old_a",null,"A旧输出")); runCurrent()
        repository.events.emit(terminal(null,AgentMessageStatus.COMPLETED)); runCurrent()
        controller.openThread("conv_b"); runCurrent()
        val b=stream("new_b",null,"B合法输出")
        repository.events.emit(b.copy(message=b.message.copy(conversationId=ConversationId("conv_b")))); runCurrent()
        assertTrue(rows(controller).any { it.text=="B合法输出" && it.isStreaming })
        controller.openThread("conv_a"); runCurrent()
        repository.events.emit(stream("replayed_a",null,"A切回后旧输出")); runCurrent()
        assertFalse((controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().any { it.isStreaming })
        repository.events.emit(VerifiedConversationEvent.TimelineUpsert("remote_user",10,1,
            TimelineMessage("remote_user","user",listOf(MessagePart.Text("远端新问题")),10,conversationId=ConversationId("conv_a")))); runCurrent()
        repository.events.emit(stream("remote_answer",null,"远端新轮输出").let { it.copy(message=it.message.copy(timestamp=11)) }); runCurrent()
        assertTrue(rows(controller).any { it.text=="远端新轮输出" && it.isStreaming })
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
abstract class WorkbenchGenerationLifecycleFixture {
    internal fun question() = VerifiedConversationEvent.TimelineUpsert("question",1,1,
        TimelineMessage("msg_question","user",listOf(MessagePart.Text("问题")),1,"DELIVERED",
            ConversationId("conv_a"),clientMessageId=ClientMessageId("cm_question"),generationId="gen_a"))

    internal class MemoryPersistence : WorkbenchPersistence {
        var checkpoint: WorkbenchCheckpoint? = null
        private val atoms=mutableMapOf<String,List<LocalSendAtom>>()
        override fun load()=checkpoint
        override fun save(checkpoint:WorkbenchCheckpoint) { this.checkpoint=checkpoint }
        override fun loadSendAtoms(conversationId:String)=atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId:String,atoms:List<LocalSendAtom>) { this.atoms[conversationId]=atoms }
    }

    internal fun rows(controller:WorkbenchController)=(controller.state.value.timeline as Loadable.Ready).value

    internal fun stream(id:String,generation:String?,text:String,state:String="STREAMING")=VerifiedConversationEvent.TimelineUpsert(
        "event_$id",2,1,TimelineMessage(id,"assistant",listOf(MessagePart.Text(text)),2,state,ConversationId("conv_a"),generationId=generation))

    internal fun terminal(generation:String?,status:AgentMessageStatus)=VerifiedConversationEvent.MessageStatus(
        "terminal_$generation",3,ConversationId("conv_a"),"msg_question",ClientMessageId("cm_question"),status,2,
        if(status==AgentMessageStatus.FAILED) AgentMessageErrorCode.AGENT_UNAVAILABLE else null,generation)

    internal fun TestScope.controller(repository:Repository,batches:Boolean=false,persistence:WorkbenchPersistence?=null)=WorkbenchController(
        workbenchTestScope(),repository,object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId:String,languageCode:String)=AgentCommandCatalog(CatalogVersion("v1"),emptyList())
        },{ ConversationScope("p","g","a","i") },
        supportsMessageBatches=batches, persistence=persistence, persistenceDispatcher=StandardTestDispatcher(testScheduler),
        // 客户端默认立即发送；批处理用例需要一个可推进的合并窗口。
        debouncePolicy=if(batches) DebouncePolicy(delay=1_500.milliseconds) else DebouncePolicy(),
        onActiveThreadChanged={ id ->
            repository.generationId.value=null; repository.generationState.value=GenerationState.IDLE
            if (repository.useSnapshot) repository.publishSnapshot(null, GenerationState.IDLE, id)
        },
        replyTimeouts=WorkbenchController.ReplyTimeouts(enabled=false)).apply { conversationNoticeText = Int::toString }

    internal class Repository : ConversationRepository,GenerationTracker,MessageOutcomeQuery {
        override suspend fun queryReceipt(conversationId: String, clientMessageId: ClientMessageId) = MessageReceipt.NotFound
        override val generationId=MutableStateFlow<String?>(null)
        override val generationState=MutableStateFlow(GenerationState.IDLE)
        var useSnapshot = false
        private val snapshot = MutableStateFlow(GenerationSnapshot(null, GenerationState.IDLE))
        override val generationSnapshot: StateFlow<GenerationSnapshot>? get() = if (useSnapshot) snapshot else null
        fun publishSnapshot(id: String?, state: GenerationState, conversationId: String? = "conv_a") {
            snapshot.value = GenerationSnapshot(id, state, conversationId)
        }
        val events=MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity=16)
        val cancelResult=CompletableDeferred<CancelGenerationResult>()
        val cancelResults=mutableMapOf<String,CompletableDeferred<CancelGenerationResult>>()
        val cancellations=mutableListOf<Pair<String,String>>()
        var sendGate:CompletableDeferred<Unit>?=null
        var submitFailure:Throwable?=null
        var submissions=0
        val sent=mutableListOf<OutgoingMessage>()
        var nativeAcceptance=false
        override suspend fun listConversations(scope:ConversationScope,page:PageRequest)=ConversationPage(
            listOf(ConversationSummary(ConversationId("conv_a"),"A",1)),null)
        override suspend fun createConversation(scope:ConversationScope,clientConversationId:String)=Conversation(ConversationId("conv_new"),"",1)
        override suspend fun timeline(conversationId:String,page:PageRequest)=TimelinePage(emptyList(),null)
        override suspend fun submitMessage(message:OutgoingMessage):MessageAcceptance {
            submissions++
            sent += message
            sendGate?.await()
            submitFailure?.let { throw it }
            return MessageAcceptance(if (nativeAcceptance) message.clientMessageId.value else "message",
                message.clientMessageId.value, authoritative = !nativeAcceptance)
        }
        override suspend fun submitBatch(batch:MessageBatch):BatchAcceptance {
            sendGate?.await()
            submitFailure?.let { throw it }
            return BatchAcceptance(batch.batchId,batch.messages.associate { it.clientMessageId.value to "message_${it.clientMessageId.value}" })
        }
        override fun observeEvents(scope:ConversationScope):Flow<VerifiedConversationEvent> = events
        override suspend fun cancelGeneration(generationId:String,requestId:String):CancelGenerationResult=error("unscoped cancellation")
        override suspend fun cancelGeneration(conversationId:String,generationId:String,requestId:String):CancelGenerationResult {
            cancellations+=conversationId to generationId
            return (cancelResults[generationId] ?: cancelResult).await()
        }
    }
}
