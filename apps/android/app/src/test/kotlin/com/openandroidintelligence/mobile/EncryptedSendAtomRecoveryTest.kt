package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class EncryptedSendAtomRecoveryTest : EncryptedSendAtomFixture() {
    @Test fun `未派发事实和具体错误码独立持久化且受理后迟到的失败不能恢复重发许可`() = runBlocking {
        val errors = mapOf("first" to "MESSAGE_TEXT_TOO_LONG", "second" to "REMOTE_TRANSFER_TOO_LARGE")
        val failed = errors.map { (id, code) ->
            atom(id, "test").copy(submissionState = LocalSubmissionState.FAILED,
                submissionErrorCode = code, confirmedNotDelivered = true)
        }
        val first = EncryptedConversationMirror(context, accountScope, key)
        // 同时覆盖合并已有记录和首次写入失败记录。
        first.saveSendAtoms("conv_a", listOf(atom("first", "test")))
        first.saveSendAtoms("conv_a", failed)
        first.closeStore()

        val reopened = EncryptedConversationMirror(context, accountScope, key)
        val saved = reopened.loadSendAtoms("conv_a")
        assertEquals(errors, saved.associate { it.clientMessageId.value to it.submissionErrorCode })
        assertTrue(saved.all { it.submissionState == LocalSubmissionState.FAILED && it.confirmedNotDelivered })
        val accepted = listOf(saved.first().accepted("server1"), saved.last().identified("server2"))
        assertTrue(accepted.none { it.confirmedNotDelivered })
        reopened.saveSendAtoms("conv_a", accepted)
        reopened.saveSendAtoms("conv_a", failed)
        reopened.closeStore()

        val final = EncryptedConversationMirror(context, accountScope, key)
        val restored = final.loadSendAtoms("conv_a")
        assertEquals(2, restored.size)
        assertTrue(restored.all { it.submissionState == LocalSubmissionState.ACCEPTED })
        assertTrue(restored.none { it.confirmedNotDelivered || it.submissionErrorCode != null })
        final.closeStore()
    }

    @Test fun `旧版加密记录缺少未派发字段时不能根据校验码推断可重发`() = runBlocking {
        val original = EncryptedConversationMirror(context, accountScope, key)
        val legacy = mapOf(
            "conversationId" to "conv_a", "clientMessageId" to "legacy", "timestamp" to 1L,
            "parts" to listOf(mapOf("type" to "text", "text" to "test")),
            "submissionState" to "FAILED", "submissionErrorCode" to "MESSAGE_TEXT_TOO_LONG",
        )
        original.documents.write("send-atoms:conv_a", original.encode(mapOf("version" to 1, "atoms" to listOf(legacy))))
        original.closeStore()

        val reopened = EncryptedConversationMirror(context, accountScope, key)
        val restored = reopened.loadSendAtoms("conv_a").single()
        assertEquals("MESSAGE_TEXT_TOO_LONG", restored.submissionErrorCode)
        assertFalse(restored.confirmedNotDelivered)
        reopened.closeStore()
    }

    @Test fun controllerKeepsBothSendsAcrossThreadSwitchAndEncryptedMirrorReopenWithEmptyHostHistory() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val host = Host()
        val job = SupervisorJob()
        val controller = controller(CoroutineScope(coroutineContext + job), host, mirror)
        try {
            controller.openThread("conv_a")
            awaitReadyThread(controller, "conv_a")
            listOf("等待回复的第一条", "等待回复的第二条").forEach { text ->
                controller.editDraft(text)
                assertTrue(controller.state.value.canSend)
                controller.sendDraft()
                // 仓储会切换到 IO 线程，须等待持久发送完成。
                withTimeout(5_000) {
                    controller.state.first { state ->
                        state.draft.isEmpty() && state.composer == ComposerState.EDITING &&
                            state.pendingBatch.isEmpty() &&
                            (state.timeline as? Loadable.Ready)?.value?.none { it.pendingAcceptance } == true
                    }
                }
            }
            assertEquals(2, host.submissionCount)
            assertEquals(listOf("等待回复的第一条", "等待回复的第二条"), userTexts(controller))
            controller.openThread("conv_b")
            awaitReadyThread(controller, "conv_b")
            assertTrue(userTexts(controller).isEmpty())
            controller.openThread("conv_a")
            awaitReadyThread(controller, "conv_a")
            assertEquals(listOf("等待回复的第一条", "等待回复的第二条"), userTexts(controller))
        } finally {
            controller.closeAndAwait()
            job.cancel()
        }

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val restartJob = SupervisorJob()
        val restarted = controller(CoroutineScope(coroutineContext + restartJob), host, reopened)
        try {
            restarted.openThread("conv_a")
            awaitReadyThread(restarted, "conv_a")
            assertEquals(listOf("等待回复的第一条", "等待回复的第二条"), userTexts(restarted))
            assertEquals(2, reopened.loadSendAtoms("conv_a").size)
            assertTrue("远端基线不能写入本地发送副本", reopened.timeline("conv_a")!!.messages.isEmpty())
            assertTrue(EncryptedConversationMirror(context, accountScope.copy(accountId = "other_account"), key).loadSendAtoms("conv_a").isEmpty())
            File(context.noBackupFilesDir, "private-documents").walkTopDown().filter { it.isFile }.forEach {
                assertFalse(it.readBytes().decodeToString().contains("等待回复的第一条"))
            }
        } finally {
            restarted.closeAndAwait()
            restartJob.cancel()
        }
    }

    @Test fun statusBeforeReceiptAndIndependentContentRevisionSurviveReopenAndOlderWrites() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val original = atom("cm_one", "原正文")
        mirror.saveSendAtoms("conv_a", listOf(original))
        val events = listOf(
            status("evt_complete", "cm_one", AgentMessageStatus.COMPLETED, 8),
            VerifiedConversationEvent.TimelineUpsert("evt_edit", 2, 2, row("msg_cm_one", "远端编辑后的正文", "cm_one")),
            status("evt_old", "cm_one", AgentMessageStatus.QUEUED, 7),
        )
        val host = Host(events)
        MirroredConversationRepository(host, mirror).observeEvents(accountScope).toList()
        assertEquals("evt_old", host.cursor)
        mirror.saveSendAtoms("conv_a", listOf(original.accepted("msg_cm_one")))

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val durable = reopened.loadSendAtoms("conv_a").single()
        assertEquals(AgentMessageStatus.COMPLETED, durable.status)
        assertEquals(8L, durable.statusRevision)
        assertEquals(2L, durable.contentRevision)
        assertEquals("远端编辑后的正文", (durable.parts.single() as MessagePart.Text).value)
        assertEquals(1000L, durable.timestamp)
        val visible = MirroredConversationRepository(Host(), reopened).timeline("conv_a", PageRequest()).messages.single()
        assertEquals("completed", visible.state)
        assertEquals("远端编辑后的正文", (visible.parts.single() as MessagePart.Text).value)
    }

    @Test fun tombstoneSuppressesLocalAndLegacyRowsAcrossOldUpsertsAndEmptySnapshotRecovery() = runBlocking {
        writeVersionOne(
            messages = listOf(row("msg_legacy", "旧版已发送消息")),
            submission = mapOf("text" to "待确认消息", "ids" to emptyList<String>(), "revision" to 3,
                "conversationId" to "conv_a", "clientMessageId" to "cm_one"),
        )
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.load()
        mirror.saveSendAtoms("conv_a", mirror.loadSendAtoms("conv_a").map { it.accepted("msg_cm_one") })
        val events = listOf(
            VerifiedConversationEvent.TimelineTombstoned("evt_delete_atom", 3, "msg_cm_one", 3, ConversationId("conv_a")),
            VerifiedConversationEvent.TimelineTombstoned("evt_delete_legacy", 4, "msg_legacy", 4, ConversationId("conv_a")),
            VerifiedConversationEvent.TimelineUpsert("evt_stale_atom", 2, 2, row("msg_cm_one", "不应复活", "cm_one")),
            VerifiedConversationEvent.TimelineUpsert("evt_stale_legacy", 2, 2, row("msg_legacy", "不应复活")),
        )
        MirroredConversationRepository(Host(events), mirror).observeEvents(accountScope).toList()
        mirror.installBaseline(listOf(ConversationSummary(ConversationId("conv_a"), "会话", 1)),
            mapOf("conv_a" to TimelinePage(emptyList(), null, 5)), "evt_snapshot")
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        reopened.finishBaselineRecovery()
        val durable = reopened.loadSendAtoms("conv_a").single()
        assertEquals(3L, durable.tombstoneRevision)
        assertTrue("远端删除不能保留隐藏旧正文", durable.parts.isEmpty())
        val staleHost = Host().apply { rows = listOf(row("msg_legacy", "旧快照正文"), row("msg_cm_one", "旧快照正文", "cm_one")) }
        assertTrue(MirroredConversationRepository(staleHost, reopened).timeline("conv_a", PageRequest()).messages.isEmpty())
        assertTrue(reopened.timeline("conv_a")!!.messages.isEmpty())
        assertTrue(EncryptedConversationMirror(context,accountScope,key,Dispatchers.Unconfined).load()!!.messages.isEmpty())
    }

    @Test fun versionOneMigrationRetriesAfterFinalCheckpointFailureAndPreservesNewerLedgerFacts() {
        val legacyRows = listOf(row("msg_legacy", "旧消息的明确服务端身份"))
        val attachments = listOf(mapOf("id" to "att_one", "name" to "证据.txt", "mediaType" to "text/plain",
            "size" to 9, "sha256" to "hash", "state" to AttachmentState.VERIFIED.name))
        val batches = listOf(mapOf("batchId" to "cb_old", "conversationId" to "conv_b", "sealed" to true,
            "members" to listOf(mapOf("id" to "cm_batch", "text" to "冻结批次正文"))))
        writeVersionOne(legacyRows, mapOf("text" to "未知结果的正文", "ids" to listOf("att_one"), "revision" to 7,
            "conversationId" to "conv_a", "clientMessageId" to "cm_one"), attachments, batches)
        failRecordWrites("workbench")
        assertNotNull(runCatching { EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined).load() }.exceptionOrNull())
        assertEquals(1, JsonFields.int(rawWorkbench(), "version"))
        allowRecordWrites()

        val partiallyMigrated = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val confirmed = partiallyMigrated.loadSendAtoms("conv_a").single().accepted("msg_cm_one").copy(
            status = AgentMessageStatus.COMPLETED, statusRevision = 6,
        )
        partiallyMigrated.saveSendAtoms("conv_a", listOf(confirmed))
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val saved = reopened.load()!!
        assertEquals("保留的草稿", saved.draft)
        assertEquals("cm_one", saved.submission!!.clientMessageId)
        assertEquals("证据.txt", saved.attachments.single().filename)
        assertEquals("cb_old", saved.batches.single().batchId)
        assertEquals(AgentMessageStatus.COMPLETED, reopened.loadSendAtoms("conv_a").single().status)
        assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, reopened.loadSendAtoms("conv_b").single().submissionState)
        assertEquals(0L, reopened.loadSendAtoms("conv_b").single().timestamp)
        assertEquals(1, reopened.loadSendAtoms("conv_a").size)
        val query = MirroredConversationRepository(Host(), reopened)
        val visible = runBlocking { query.timeline("conv_a", PageRequest()).messages }
        assertEquals(listOf("msg_cm_one"), visible.map { it.id })
        assertEquals(MessageBodyOrigin.LOCAL_SUBMISSION, visible.single().bodyOrigin)
    }

    @Test fun deletionBeforeHttpAcceptanceStillSuppressesTheLateReceipt() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val prepared = atom("cm_one", "删除前尚未取得回执的正文")
        mirror.saveSendAtoms("conv_a", listOf(prepared))
        mirror.apply(VerifiedConversationEvent.TimelineTombstoned("evt_deleted", 1000, "msg_cm_one", 5, ConversationId("conv_a")))
        mirror.saveSendAtoms("conv_a", listOf(prepared.accepted("msg_cm_one")))
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        assertEquals(5L, reopened.loadSendAtoms("conv_a").single().tombstoneRevision)
        assertTrue(reopened.loadSendAtoms("conv_a").single().parts.isEmpty())
        assertTrue(MirroredConversationRepository(Host(), reopened).timeline("conv_a", PageRequest()).messages.isEmpty())
    }

    @Test fun emptyOutcomeQueryBindsOriginalIdentityWithoutLosingBodyOrSubmittingAgain() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a", listOf(atom("cm_one", "不能丢失的正文").copy(submissionState = LocalSubmissionState.OUTCOME_UNKNOWN)))
        val host = Host().apply { query = row("msg_cm_one", "").copy(parts = emptyList(), timestamp = 0, state = "accepted") }
        val repository = MirroredConversationRepository(host, mirror)
        val recovered = repository.queryMessage("conv_a", ClientMessageId("cm_one"))!!
        assertEquals(ClientMessageId("cm_one"), recovered.clientMessageId)
        assertEquals(ConversationId("conv_a"), recovered.conversationId)
        assertEquals("不能丢失的正文", (recovered.parts.single() as MessagePart.Text).value)
        assertEquals(1000L, recovered.timestamp)
        assertEquals("msg_cm_one", EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined).loadSendAtoms("conv_a").single().messageId)
        assertEquals(0, host.submissionCount)
    }

    @Test fun eventPersistenceFailureLeavesCursorReplayableAndRetryDurablyAppliesIt() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a", listOf(atom("cm_one", "原正文")))
        failRecordWrites("send-atom-record")
        val host = Host(listOf(status("evt_complete", "cm_one", AgentMessageStatus.COMPLETED, 1)))
        val repository = MirroredConversationRepository(host, mirror)
        assertTrue(runCatching { repository.observeEvents(accountScope).toList() }.exceptionOrNull() is IOException)
        assertEquals("evt_before", host.cursor)
        assertEquals(LocalSubmissionState.PREPARED, mirror.loadSendAtoms("conv_a").single().submissionState)
        allowRecordWrites()
        repository.observeEvents(accountScope).toList()
        assertEquals("evt_complete", host.cursor)
        assertEquals(AgentMessageStatus.COMPLETED, EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined).loadSendAtoms("conv_a").single().status)
    }

    @Test fun mirrorCommitBarrierHoldsTerminalSnapshotUntilInFlightApplyCompletes() = runBlocking {
        var pauseIo = false
        val pausedIo = ArrayDeque<Runnable>()
        val gatedIo = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                synchronized(pausedIo) {
                    if (pauseIo) {
                        pausedIo.addLast(block)
                        return
                    }
                }
                block.run()
            }
        }
        val mirror = EncryptedConversationMirror(context, accountScope, key, gatedIo)
        val liveEvents = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 8)
        val liveSnapshots = MutableStateFlow(GenerationSnapshot(null, GenerationState.IDLE, "conv_a"))
        val repository = liveRepository(liveEvents, liveSnapshots)
        val job = SupervisorJob()
        val ctrl = liveController(job, repository, mirror)
        try {
            ctrl.openThread("conv_a")
            awaitReadyThread(ctrl, "conv_a")
            ctrl.editDraft("等待镜像提交完成")
            ctrl.sendDraft()
            val pending = withTimeout(5_000) {
                ctrl.state.first { it.pendingBatch.size == 1 }
            }
            val clientId = pending.pendingBatch.single().key.removePrefix("local_")

            pauseIo = true
            sendAcceptance(liveEvents, clientId)
            liveSnapshots.value = GenerationSnapshot("turn-a", GenerationState.COMPLETED, "conv_a")

            assertTrue("事件落盘任务应被门控挂起", synchronized(pausedIo) { pausedIo.isNotEmpty() })
            assertNotEquals(
                "镜像事件仍在 IO 提交时终态快照不得提前越过占位",
                GenerationState.COMPLETED,
                ctrl.state.value.generation,
            )

            pauseIo = false
            while (true) {
                val next = synchronized(pausedIo) { pausedIo.removeFirstOrNull() } ?: break
                next.run()
            }

            withTimeout(5_000) { ctrl.state.first { it.generation == GenerationState.COMPLETED } }
            val rows = (ctrl.state.value.timeline as Loadable.Ready).value
            val userRow = rows.single { it.key == "user-a" && it.isUser }
            assertEquals(ClientMessageId(clientId), userRow.clientMessageId)
            assertTrue("终态放出时 pendingBatch 不应残留已确认占位", ctrl.state.value.pendingBatch.isEmpty())
        } finally {
            ctrl.closeAndAwait()
            job.cancel()
        }
    }

    private fun liveRepository(liveEvents: Flow<VerifiedConversationEvent>, liveSnapshots: StateFlow<GenerationSnapshot>) =
        object : ConversationRepository, GenerationTracker, StreamHealthSource, MessageOutcomeQuery {
            override val generationId = MutableStateFlow<String?>("turn-a")
            override val generationSnapshot: StateFlow<GenerationSnapshot> = liveSnapshots
            override val streamHealth = MutableStateFlow(StreamHealth.LIVE)
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
                listOf(ConversationSummary(ConversationId("conv_a"), "会话", 1L)),
                null,
            )
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null, 0)
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
                Conversation(ConversationId("conv_a"), "会话", 1L)
            override suspend fun submitMessage(message: OutgoingMessage) = submitMessage("conv_a", message)
            override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(
                batch.batchId,
                batch.messages.associate { it.clientMessageId.value to "user-${it.clientMessageId.value}" },
                "turn-a",
                authoritative = false,
            )
            override suspend fun submitMessage(conversationId: String, message: OutgoingMessage) =
                MessageAcceptance(message.clientMessageId.value, message.clientMessageId.value, "turn-a", authoritative = false)
            override suspend fun queryReceipt(conversationId: String, clientMessageId: ClientMessageId) = MessageReceipt.NotFound
            override fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent> = liveEvents
            override suspend fun cancelGeneration(generationId: String, requestId: String) =
                CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        }

    private fun liveController(job: Job, repository: ConversationRepository, mirror: EncryptedConversationMirror) =
        WorkbenchController(
            CoroutineScope(Dispatchers.Unconfined + job),
            MirroredConversationRepository(repository, mirror),
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
            },
            { accountScope },
            debouncePolicy = DebouncePolicy(delay = Duration.ZERO),
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
            clock = { 1000 },
            persistence = mirror,
            persistenceDispatcher = Dispatchers.Unconfined,
        )

    private suspend fun sendAcceptance(liveEvents: MutableSharedFlow<VerifiedConversationEvent>, clientId: String) {
        liveEvents.emit(
            VerifiedConversationEvent.MessageAccepted(
                eventId = "evt_acc_$clientId",
                occurredAt = 1001L,
                messageId = "user-a",
                correlationId = clientId,
                conversationId = ConversationId("conv_a"),
            ),
        )
        liveEvents.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_msg_$clientId",
                occurredAt = 1002L,
                revision = 2L,
                message = row("user-a", "等待镜像提交完成", clientId).copy(generationId = "turn-a"),
            ),
        )
    }
}
