package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchSendRegressionTest : WorkbenchSendFixture() {
    @Test fun firstSendCreatesOneConversationAndSendsTheOriginalDraft() = runTest {
        val repository = RecordingRepository()
        val controller = controller(repository)
        runCurrent()
        controller.editDraft("1111")
        controller.sendDraft()
        controller.sendDraft()
        advanceUntilIdle()
        assertEquals(1, repository.creates)
        assertEquals(listOf("1111"), repository.sent.map { it.text })
        assertEquals("conv_created", controller.state.value.activeThreadId)
    }

    @Test fun failedConversationCreationKeepsTheDraftForRetry() = runTest {
        val repository = RecordingRepository().apply { failCreate = true }
        val controller = controller(repository)
        runCurrent()
        controller.editDraft("保留这条消息")
        controller.sendDraft()
        advanceUntilIdle()
        assertEquals("保留这条消息", controller.state.value.draft)
        assertTrue(repository.sent.isEmpty())
        assertTrue(controller.state.value.notice.orEmpty().contains("CREATE_FAILED"))
    }

    @Test fun sendDraftImmediatelyTransitionsToQueuedGeneration() = runTest {
        val repository = RecordingRepository()
        val controller = controller(repository)
        runCurrent()
        controller.editDraft("hello assistant")
        controller.sendDraft()
        assertEquals(GenerationState.QUEUED, controller.state.value.generation)
        advanceUntilIdle()
    }

    @Test fun acceptedHttpMessageRemainsQueuedUntilMonotonicAgentStatusArrives() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 8)
        val repository = eventRepository(events)
        val controller = controller(repository)
        runCurrent()
        controller.editDraft("请读取这张图片")
        controller.sendDraft()
        advanceUntilIdle()

        val clientMessageId = repository.sent.single().clientMessageId
        var row = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
        assertEquals("HTTP accepted 只能表示 Gateway 排队", AgentMessageStatus.QUEUED, row.messageStatus)

        events.emit(statusEvent("evt_delivered", 2L, 2L, clientMessageId, AgentMessageStatus.DELIVERED))
        runCurrent()
        row = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
        assertEquals(AgentMessageStatus.DELIVERED, row.messageStatus)

        events.emit(statusEvent("evt_failed", 3L, 3L, clientMessageId, AgentMessageStatus.FAILED,
            AgentMessageErrorCode.AGENT_MEDIA_REJECTED))
        runCurrent()
        events.emit(statusEvent("evt_stale_delivered", 4L, 2L, clientMessageId, AgentMessageStatus.DELIVERED))
        runCurrent()

        row = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
        assertEquals("旧revision不得覆盖Agent失败状态", AgentMessageStatus.FAILED, row.messageStatus)
        assertEquals(AgentMessageErrorCode.AGENT_MEDIA_REJECTED, row.messageStatusErrorCode)
        assertNull(controller.state.value.notice)
        assertEquals(AgentMessageErrorCode.AGENT_MEDIA_REJECTED,
            (controller.state.value.timeline as Loadable.Ready).value.single { it.failureDiagnostic }.messageStatusErrorCode)
        controller.cancel()
    }

    private fun statusEvent(
        id: String, timestamp: Long, revision: Long, clientId: ClientMessageId, status: AgentMessageStatus,
        errorCode: AgentMessageErrorCode? = null,
    ) = VerifiedConversationEvent.MessageStatus(
        eventId = id, occurredAt = timestamp, conversationId = ConversationId("conv_created"),
        messageId = "msg_server", clientMessageId = clientId, status = status, revision = revision, errorCode = errorCode,
    )

    @Test fun messageAcceptedRequiresExactMatchAndNotBlankCorrelationId() = runTest {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>()
        val submitGate = CompletableDeferred<Unit>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
                submitGate.await()
                return MessageAcceptance("msg_srv", message.clientMessageId.value)
            }
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        controller.editDraft("test message")
        controller.sendDraft()
        runCurrent()

        val pending = controller.state.value.pendingBatch
        assertTrue(pending.isNotEmpty())
        val localKey = pending.first().key
        val clientMsgId = localKey.removePrefix("local_")

        eventFlow.emit(VerifiedConversationEvent.MessageAccepted("evt_acc_blank", 1000L, "msg_srv", "", ConversationId("conv_1")))
        advanceUntilIdle()
        assertEquals(pending.size, controller.state.value.pendingBatch.size)

        eventFlow.emit(VerifiedConversationEvent.MessageAccepted("evt_acc_partial", 1000L, "msg_srv", clientMsgId.take(5), ConversationId("conv_1")))
        advanceUntilIdle()
        assertEquals(pending.size, controller.state.value.pendingBatch.size)

        eventFlow.emit(VerifiedConversationEvent.MessageAccepted("evt_acc_exact", 1000L, "msg_srv", clientMsgId, ConversationId("conv_1")))
        advanceUntilIdle()
        assertTrue(controller.state.value.pendingBatch.isEmpty())
        submitGate.complete(Unit)
        coroutineContext.cancelChildren()
    }

    @Test fun renderTimelineMergesPendingLocalBatchWithMirroredMessages() = runTest {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>()
        val submitGate = CompletableDeferred<Unit>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
                submitGate.await()
                return MessageAcceptance("msg_srv", message.clientMessageId.value)
            }
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        controller.editDraft("my pending draft")
        controller.sendDraft()
        runCurrent()

        var entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(1, entries.size)
        assertEquals("my pending draft", entries.first().text)

        val streamTime = System.currentTimeMillis() + 100L
        eventFlow.emit(upsert(
            "evt_stream", streamTime, 1L, "msg_assistant_stream", "conv_1",
            "Assistant is replying...", "STREAMING",
        ))
        runCurrent()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(2, entries.size)
        assertEquals("my pending draft", entries[0].text)
        assertEquals("Assistant is replying...", entries[1].text)
        submitGate.complete(Unit)
        coroutineContext.cancelChildren()
    }

    @Test fun batchMembersAreMirroredUnderTheGatewaysMessageId() = runTest {
        val repository = object : RecordingRepository() {
            override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance {
                sent += batch.messages
                val localId = batch.messages.first().clientMessageId.value
                return BatchAcceptance(
                    batchId = batch.batchId,
                    memberIds = mapOf(localId to "msg_batch_server"),
                )
            }
        }
        val controller = batchedController(repository)
        runCurrent()
        controller.editDraft("批量发送的消息")
        controller.sendDraft()
        runCurrent()
        advanceTimeBy(1_501L)
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(1, entries.size)
        assertEquals(
            "批量成员必须以 Gateway 颁发的 messageId 建镜像，否则同一条消息会以本地 id 再出现一次",
            "msg_batch_server",
            entries.first().key,
        )
        controller.cancel()
    }

    @Test fun aNetworkFailureKeepsTheUnconfirmedMessageAndRestoresTheDraft() = runTest {
        val attempts = mutableListOf<OutgoingMessage>()
        val repository = object : RecordingRepository() {
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
                attempts += message
                throw java.io.IOException("offline")
            }
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()
        controller.editDraft("会失败的消息")
        controller.sendDraft()
        advanceUntilIdle()

        assertTrue(
            "发送失败后不得残留待发条目，否则用户重试会让同一条消息出现两次",
            controller.state.value.pendingBatch.isEmpty(),
        )
        val entries = (controller.state.value.timeline as Loadable.Ready).value
        val retained = entries.single { it.text == "会失败的消息" }
        assertEquals("网络中断后保留原客户端身份", "local_${attempts.single().clientMessageId.value}", retained.key)
        assertTrue("未知结果必须显示为未确认，不能表现为已受理", retained.pendingAcceptance)
        assertNull("网络中断不能伪造 Agent 状态", retained.messageStatus)
        assertNull("未知结果不能当作明确拒绝", retained.submissionFailureCode)
        assertTrue(controller.state.value.notice?.startsWith("SEND_OUTCOME_UNKNOWN:") == true)
        assertEquals("失败的消息必须回到输入框供用户重试", "会失败的消息", controller.state.value.draft)
        controller.cancel()
    }

    @Test fun `终态快照在发送原子持久化完成前到达时不得在pendingBatch残留已确认用户消息占位`() = runTest {
        val gate = PersistenceGate()
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>()
        val snapshot = kotlinx.coroutines.flow.MutableStateFlow(GenerationSnapshot(null, GenerationState.IDLE, "conv_1"))
        val controller = gatedController(eventFlow, snapshot, gate)
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()

        controller.editDraft("并发确认消息")
        controller.sendDraft()
        runCurrent()

        val clientId = controller.state.value.pendingBatch.single().key.removePrefix("local_")
        // 模拟原生用户回声先到但尚未携带 clientMessageId。
        eventFlow.emit(upsert(
            "evt_user_raw", 1000L, 1L, "user-a", "conv_1",
            "并发确认消息", "CONFIRMED", sender = "user", generation = "turn-a",
        ))
        runCurrent()

        // 暂停 acceptSendAtom 初次持久化调度：即使终态快照提前到达，也不得在事件落盘完成前放出半结算状态。
        gate.pausePersistence = true
        val acceptedJob = launch { eventFlow.emit(accepted(clientId)) }
        runCurrent()
        assertTrue("应已停在 acceptSendAtom 持久化调度挂起点", gate.pausedWrites.isNotEmpty())

        // 持久化写盘尚未完成时，generationJob 收到终态 COMPLETED，应等待在途事件应用完毕再结算。
        snapshot.value = GenerationSnapshot("turn-a", GenerationState.COMPLETED, "conv_1")
        runCurrent()
        assertNotEquals(GenerationState.COMPLETED, controller.state.value.generation)

        gate.resumeWrites(this)
        acceptedJob.join()

        assertSettled(controller, clientId)
        controller.cancel()
        coroutineContext.cancelChildren()
    }

    private fun assertSettled(controller: WorkbenchController, clientId: String) {
        assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
        val entries = (controller.state.value.timeline as Loadable.Ready).value
        val settledUser = entries.single { it.key == "user-a" && it.isUser }
        assertEquals(ClientMessageId(clientId), settledUser.clientMessageId)
        assertEquals(AgentMessageStatus.DELIVERED, settledUser.messageStatus)
        assertFalse(
            "确认原生用户身份后对应发送成员不应残留待接收占位",
            controller.state.value.pendingBatch.any { it.key.removePrefix("local_") == clientId },
        )
        assertTrue(controller.state.value.pendingBatch.isEmpty())
    }

    private fun accepted(clientId: String) =
        VerifiedConversationEvent.MessageAccepted(
            eventId = "user-accepted:$clientId",
            occurredAt = 1001L,
            messageId = "user-a",
            correlationId = clientId,
            conversationId = ConversationId("conv_1"),
        )

    private class PersistenceGate : kotlinx.coroutines.CoroutineDispatcher() {
        var pausePersistence = false
        val pausedWrites = ArrayDeque<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            if (pausePersistence) pausedWrites.addLast(block) else block.run()
        }

        fun resumeWrites(scope: TestScope) {
            pausePersistence = false
            while (pausedWrites.isNotEmpty()) {
                while (pausedWrites.isNotEmpty()) pausedWrites.removeFirst().run()
                scope.runCurrent()
            }
        }
    }

    private fun TestScope.gatedController(
        eventFlow: MutableSharedFlow<VerifiedConversationEvent>,
        snapshot: kotlinx.coroutines.flow.StateFlow<GenerationSnapshot>,
        gatedPersistenceDispatcher: PersistenceGate,
    ): WorkbenchController {
        val repository = object : RecordingRepository() {
            override val generationSnapshot: kotlinx.coroutines.flow.StateFlow<GenerationSnapshot> = snapshot
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
                sent += message
                return MessageAcceptance("user-a", message.clientMessageId.value, "turn-a", authoritative = false)
            }
        }
        val atomsByThread = linkedMapOf<String, List<LocalSendAtom>>()
        var savedCheckpoint: WorkbenchCheckpoint? = null
        val persistence = object : WorkbenchPersistence {
            override fun load() = savedCheckpoint
            override fun save(checkpoint: WorkbenchCheckpoint) { savedCheckpoint = checkpoint }
            override fun loadSendAtoms(conversationId: String) = atomsByThread[conversationId].orEmpty()
            override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) {
                atomsByThread[conversationId] = atoms.toList()
            }
        }
        return WorkbenchController(
            workbenchTestScope(), repository, catalogRepository(), ::testScopeIdentity,
            persistence = persistence,
            persistenceDispatcher = gatedPersistenceDispatcher,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )
    }
}
