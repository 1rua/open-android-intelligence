package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import java.io.ByteArrayInputStream
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchSendRegressionTest {
    @Test fun localOriginalSurvivesRemoteEchoAndProjectionRetraction() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 8)
        var snapshot = TimelinePage(emptyList(), null)
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = snapshot
        }
        val controller = controller(repository)
        val original = "  <system-reminder>用户发送的原稿</system-reminder>  "
        fun userRow() = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
        try {
            runCurrent()
            controller.openThread("conv_a")
            runCurrent()
            controller.editDraft(original)
            controller.sendDraft()
            assertEquals(original, userRow().text)
            advanceUntilIdle()
            val clientId = repository.sent.single().clientMessageId
            val echo = TimelineMessage("msg_server", "user", listOf(MessagePart.Text("宿主改写的回声")), 10,
                conversationId = ConversationId("conv_a"), clientMessageId = clientId, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE)
            events.emit(VerifiedConversationEvent.TimelineUpsert("echo", 10, 10, echo))
            runCurrent()
            assertEquals("msg_server", userRow().key)
            assertEquals(original, userRow().text)

            val assistant = echo.copy(id = "assistant_draft", sender = "assistant", clientMessageId = null,
                state = "STREAMING", localPlaceholder = true, parts = listOf(MessagePart.Text("临时回复")))
            fun assistantVisible() = (controller.state.value.timeline as Loadable.Ready).value.any { it.key == assistant.id }
            events.emit(VerifiedConversationEvent.TimelineUpsert("assistant", 10, 10, assistant))
            runCurrent()
            assertTrue(assistantVisible())
            val partial = assistant.copy(contentRevision = 12L, hasUnverifiedBody = true, verifiedBodyRevision = 10L)
            events.emit(VerifiedConversationEvent.TimelineUpsert("newer-attachment", 12L, 12L, partial))
            events.emit(VerifiedConversationEvent.TimelineTombstoned("late-retraction", 11L, assistant.id, 11L,
                assistant.conversationId, projectionOnly = true))
            runCurrent()
            assertFalse(assistantVisible())
            events.emit(VerifiedConversationEvent.TimelineUpsert("another-attachment", 13L, 13L, partial.copy(contentRevision = 13L)))
            runCurrent()
            assertFalse(assistantVisible())
            snapshot = TimelinePage(emptyList(), null, projectionRetractions = mapOf(assistant.id to 11L, echo.id to 11L))
            controller.retryTimeline()
            runCurrent()
            assertFalse(assistantVisible())
            assertEquals(original, userRow().text)

            // 镜像为新连接分配更高的修订，后续事件仍按同一序列比较。
            val reconnected = assistant.copy(contentRevision = 200L)
            snapshot = TimelinePage(listOf(reconnected), null)
            controller.retryTimeline()
            runCurrent()
            assertTrue(assistantVisible())
            events.emit(VerifiedConversationEvent.TimelineTombstoned("hide-new", 12L, assistant.id, 201L,
                assistant.conversationId, projectionOnly = true))
            runCurrent()
            events.emit(VerifiedConversationEvent.TimelineUpsert("late-old", 13L, 100L, assistant))
            runCurrent()
            controller.retryTimeline()
            runCurrent()
            assertFalse(assistantVisible())
            events.emit(VerifiedConversationEvent.TimelineTombstoned("actual-delete", 14L, assistant.id, 202L, assistant.conversationId))
            events.emit(VerifiedConversationEvent.TimelineUpsert("after-delete", 15L, 300L, assistant.copy(contentRevision = 300L)))
            runCurrent()
            assertFalse(assistantVisible())

            events.emit(VerifiedConversationEvent.TimelineTombstoned("hide", 11, "msg_server", 11,
                ConversationId("conv_a"), projectionOnly = true))
            runCurrent()
            assertEquals(original, userRow().text)

            events.emit(VerifiedConversationEvent.TimelineTombstoned("delete", 10, "msg_server", 10, ConversationId("conv_a")))
            runCurrent()
            assertTrue((controller.state.value.timeline as Loadable.Ready).value.none { it.isUser })
        } finally {
            controller.cancel()
        }
    }

    @Test fun restoredAttachmentStatusAndRetryContinueToUpdateTheWorkbench() = runTest {
        val repository=RecordingRepository()
        val restored=AttachmentDraft(AttachmentDraftId("restored"),"note.txt","text/plain",3,"0".repeat(64),AttachmentState.VERIFYING)
        val state=kotlinx.coroutines.flow.MutableStateFlow(AttachmentDraftState(restored.id,AttachmentState.VERIFYING))
        val coordinator=object: RecordingAttachmentCoordinator() {
            override fun restoredDrafts()=listOf(restored)
            override fun observe(draftId: String)=state
            override fun retry(draftId: String) { state.value=AttachmentDraftState(restored.id,AttachmentState.VERIFIED,progress=1f) }
        }
        val persistence=object: WorkbenchPersistence {
            override fun load()=WorkbenchCheckpoint(emptyList(),null,"",emptyList(),emptyMap(),"hello",1,listOf(restored),null,emptySet(),emptySet())
            override fun save(checkpoint: WorkbenchCheckpoint)=Unit
            override fun loadSendAtoms(conversationId: String)=emptyList<LocalSendAtom>()
            override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>)=Unit
        }
        val controller=WorkbenchController(this,repository,object: AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String,languageCode: String)=AgentCommandCatalog(CatalogVersion("v1"),emptyList())
        },{ConversationScope("profile","gateway","account","install")},attachmentCoordinator=coordinator,
            persistence=persistence,persistenceDispatcher=UnconfinedTestDispatcher(testScheduler),
            replyTimeouts=WorkbenchController.ReplyTimeouts(enabled=false))
        runCurrent()
        state.value=AttachmentDraftState(restored.id,AttachmentState.RETRYABLE_FAILURE,errorMessage="ATTACHMENT_EXPIRED")
        runCurrent()
        assertEquals(AttachmentState.RETRYABLE_FAILURE,controller.state.value.attachments.single().state)
        controller.retryAttachment(restored.id.value);runCurrent()
        assertEquals(AttachmentState.VERIFIED,controller.state.value.attachments.single().state)
        controller.sendDraft();advanceUntilIdle()
        assertEquals(listOf("att_restored"),repository.sent.single().attachmentIds)
        controller.cancel()
    }
    @Test fun editingTheNextDraftDoesNotWithdrawAFrozenAttachmentSubmission() = runTest {
        val repository = RecordingRepository()
        val upload = kotlinx.coroutines.flow.MutableStateFlow(
            AttachmentDraftState(AttachmentDraftId("draft_1"), AttachmentState.UPLOADING),
        )
        val coordinator = object : RecordingAttachmentCoordinator() {
            override suspend fun prepare(selection: LocalAttachmentSelection) =
                super.prepare(selection).copy(state = AttachmentState.UPLOADING)
            override fun observe(draftId: String) = upload
        }
        val controller = controllerWithAttachments(repository, coordinator)
        try {
            runCurrent()
            controller.openThread("conv_attachment")
            runCurrent()
            controller.addAttachment(LocalAttachmentSelection("report.pdf", "application/pdf",
                AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }))
            runCurrent()
            controller.editDraft("已冻结的附件问题")
            controller.sendDraft()
            val before = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
            assertEquals(ComposerState.WAITING_ATTACHMENTS, controller.state.value.composer)
            assertTrue(repository.sent.isEmpty())

            controller.editDraft("下一条尚未发送的草稿")
            runCurrent()
            val pending = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
            assertEquals("编辑新草稿不能移除上一条冻结气泡", before.key, pending.key)
            assertEquals("已冻结的附件问题", pending.text)
            assertEquals("下一条尚未发送的草稿", controller.state.value.draft)
            assertTrue(repository.sent.isEmpty())

            upload.value = AttachmentDraftState(AttachmentDraftId("draft_1"), AttachmentState.VERIFIED, progress = 1f)
            runCurrent()
            assertEquals(listOf("已冻结的附件问题"), repository.sent.map { it.text })
            assertEquals(before.clientMessageId, repository.sent.single().clientMessageId)
            assertEquals(listOf("att_draft_1"), repository.sent.single().attachmentIds)
            assertEquals("下一条尚未发送的草稿", controller.state.value.draft)
        } finally {
            controller.close()
        }
    }

    @Test fun anExplicitCancelStillWithdrawsAFrozenAttachmentSubmission() = runTest {
        val repository = RecordingRepository()
        val upload = kotlinx.coroutines.flow.MutableStateFlow(
            AttachmentDraftState(AttachmentDraftId("draft_1"), AttachmentState.UPLOADING),
        )
        val coordinator = object : RecordingAttachmentCoordinator() {
            override suspend fun prepare(selection: LocalAttachmentSelection) =
                super.prepare(selection).copy(state = AttachmentState.UPLOADING)
            override fun observe(draftId: String) = upload
        }
        val controller = controllerWithAttachments(repository, coordinator)
        try {
            runCurrent()
            controller.openThread("conv_attachment")
            runCurrent()
            controller.addAttachment(LocalAttachmentSelection("report.pdf", "application/pdf",
                AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }))
            runCurrent()
            controller.editDraft("已冻结的附件问题")
            controller.sendDraft()
            controller.editDraft("下一条尚未发送的草稿")
            controller.cancelPendingSubmission()
            runCurrent()
            assertEquals("显式取消只撤回冻结消息，不能覆盖新草稿", "下一条尚未发送的草稿", controller.state.value.draft)
            assertEquals(ComposerState.EDITING, controller.state.value.composer)
            assertTrue((controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().none { it.isUser })

            upload.value = AttachmentDraftState(AttachmentDraftId("draft_1"), AttachmentState.VERIFIED, progress = 1f)
            runCurrent()
            assertTrue("显式取消后上传完成也不能自动发送", repository.sent.isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test fun acceptedHttpMessageRemainsQueuedUntilMonotonicAgentStatusArrives() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 8)
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
        }
        val controller = controller(repository)
        runCurrent()
        controller.editDraft("请读取这张图片")
        controller.sendDraft()
        advanceUntilIdle()

        val clientMessageId = repository.sent.single().clientMessageId
        var row = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
        assertEquals("HTTP accepted 只能表示 Gateway 排队", AgentMessageStatus.QUEUED, row.messageStatus)

        events.emit(
            VerifiedConversationEvent.MessageStatus(
                eventId = "evt_delivered",
                occurredAt = 2L,
                conversationId = ConversationId("conv_created"),
                messageId = "msg_server",
                clientMessageId = clientMessageId,
                status = AgentMessageStatus.DELIVERED,
                revision = 2L,
                errorCode = null,
            ),
        )
        runCurrent()
        row = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
        assertEquals(AgentMessageStatus.DELIVERED, row.messageStatus)

        events.emit(
            VerifiedConversationEvent.MessageStatus(
                eventId = "evt_failed",
                occurredAt = 3L,
                conversationId = ConversationId("conv_created"),
                messageId = "msg_server",
                clientMessageId = clientMessageId,
                status = AgentMessageStatus.FAILED,
                revision = 3L,
                errorCode = AgentMessageErrorCode.AGENT_MEDIA_REJECTED,
            ),
        )
        runCurrent()
        events.emit(
            VerifiedConversationEvent.MessageStatus(
                eventId = "evt_stale_delivered",
                occurredAt = 4L,
                conversationId = ConversationId("conv_created"),
                messageId = "msg_server",
                clientMessageId = clientMessageId,
                status = AgentMessageStatus.DELIVERED,
                revision = 2L,
                errorCode = null,
            ),
        )
        runCurrent()

        row = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
        assertEquals("旧revision不得覆盖Agent失败状态", AgentMessageStatus.FAILED, row.messageStatus)
        assertEquals(AgentMessageErrorCode.AGENT_MEDIA_REJECTED, row.messageStatusErrorCode)
        assertNull(controller.state.value.notice)
        assertEquals(AgentMessageErrorCode.AGENT_MEDIA_REJECTED,
            (controller.state.value.timeline as Loadable.Ready).value.single { it.failureDiagnostic }.messageStatusErrorCode)
        controller.cancel()
    }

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
        // Check state immediately after sendDraft
        assertEquals(GenerationState.QUEUED, controller.state.value.generation)
        advanceUntilIdle()
    }

    @Test fun sendingConsecutiveMessagesDuringReplyKeepsCurrentGenerationAndDebouncesThem() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val batches = mutableListOf<MessageBatch>()
        var cancellations = 0
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
            override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance {
                batches += batch
                return BatchAcceptance(
                    batchId = batch.batchId,
                    memberIds = batch.messages.associate { it.clientMessageId.value to "msg_${it.clientMessageId.value}" },
                    generationId = "gen_next_queued",
                )
            }
            override suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult {
                cancellations++
                return super.cancelGeneration(generationId, requestId)
            }
        }
        val controller = batchedController(repository)
        runCurrent()
        controller.openThread("conv_running")
        runCurrent()
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_active_generation",
                occurredAt = 1L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_active_generation",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("仍在生成的回复")),
                    timestamp = 1L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_running"),
                    generationId = "gen_current",
                ),
            ),
        )
        runCurrent()
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)

        controller.editDraft("第一条后续消息")
        controller.sendDraft()
        runCurrent()
        assertEquals("提交新消息不得取消或覆盖当前生成", GenerationState.RUNNING, controller.state.value.generation)
        assertTrue("防抖窗口内不应提前提交", batches.isEmpty())

        controller.editDraft("第二条后续消息")
        controller.sendDraft()
        runCurrent()
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)
        assertTrue("连续消息应继续复用同一个防抖批次", batches.isEmpty())

        advanceTimeBy(1_500L)
        runCurrent()

        val batch = batches.single()
        assertEquals("conv_running", batch.clientConversationId)
        assertEquals(listOf("第一条后续消息", "第二条后续消息"), batch.messages.map { it.text })
        assertEquals(2, batch.messages.map { it.clientMessageId }.toSet().size)
        assertEquals("排队回执不能替换当前运行的 generation", GenerationState.RUNNING, controller.state.value.generation)
        assertEquals(0, cancellations)
        controller.cancel()
    }

    @Test fun attachmentCanBeSentDuringReplyWithoutCancellingItOrJoiningTextBatch() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
            override suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult =
                error("发送附件期间不得自动取消当前生成")
        }
        val controller = controllerWithAttachments(
            repository,
            RecordingAttachmentCoordinator(),
            supportsMessageBatches = true,
        )
        runCurrent()
        controller.openThread("conv_attachment_running")
        runCurrent()
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_attachment_active_generation",
                occurredAt = 1L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_attachment_active_generation",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("正在回答")),
                    timestamp = 1L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_attachment_running"),
                    generationId = "gen_attachment_current",
                ),
            ),
        )
        runCurrent()
        controller.addAttachment(
            LocalAttachmentSelection(
                "报告.pdf",
                "application/pdf",
                com.openandroidintelligence.conversation.ports.AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
            ),
        )
        runCurrent()
        controller.editDraft("请同时查看")
        controller.sendDraft()
        advanceUntilIdle()

        assertEquals(1, repository.sent.size)
        assertEquals("请同时查看", repository.sent.single().text)
        assertEquals(listOf("att_draft_1"), repository.sent.single().attachmentIds)
        assertEquals("附件发送仍走单条硬边界，当前回复继续生成", GenerationState.RUNNING, controller.state.value.generation)
        controller.cancel()
    }

    @Test fun attachmentAwaitingGatewayAcceptanceCannotBeSubmittedAgain() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val requestStarted = CompletableDeferred<Unit>()
        val acceptance = CompletableDeferred<MessageAcceptance>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
                sent += message
                requestStarted.complete(Unit)
                return acceptance.await()
            }
        }
        val coordinator = RecordingAttachmentCoordinator()
        val controller = controllerWithAttachments(repository, coordinator)
        runCurrent()
        controller.openThread("conv_attachment_in_flight")
        runCurrent()
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_attachment_in_flight_active",
                occurredAt = 1L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_attachment_in_flight_active",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("仍在回答")),
                    timestamp = 1L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_attachment_in_flight"),
                    generationId = "gen_attachment_in_flight_old",
                ),
            ),
        )
        runCurrent()
        controller.addAttachment(
            LocalAttachmentSelection(
                "报告.pdf",
                "application/pdf",
                com.openandroidintelligence.conversation.ports.AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
            ),
        )
        runCurrent()
        controller.editDraft("请检查附件")
        controller.sendDraft()
        runCurrent()
        requestStarted.await()

        assertEquals(ComposerState.SUBMITTING, controller.state.value.composer)
        assertEquals(setOf("draft_1"), controller.state.value.inFlightAttachmentIds)
        assertFalse(controller.state.value.canSend)
        controller.sendDraft()
        runCurrent()
        assertEquals("同一附件等待回执时不能产生第二个提交", 1, repository.sent.size)
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)

        acceptance.complete(MessageAcceptance("accepted_attachment", repository.sent.single().clientMessageId.value, "gen_attachment_next"))
        advanceUntilIdle()
        assertTrue(controller.state.value.inFlightAttachmentIds.isEmpty())
        assertTrue(controller.state.value.attachments.isEmpty())
        controller.cancel()
    }

    @Test fun failedBatchFollowUpPreservesTheExistingRun() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("BATCH_SEND_FAILED:offline")
        }
        val controller = batchedController(repository)
        runCurrent()
        controller.openThread("conv_failed_follow_up")
        runCurrent()
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_failed_batch_active",
                occurredAt = 1L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_failed_batch_active",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("仍在回答")),
                    timestamp = 1L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_failed_follow_up"),
                    generationId = "gen_failed_batch_old",
                ),
            ),
        )
        runCurrent()
        controller.editDraft("后续消息")
        controller.sendDraft()
        advanceTimeBy(1_500L)
        runCurrent()

        assertTrue(controller.state.value.notice.orEmpty().startsWith("SEND_FAILED:"))
        assertEquals("后续批次失败不能把仍在工作的旧 generation 置为 IDLE", GenerationState.RUNNING, controller.state.value.generation)
        controller.cancel()
    }

    @Test fun unknownAttachmentFollowUpPreservesTheExistingRunAndRetryDraft() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance =
                throw java.io.IOException("ATTACHMENT_SEND_FAILED:offline")
        }
        val controller = controllerWithAttachments(repository, RecordingAttachmentCoordinator())
        runCurrent()
        controller.openThread("conv_failed_attachment_follow_up")
        runCurrent()
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_failed_attachment_active",
                occurredAt = 1L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_failed_attachment_active",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("仍在回答")),
                    timestamp = 1L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_failed_attachment_follow_up"),
                    generationId = "gen_failed_attachment_old",
                ),
            ),
        )
        runCurrent()
        controller.addAttachment(
            LocalAttachmentSelection(
                "报告.pdf",
                "application/pdf",
                com.openandroidintelligence.conversation.ports.AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
            ),
        )
        runCurrent()
        controller.editDraft("请检查附件")
        controller.sendDraft()
        advanceUntilIdle()

        assertTrue(controller.state.value.notice.orEmpty().startsWith("SEND_OUTCOME_UNKNOWN:"))
        assertEquals("附件发送失败不能结束原 generation", GenerationState.RUNNING, controller.state.value.generation)
        assertEquals("失败的文字仍可重试", "请检查附件", controller.state.value.draft)
        assertTrue(controller.state.value.hasUnknownSubmissionOutcome)
        assertTrue("控制器的同一 client ID 查询重试路径仍可用", controller.state.value.canSend)
        assertTrue(controller.state.value.inFlightAttachmentIds.isEmpty())
        assertEquals(1, controller.state.value.attachments.size)
        controller.cancel()
    }

    @Test fun stopGenerationCancelsInFlightGenerationAndStreamingMessages() = runTest {
        val repository = RecordingRepository()
        val controller = controller(repository)
        runCurrent()
        controller.editDraft("hello assistant")
        controller.sendDraft()
        advanceUntilIdle()
        assertEquals(GenerationState.QUEUED, controller.state.value.generation)

        // Stop generation
        controller.stopGeneration()
        runCurrent()
        assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        assertEquals(UiR.string.conv_composer_generation_cancelled.toString(), controller.state.value.notice)
    }

    @Test fun streamingTimelineEventSetsIsStreamingOnEntry() = runTest {
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(
                listOf(
                    TimelineMessage(
                        id = "msg_stream",
                        sender = "assistant",
                        parts = listOf(MessagePart.Text("partial content")),
                        timestamp = 1000L,
                        state = "STREAMING",
                    ),
                ),
                null,
            )
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_created")
        advanceUntilIdle()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        val streamingEntry = entries.find { it.key == "msg_stream" }
        assertNotNull(streamingEntry)
        assertTrue(streamingEntry!!.isStreaming)
        assertEquals("partial content", streamingEntry.text)

        // Cancel via stopGeneration
        controller.stopGeneration()
        runCurrent()
        val updatedEntries = (controller.state.value.timeline as Loadable.Ready).value
        val cancelledEntry = updatedEntries.find { it.key == "msg_stream" }
        assertNotNull(cancelledEntry)
        assertFalse(cancelledEntry!!.isStreaming)
    }

    @Test fun streamingTimelineUpsertEventsTransitionState() = runTest {
        val eventFlow = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        // 1. First streaming delta arrives
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_1",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_stream_1",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("Thinking and typing...")),
                    timestamp = 1000L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_1"),
                ),
            ),
        )
        advanceUntilIdle()

        var entries = (controller.state.value.timeline as Loadable.Ready).value
        var entry = entries.find { it.key == "msg_stream_1" }
        assertNotNull(entry)
        assertTrue(entry!!.isStreaming)
        assertEquals("Thinking and typing...", entry.text)
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)

        // 2. Next delta updates text
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_2",
                occurredAt = 1010L,
                revision = 2L,
                message = TimelineMessage(
                    id = "msg_stream_1",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("Thinking and typing... done!")),
                    timestamp = 1000L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_1"),
                ),
            ),
        )
        advanceUntilIdle()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        entry = entries.find { it.key == "msg_stream_1" }
        assertNotNull(entry)
        assertTrue(entry!!.isStreaming)
        assertEquals("Thinking and typing... done!", entry.text)
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)

        // 3. Completed event finalizes streaming
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_3",
                occurredAt = 1020L,
                revision = 3L,
                message = TimelineMessage(
                    id = "msg_stream_1",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("Thinking and typing... done!")),
                    timestamp = 1000L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_1"),
                ),
            ),
        )
        advanceUntilIdle()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        entry = entries.find { it.key == "msg_stream_1" }
        assertNotNull(entry)
        assertFalse(entry!!.isStreaming)
        assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
        coroutineContext.cancelChildren()
    }

    @Test fun openThreadResetsGenerationToIdleWhenNotStreaming() = runTest {
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun timeline(conversationId: String, page: PageRequest) = when (conversationId) {
                "thread_streaming" -> TimelinePage(
                    listOf(
                        TimelineMessage(
                            id = "msg_stream",
                            sender = "assistant",
                            parts = listOf(MessagePart.Text("working...")),
                            timestamp = 1000L,
                            state = "STREAMING",
                        ),
                    ),
                    null,
                )
                else -> TimelinePage(
                    listOf(
                        TimelineMessage(
                            id = "msg_done",
                            sender = "assistant",
                            parts = listOf(MessagePart.Text("all done")),
                            timestamp = 2000L,
                            state = "CONFIRMED",
                        ),
                    ),
                    null,
                )
            }
        }
        val controller = controller(repository)
        runCurrent()

        controller.openThread("thread_streaming")
        advanceUntilIdle()
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)

        // Switch to finished thread
        controller.openThread("thread_finished")
        advanceUntilIdle()
        assertEquals(GenerationState.IDLE, controller.state.value.generation)
    }

    @Test fun otherConversationTimelineUpsertDoesNotPolluteActiveTimeline() = runTest {
        val eventFlow = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        var listConversationsCalls = 0
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest): ConversationPage {
                listConversationsCalls++
                return ConversationPage(emptyList(), null)
            }
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        controller.editDraft("hello from conv_1")
        controller.sendDraft()
        advanceUntilIdle()
        assertEquals(GenerationState.QUEUED, controller.state.value.generation)
        val initialListCalls = listConversationsCalls

        // Emit TimelineUpsert belonging to conv_2 (other conversation) with STREAMING
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_other_1",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_other_stream",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("Other conversation delta")),
                    timestamp = 1000L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_2"),
                ),
            ),
        )
        advanceUntilIdle()

        // 1. Current timeline should NOT contain msg_other_stream
        val entries1 = (controller.state.value.timeline as Loadable.Ready).value
        assertNull(entries1.find { it.key == "msg_other_stream" })
        assertFalse(entries1.any { it.text.contains("Other conversation delta") })
        // 2. Generation state must NOT transition to RUNNING!
        assertEquals(GenerationState.QUEUED, controller.state.value.generation)
        // 3. refreshThreads() should have been called
        assertTrue(listConversationsCalls > initialListCalls)

        // Emit TimelineUpsert belonging to conv_2 with CONFIRMED
        val beforeConfirmedCalls = listConversationsCalls
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_other_2",
                occurredAt = 2000L,
                revision = 2L,
                message = TimelineMessage(
                    id = "msg_other_stream",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("Other conversation complete")),
                    timestamp = 2000L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_2"),
                ),
            ),
        )
        advanceUntilIdle()

        // Current timeline still does not contain other conversation message
        val entries2 = (controller.state.value.timeline as Loadable.Ready).value
        assertNull(entries2.find { it.key == "msg_other_stream" })
        // Generation state must NOT transition to COMPLETED!
        assertEquals(GenerationState.QUEUED, controller.state.value.generation)
        assertTrue(listConversationsCalls > beforeConfirmedCalls)
        coroutineContext.cancelChildren()
    }

    @Test fun activeConversationTimelineUpsertUpdatesImmediately() = runTest {
        val eventFlow = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        // Emit delta for active thread conv_1
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_act_1",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_act_stream",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("streaming message")),
                    timestamp = 1000L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_1"),
                ),
            ),
        )
        advanceUntilIdle()

        var entries = (controller.state.value.timeline as Loadable.Ready).value
        var entry = entries.find { it.key == "msg_act_stream" }
        assertNotNull(entry)
        assertTrue(entry!!.isStreaming)
        assertEquals("streaming message", entry.text)
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)

        // Emit completed for active thread conv_1
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_act_2",
                occurredAt = 1050L,
                revision = 2L,
                message = TimelineMessage(
                    id = "msg_act_stream",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("streaming message finalized")),
                    timestamp = 1000L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_1"),
                ),
            ),
        )
        advanceUntilIdle()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        entry = entries.find { it.key == "msg_act_stream" }
        assertNotNull(entry)
        assertFalse(entry!!.isStreaming)
        assertEquals("streaming message finalized", entry.text)
        assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
        coroutineContext.cancelChildren()
    }

    @Test fun observeThreadEventsRetriesOnException() = runTest {
        var attempts = 0
        val eventFlow = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = kotlinx.coroutines.flow.flow {
                attempts++
                if (attempts == 1) {
                    throw java.io.IOException("connection dropped")
                }
                emitAll(eventFlow)
            }
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()

        assertEquals(1, attempts)
        assertTrue(controller.state.value.notice.orEmpty().contains("EVENTS_FAILED"))

        // Advance by 1000ms delay to trigger retryWhen
        advanceTimeBy(1001L)
        runCurrent()
        assertEquals(2, attempts)

        // Verify that after reconnect, events are processed
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_reconnected",
                occurredAt = 2000L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_after_reconnect",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("reconnected ok")),
                    timestamp = 2000L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_1"),
                ),
            ),
        )
        advanceUntilIdle()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertNotNull(entries.find { it.key == "msg_after_reconnect" })
        coroutineContext.cancelChildren()
    }

    @Test fun missingGenerationIdentityDoesNotClaimTheGatewayLacksCancellation() = runTest {
        val repository = object : RecordingRepository() {
            override val generationId = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.editDraft("hello assistant")
        controller.sendDraft()
        advanceUntilIdle()

        val previousGeneration = controller.state.value.generation
        controller.stopGeneration()
        runCurrent()
        assertEquals(previousGeneration, controller.state.value.generation)
        assertNotEquals(GenerationState.UNSUPPORTED, controller.state.value.generation)
        assertNull(controller.state.value.notice)
        coroutineContext.cancelChildren()
    }

    @Test fun outOfOrderTimelineUpsertLowerRevisionDoesNotOverwrite() = runTest {
        val eventFlow = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        // 1. Revision 2 arrives first (e.g. Completed message)
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_2",
                occurredAt = 2000L,
                revision = 2L,
                message = TimelineMessage(
                    id = "msg_1",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("final completed text")),
                    timestamp = 2000L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_1"),
                ),
            ),
        )
        advanceUntilIdle()

        var entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("final completed text", entries.find { it.key == "msg_1" }?.text)

        // 2. Out-of-order Revision 1 arrives later (delayed delta)
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_1",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_1",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("stale delta text")),
                    timestamp = 1000L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_1"),
                ),
            ),
        )
        advanceUntilIdle()

        // Content must NOT regress to stale delta text
        entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("final completed text", entries.find { it.key == "msg_1" }?.text)
        coroutineContext.cancelChildren()
    }

    @Test fun messageAcceptedRequiresExactMatchAndNotBlankCorrelationId() = runTest {
        val eventFlow = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val submitGate = CompletableDeferred<Unit>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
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

        // Emit MessageAccepted with BLANK correlationId -> must NOT remove pending batch
        eventFlow.emit(
            VerifiedConversationEvent.MessageAccepted(
                eventId = "evt_acc_blank",
                occurredAt = 1000L,
                messageId = "msg_srv",
                correlationId = "",
                conversationId = ConversationId("conv_1"),
            )
        )
        advanceUntilIdle()
        assertEquals(pending.size, controller.state.value.pendingBatch.size)

        // Emit MessageAccepted with partial substring -> must NOT remove (due to exact match)
        eventFlow.emit(
            VerifiedConversationEvent.MessageAccepted(
                eventId = "evt_acc_partial",
                occurredAt = 1000L,
                messageId = "msg_srv",
                correlationId = clientMsgId.take(5),
                conversationId = ConversationId("conv_1"),
            )
        )
        advanceUntilIdle()
        assertEquals(pending.size, controller.state.value.pendingBatch.size)

        // Emit MessageAccepted with exact correlationId -> removed!
        eventFlow.emit(
            VerifiedConversationEvent.MessageAccepted(
                eventId = "evt_acc_exact",
                occurredAt = 1000L,
                messageId = "msg_srv",
                correlationId = clientMsgId,
                conversationId = ConversationId("conv_1"),
            )
        )
        advanceUntilIdle()
        assertTrue(controller.state.value.pendingBatch.isEmpty())
        submitGate.complete(Unit)
        coroutineContext.cancelChildren()
    }

    @Test fun unownedEventWithoutConversationIdIsIntercepted() = runTest {
        val eventFlow = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(
                listOf(
                    TimelineMessage(
                        id = "msg_1",
                        sender = "assistant",
                        parts = listOf(MessagePart.Text("original")),
                        timestamp = 1000L,
                        conversationId = ConversationId("conv_1"),
                    )
                ),
                null,
            )
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        var entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(1, entries.size)

        // Emit TimelineTombstoned with null conversationId -> intercepted, must NOT delete msg_1
        eventFlow.emit(
            VerifiedConversationEvent.TimelineTombstoned(
                eventId = "evt_tomb_unowned",
                occurredAt = 2000L,
                messageId = "msg_1",
                revision = 1L,
                conversationId = null,
            )
        )
        advanceUntilIdle()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(1, entries.size)
        assertEquals("msg_1", entries.first().key)

        // Emit TimelineTombstoned with matching conversationId -> deleted
        eventFlow.emit(
            VerifiedConversationEvent.TimelineTombstoned(
                eventId = "evt_tomb_owned",
                occurredAt = 2000L,
                messageId = "msg_1",
                revision = 2L,
                conversationId = ConversationId("conv_1"),
            )
        )
        advanceUntilIdle()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        assertTrue(entries.isEmpty())
        coroutineContext.cancelChildren()
    }

    @Test fun renderTimelineMergesPendingLocalBatchWithMirroredMessages() = runTest {
        val eventFlow = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val submitGate = CompletableDeferred<Unit>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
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

        // User draft is in pendingBatch and timeline
        var entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(1, entries.size)
        assertEquals("my pending draft", entries.first().text)

        // Assistant streaming arrives while user message is still in pendingBatch
        val streamTime = System.currentTimeMillis() + 100L
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_stream",
                occurredAt = streamTime,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_assistant_stream",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("Assistant is replying...")),
                    timestamp = streamTime,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_1"),
                ),
            )
        )
        runCurrent()

        // Both the user message (from pendingBatch) AND assistant streaming message are in timeline!
        entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(2, entries.size)
        assertEquals("my pending draft", entries[0].text)
        assertEquals("Assistant is replying...", entries[1].text)
        submitGate.complete(Unit)
        coroutineContext.cancelChildren()
    }

    @Test fun switchingThreadsCancelsPreviousTimelineJob() = runTest {
        var conv1Loaded = false
        val repository = object : RecordingRepository() {
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
                if (conversationId == "conv_slow") {
                    delay(5000L)
                    conv1Loaded = true
                    return TimelinePage(
                        listOf(TimelineMessage("msg_slow", "assistant", listOf(MessagePart.Text("slow")), 100L)),
                        null,
                    )
                }
                return TimelinePage(
                    listOf(TimelineMessage("msg_fast", "assistant", listOf(MessagePart.Text("fast")), 200L)),
                    null,
                )
            }
        }
        val controller = controller(repository)
        runCurrent()

        // Open slow thread
        controller.openThread("conv_slow")
        runCurrent()

        // Immediately switch to fast thread before slow completes
        controller.openThread("conv_fast")
        advanceUntilIdle()

        assertEquals("conv_fast", controller.state.value.activeThreadId)
        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(1, entries.size)
        assertEquals("msg_fast", entries.first().key)
        assertFalse(conv1Loaded)
        coroutineContext.cancelChildren()
    }

    @Test fun anUnansweredSendIsReportedInsteadOfWaitingForever() = runTest {
        val repository = object : RecordingRepository() {
            var timelineCalls = 0
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
                timelineCalls++
                return TimelinePage(emptyList(), null)
            }
        }
        val controller = controller(
            repository,
            WorkbenchController.ReplyTimeouts(firstReplyMillis = 20_000L, giveUpMillis = 120_000L),
        )
        runCurrent()
        controller.openThread("conv_a")
        runCurrent()
        val beforeSend = repository.timelineCalls

        controller.editDraft("你好")
        controller.sendDraft()
        runCurrent()

        // First deadline: a reply produced while the stream was down is still
        // recoverable, so the timeline is pulled before anything is claimed.
        advanceTimeBy(20_000L)
        runCurrent()
        assertTrue("超时后应当重新拉取时间线补偿", repository.timelineCalls > beforeSend)

        // Final deadline: silence is reported rather than left as a spinner.
        advanceTimeBy(100_000L)
        runCurrent()
        assertTrue(
            "始终无回复必须明确提示，实际: ${controller.state.value.notice}",
            controller.state.value.notice.orEmpty().contains("REPLY_TIMEOUT"),
        )
        controller.cancel()
    }

    @Test fun anArrivingAssistantMessageDisarmsTheWatchdog() = runTest {
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
        }
        val controller = controller(
            repository,
            WorkbenchController.ReplyTimeouts(firstReplyMillis = 20_000L, giveUpMillis = 120_000L),
        )
        runCurrent()
        controller.openThread("conv_a")
        runCurrent()
        controller.editDraft("你好")
        controller.sendDraft()
        runCurrent()

        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_1",
                occurredAt = 0L,
                revision = 0L,
                message = TimelineMessage(
                    id = "msg_assistant",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("正在处理")),
                    timestamp = System.currentTimeMillis() + 1_000L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_a"),
                ),
            ),
        )
        runCurrent()

        advanceTimeBy(120_000L)
        runCurrent()
        assertNull("已经收到回复就不该再报超时", controller.state.value.notice)
        controller.cancel()
    }

    @Test fun olderGenerationEventsDoNotDisarmTheFollowUpWatchdog() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            var timelineCalls = 0
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
                timelineCalls++
                return TimelinePage(emptyList(), null)
            }
            override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = BatchAcceptance(
                batchId = batch.batchId,
                memberIds = batch.messages.associate { it.clientMessageId.value to "msg_${it.clientMessageId.value}" },
                generationId = "gen_follow_up_watchdog",
            )
        }
        val controller = batchedController(
            repository,
            WorkbenchController.ReplyTimeouts(firstReplyMillis = 20_000L, giveUpMillis = 120_000L),
        )
        runCurrent()
        controller.openThread("conv_watchdog_follow_up")
        runCurrent()
        val timelineCallsBeforeSend = repository.timelineCalls
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_watchdog_old_stream_before_follow_up",
                occurredAt = 1L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_watchdog_old_stream",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("旧轮次仍在输出")),
                    timestamp = 1L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_watchdog_follow_up"),
                    generationId = "gen_watchdog_old",
                ),
            ),
        )
        runCurrent()
        controller.editDraft("新的后续消息")
        controller.sendDraft()
        advanceTimeBy(1_500L)
        runCurrent()

        val laterTimestamp = System.currentTimeMillis() + 10_000L
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_watchdog_old_stream_late",
                occurredAt = laterTimestamp,
                revision = 2L,
                message = TimelineMessage(
                    id = "msg_watchdog_old_stream",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("旧轮次的迟到片段")),
                    timestamp = laterTimestamp,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_watchdog_follow_up"),
                    generationId = "gen_watchdog_old",
                ),
            ),
        )
        runCurrent()
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_watchdog_old_confirmed_late",
                occurredAt = laterTimestamp + 1L,
                revision = 3L,
                message = TimelineMessage(
                    id = "msg_watchdog_old_confirmed",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("旧轮次的确认消息")),
                    timestamp = laterTimestamp + 1L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_watchdog_follow_up"),
                    generationId = "gen_watchdog_old",
                ),
            ),
        )
        runCurrent()

        advanceTimeBy(20_000L)
        runCurrent()
        assertTrue("follow-up watchdog 应触发时间线恢复", repository.timelineCalls > timelineCallsBeforeSend)
        advanceTimeBy(100_000L)
        runCurrent()
        assertTrue(
            "旧 generation 的事件不能隐藏未响应 follow-up 的超时",
            controller.state.value.notice.orEmpty().contains("REPLY_TIMEOUT"),
        )
        controller.cancel()
    }

    @Test fun streamingWithTempIdFollowedByConfirmedWithPermanentIdDoesNotDuplicate() = runTest {
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()

        // 1. Streaming arrives with temporary stream ID
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_1",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(
                    id = "stream_temp_123",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("你好！我是智能助手。")),
                    timestamp = 1000L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_1"),
                ),
            ),
        )
        runCurrent()

        var entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("流式阶段应只有1条消息", 1, entries.size)
        assertTrue(entries.first().isStreaming)
        assertEquals("stream_temp_123", entries.first().key)

        // 2. Confirmed arrives with permanent message ID
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_2",
                occurredAt = 1020L,
                revision = 2L,
                message = TimelineMessage(
                    id = "msg_confirmed_456",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("你好！我是智能助手。")),
                    timestamp = 1000L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_1"),
                ),
            ),
        )
        runCurrent()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("确认后必须淘汰流式临时ID，且界面只显示1条回复，严禁双倍渲染", 1, entries.size)
        assertFalse("应当转为已确认状态", entries.first().isStreaming)
        assertEquals("应当保留确认ID", "msg_confirmed_456", entries.first().key)
        assertEquals("你好！我是智能助手。", entries.first().text)
        assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
        controller.cancel()
    }

    @Test fun reloadTimelineAndStreamingEventRaceDoesNotDuplicateAssistantReply() = runTest {
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(
                listOf(
                    TimelineMessage(
                        id = "msg_server_1",
                        sender = "assistant",
                        parts = listOf(MessagePart.Text("执行结果如下：成功")),
                        timestamp = 1000L,
                        state = "CONFIRMED",
                        conversationId = ConversationId("conv_race"),
                    ),
                ),
                null,
            )
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_race")
        runCurrent()

        // Streaming event with a different ID arrives concurrently or just before/after reload
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_stream",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(
                    id = "stream_worker_chunk",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("执行结果如下：")),
                    timestamp = 1000L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_race"),
                ),
            ),
        )
        runCurrent()

        // Trigger reload (as would happen via watchdog or reconnect fallback)
        controller.retryTimeline()
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("接口补偿与流式事件并发时，必须合并去重，只保留1条回复", 1, entries.size)
        assertEquals("msg_server_1", entries.first().key)
        assertEquals("执行结果如下：成功", entries.first().text)
        assertFalse(entries.first().isStreaming)
        controller.cancel()
    }

    @Test fun reloadTimelinePullingConfirmedReplyDisarmsWatchdog() = runTest {
        var replyReady = false
        val repository = object : RecordingRepository() {
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
                return if (replyReady) {
                    TimelinePage(
                        listOf(
                            TimelineMessage(
                                id = "msg_confirmed_watchdog",
                                sender = "assistant",
                                parts = listOf(MessagePart.Text("补偿拉取成功获取回复")),
                                timestamp = System.currentTimeMillis() + 1000L,
                                state = "CONFIRMED",
                                conversationId = ConversationId("conv_wd"),
                            ),
                        ),
                        null,
                    )
                } else {
                    TimelinePage(emptyList(), null)
                }
            }
        }
        val controller = controller(
            repository,
            WorkbenchController.ReplyTimeouts(firstReplyMillis = 20_000L, giveUpMillis = 120_000L),
        )
        runCurrent()
        controller.openThread("conv_wd")
        runCurrent()

        controller.editDraft("请执行任务")
        controller.sendDraft()
        runCurrent()

        // Server finished reply in the background while stream was silent
        replyReady = true

        // First timeout triggers reloadTimeline at 20s
        advanceTimeBy(20_000L)
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(2, entries.size) // 1 user + 1 assistant
        assertEquals("补偿拉取成功获取回复", entries.last().text)

        // Advance past giveUpMillis (120s)
        advanceTimeBy(100_000L)
        runCurrent()

        // Watchdog should have been disarmed by reloadTimeline, no timeout error!
        assertNull("reloadTimeline 既然已拉取到确认回复，看门狗必须解除，不得报超时", controller.state.value.notice)
        controller.cancel()
    }

    @Test fun delayedStreamingChunkDoesNotReintroduceDuplicateAfterConfirmedReply() = runTest {
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_delayed")
        runCurrent()

        // Confirmed message already arrived
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_conf",
                occurredAt = 1010L,
                revision = 10L,
                message = TimelineMessage(
                    id = "msg_final",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("完整处理结果")),
                    timestamp = 1000L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_delayed"),
                ),
            ),
        )
        runCurrent()

        // A delayed in-flight streaming chunk arrives AFTER confirmed message
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_delayed_chunk",
                occurredAt = 1005L,
                revision = 5L,
                message = TimelineMessage(
                    id = "stream_chunk_delayed",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("完整")),
                    timestamp = 1000L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_delayed"),
                ),
            ),
        )
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("迟到的流式分块不得重新插入已经确认的消息前，保持唯一回复", 1, entries.size)
        assertEquals("msg_final", entries.first().key)
        assertEquals("完整处理结果", entries.first().text)
        assertFalse(entries.first().isStreaming)
        controller.cancel()
    }

    @Test fun confirmedEventFollowedByReloadWithDifferentIdDoesNotDuplicateReply() = runTest {
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(
                listOf(
                    TimelineMessage(
                        id = "msg_db_persisted_id",
                        sender = "assistant",
                        parts = listOf(MessagePart.Text("你好！有什么我可以帮你的？")),
                        timestamp = 1000L,
                        state = "CONFIRMED",
                        conversationId = ConversationId("conv_dup_test"),
                    ),
                ),
                null,
            )
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_dup_test")
        runCurrent()

        // Confirmed event arrived via WebSocket/SSE with an ephemeral or transport ID
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_transport_1",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_transport_ephemeral_id",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("你好！有什么我可以帮你的？")),
                    timestamp = 1000L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_dup_test"),
                ),
            ),
        )
        runCurrent()

        // Now reloadTimeline runs (watchdog fallback, reconnect sync, or user refresh)
        controller.retryTimeline()
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("即使服务端事件与历史拉取的 confirmed 消息 ID 不同，内容相同也绝不能在界面双倍渲染", 1, entries.size)
        assertEquals("你好！有什么我可以帮你的？", entries.first().text)
        controller.cancel()
    }

    @Test fun streamingReplyAfterToolExecutionConfirmedMessageIsPreserved() = runTest {
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_tool")
        runCurrent()

        // 1. Tool execution confirmation message arrived first
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_tool",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_tool_step",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("正在查询天气信息...")),
                    timestamp = 1000L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_tool"),
                ),
            ),
        )
        runCurrent()

        // 2. Final reply starts streaming with DIFFERENT content
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_final_stream",
                occurredAt = 1005L,
                revision = 2L,
                message = TimelineMessage(
                    id = "stream_final_reply",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("今天北京晴天，气温20度。")),
                    timestamp = 1005L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_tool"),
                ),
            ),
        )
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("前置确认消息之后的独立流式消息不得被误伤过滤，应同时展示工具执行结果与当前流式内容", 2, entries.size)
        assertEquals("msg_tool_step", entries[0].key)
        assertEquals("正在查询天气信息...", entries[0].text)
        assertEquals("stream_final_reply", entries[1].key)
        assertEquals("今天北京晴天，气温20度。", entries[1].text)
        assertTrue(entries[1].isStreaming)
        controller.cancel()
    }

    @Test fun timelineWithZeroTimestampsPreservesChronologicalOrderAndDoesNotGroupAtTop() = runTest {
        val repository = object : RecordingRepository() {
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(
                listOf(
                    TimelineMessage(id = "msg_u1", sender = "user", parts = listOf(MessagePart.Text("/new")), timestamp = 1000L),
                    TimelineMessage(id = "msg_a1", sender = "assistant", parts = listOf(MessagePart.Text("Session started")), timestamp = 2000L),
                    TimelineMessage(id = "msg_u2", sender = "user", parts = listOf(MessagePart.Text("你好")), timestamp = 0L),
                ),
                null,
            )
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_zero_ts")
        advanceUntilIdle()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(3, entries.size)
        assertEquals("msg_u1", entries[0].key)
        assertEquals("msg_a1", entries[1].key)
        assertEquals("msg_u2", entries[2].key)
    }

    @Test fun timelineWithIdenticalTimestampsPreservesStableArrivalOrder() = runTest {
        val repository = object : RecordingRepository() {
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(
                listOf(
                    TimelineMessage(id = "msg_u1", sender = "user", parts = listOf(MessagePart.Text("msg1")), timestamp = 1789892646000L),
                    TimelineMessage(id = "msg_u2", sender = "user", parts = listOf(MessagePart.Text("msg2")), timestamp = 1789892646000L),
                    TimelineMessage(id = "msg_a1", sender = "assistant", parts = listOf(MessagePart.Text("reply")), timestamp = 1789892646000L),
                ),
                null,
            )
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_identical_ts")
        advanceUntilIdle()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(3, entries.size)
        assertEquals("msg_u1", entries[0].key)
        assertEquals("msg_u2", entries[1].key)
        assertEquals("msg_a1", entries[2].key)
    }

    @Test fun reloadTimelineWithHistoricalConfirmedRepliesDoesNotKillCurrentStreamingReply() = runTest {
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val historicalMessages = listOf(
            TimelineMessage(
                id = "msg_turn1_user",
                sender = "user",
                parts = listOf(MessagePart.Text("第一轮问题")),
                timestamp = 1000L,
                state = "CONFIRMED",
                conversationId = ConversationId("conv_multi_turn"),
            ),
            TimelineMessage(
                id = "msg_turn1_assistant",
                sender = "assistant",
                parts = listOf(MessagePart.Text("第一轮助手的已确认回复")),
                timestamp = 1500L,
                state = "CONFIRMED",
                conversationId = ConversationId("conv_multi_turn"),
            ),
        )
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(historicalMessages, null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_multi_turn")
        runCurrent()

        // Verify Turn 1 is loaded
        val initialEntries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(2, initialEntries.size)

        // User asks Turn 2 question
        val turn2UserTs = 5000L
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_turn2_user",
                occurredAt = turn2UserTs,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_turn2_user",
                    sender = "user",
                    parts = listOf(MessagePart.Text("第二轮新问题")),
                    timestamp = turn2UserTs,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_multi_turn"),
                ),
            ),
        )
        runCurrent()

        // Turn 2 assistant reply starts STREAMING
        val turn2StreamTs = 5100L
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_turn2_stream",
                occurredAt = turn2StreamTs,
                revision = 2L,
                message = TimelineMessage(
                    id = "stream_turn2_reply",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("正在生成第二轮的深度思考内容...")),
                    timestamp = turn2StreamTs,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_multi_turn"),
                ),
            ),
        )
        runCurrent()

        assertEquals("流式消息到达时状态必须为 RUNNING", GenerationState.RUNNING, controller.state.value.generation)
        val preReloadEntries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(4, preReloadEntries.size)
        assertTrue("第二轮流式消息必须存在", preReloadEntries.any { it.key == "stream_turn2_reply" && it.isStreaming })

        // Trigger reloadTimeline (as happens on watchdog fallback, snapshot invalidation, or reconnection)
        controller.retryTimeline()
        runCurrent()

        // Check that Turn 2 streaming message was NOT wiped out by Turn 1 historical confirmed message!
        val postReloadEntries = (controller.state.value.timeline as Loadable.Ready).value
        val streamingEntry = postReloadEntries.find { it.key == "stream_turn2_reply" }
        assertNotNull("历史消息拉取绝不能误杀当前活跃轮次的流式回复", streamingEntry)
        assertTrue(streamingEntry!!.isStreaming)
        assertEquals("正在生成第二轮的深度思考内容...", streamingEntry.text)
        assertEquals("流式消息未被误杀，生成状态应保持 RUNNING 而不是提前变为 COMPLETED", GenerationState.RUNNING, controller.state.value.generation)
        controller.cancel()
    }

    @Test fun streamingReplyStartingWithPreviousConfirmedStepTextIsNotPruned() = runTest {
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_prefix")
        runCurrent()

        // User message
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_u",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(id = "msg_u", sender = "user", parts = listOf(MessagePart.Text("查询数据")), timestamp = 1000L),
            ),
        )
        runCurrent()

        // 1. Confirmed step message: "Step 1: 查询成功"
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_step1",
                occurredAt = 1010L,
                revision = 2L,
                message = TimelineMessage(
                    id = "msg_step1",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("Step 1: 查询成功")),
                    timestamp = 1010L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_prefix"),
                ),
            ),
        )
        runCurrent()

        // 2. Next streaming message starts with the previous text as prefix:
        // "Step 1: 查询成功，正在执行 Step 2..." (stream.text.startsWith(confirmed.text) is true)
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_step2_stream",
                occurredAt = 1020L,
                revision = 3L,
                message = TimelineMessage(
                    id = "stream_step2",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("Step 1: 查询成功，正在执行 Step 2...")),
                    timestamp = 1020L,
                    state = "STREAMING",
                    conversationId = ConversationId("conv_prefix"),
                ),
            ),
        )
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        val streamingEntry = entries.find { it.key == "stream_step2" }
        assertNotNull("后续流式文本以已确认步骤为前缀时，绝不能被危险前缀匹配误删", streamingEntry)
        assertEquals("Step 1: 查询成功，正在执行 Step 2...", streamingEntry!!.text)
        assertTrue(streamingEntry.isStreaming)
        controller.cancel()
    }

    @Test fun identicalAssistantReplyInSubsequentTurnWithin60sIsNotPruned() = runTest {
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_multi_turn")
        runCurrent()

        // Turn 1: User asks
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_u1",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(id = "msg_u1", sender = "user", parts = listOf(MessagePart.Text("你好")), timestamp = 1000L,
                    conversationId = ConversationId("conv_multi_turn")),
            ),
        )
        runCurrent()

        // Turn 1: Assistant replies "好的" (confirmed)
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_a1",
                occurredAt = 1010L,
                revision = 2L,
                message = TimelineMessage(
                    id = "msg_a1",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("好的")),
                    timestamp = 1010L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_multi_turn"),
                ),
            ),
        )
        runCurrent()

        // Turn 2: User asks "在吗"
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_u2",
                occurredAt = 1020L,
                revision = 3L,
                message = TimelineMessage(id = "msg_u2", sender = "user", parts = listOf(MessagePart.Text("在吗")), timestamp = 1020L,
                    conversationId = ConversationId("conv_multi_turn")),
            ),
        )
        runCurrent()

        // Turn 2: Assistant replies "好的" (confirmed, within 60s of previous reply)
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_a2",
                occurredAt = 1030L,
                revision = 4L,
                message = TimelineMessage(
                    id = "msg_a2",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("好的")),
                    timestamp = 1030L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_multi_turn"),
                ),
            ),
        )
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        val a1Entry = entries.find { it.key == "msg_a1" }
        val a2Entry = entries.find { it.key == "msg_a2" }
        assertNotNull("第 1 轮的助手回复 msg_a1 绝不能在第 2 轮收到相同内容时被误杀删除", a1Entry)
        assertNotNull("第 2 轮的助手回复 msg_a2 必须正常显示", a2Entry)
        assertEquals(4, entries.size)
        controller.cancel()
    }

    @Test fun oldConfirmedEventWhileQueuedDoesNotPrematurelyCompleteGeneration() = runTest {
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_queued_guard")
        runCurrent()

        // User edits draft and sends
        controller.editDraft("新问题")
        controller.sendDraft()
        runCurrent()

        assertEquals("发送后状态应为 QUEUED", GenerationState.QUEUED, controller.state.value.generation)

        // Late confirmed event from a historical turn arrives (timestamp 500L, before user's question)
        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_historical",
                occurredAt = 500L,
                revision = 1L,
                message = TimelineMessage(
                    id = "msg_historical",
                    sender = "assistant",
                    parts = listOf(MessagePart.Text("历史旧回复")),
                    timestamp = 500L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_queued_guard"),
                ),
            ),
        )
        runCurrent()

        assertEquals(
            "收到历史轮次的 confirmed 消息绝不能将当前处于 QUEUED 态的新轮次误置为 COMPLETED",
            GenerationState.QUEUED,
            controller.state.value.generation,
        )
        controller.cancel()
    }

    @Test fun switchingThreadsKeepsASingleEventSubscription() = runTest {
        var subscriptions = 0
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope): kotlinx.coroutines.flow.Flow<VerifiedConversationEvent> {
                subscriptions++
                return events
            }
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()
        controller.openThread("conv_2")
        runCurrent()
        controller.openThread("conv_3")
        runCurrent()

        assertEquals(
            "事件流是账号级的：切换会话反复重建订阅会让新旧订阅重叠，同一事件将被处理两次",
            1,
            subscriptions,
        )
        controller.cancel()
    }

    @Test fun aReplayedEventIdIsAppliedOnlyOnce() = runTest {
        var timelineReads = 0
        val events = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
                timelineReads++
                return TimelinePage(emptyList(), null)
            }
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()
        val readsAfterOpen = timelineReads

        val invalidated = VerifiedConversationEvent.SnapshotInvalidated(
            eventId = "evt_snapshot_replayed",
            occurredAt = 1000L,
            snapshotRevision = 1L,
            conversationId = ConversationId("conv_1"),
        )
        // 重连或重新订阅时，Gateway 会重放同一帧：只能生效一次
        events.emit(invalidated)
        runCurrent()
        events.emit(invalidated)
        runCurrent()

        assertEquals("重放同一条事件只允许生效一次", 1, timelineReads - readsAfterOpen)
        controller.cancel()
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

    /**
     * Releasing an attachment draft advances the draft revision, so a failure
     * hand-back keyed on that revision never fired for a message with
     * attachments: the text was lost and the attachment was already gone.
     */
    @Test fun aFailedSendWithAnAttachmentKeepsTheDraftAndItsAttachment() = runTest {
        val repository = object : RecordingRepository() {
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
                throw java.io.IOException("offline")
            }
        }
        val controller = controllerWithAttachments(repository, RecordingAttachmentCoordinator())
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()

        controller.addAttachment(
            LocalAttachmentSelection(
                "报告.pdf",
                "application/pdf",
                com.openandroidintelligence.conversation.ports.AttachmentContentSource { ByteArrayInputStream(ByteArray(8)) },
            ),
        )
        runCurrent()
        controller.editDraft("请查看附件")
        controller.sendDraft()
        advanceUntilIdle()

        assertEquals(
            "带附件发送失败后文本必须回到输入框",
            "请查看附件",
            controller.state.value.draft,
        )
        assertEquals("失败的附件必须留在编辑器里，否则用户无从重试", 1, controller.state.value.attachments.size)
        assertTrue("失败的发送不得残留待发条目", controller.state.value.pendingBatch.isEmpty())
        controller.cancel()
    }

    @Test fun `终态快照在发送原子持久化完成前到达时不得在pendingBatch残留已确认用户消息占位`() = runTest {
        val eventFlow = kotlinx.coroutines.flow.MutableSharedFlow<VerifiedConversationEvent>()
        var pausePersistence = false
        val pausedWrites = ArrayDeque<Runnable>()
        val gatedPersistenceDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (pausePersistence) pausedWrites.addLast(block) else block.run()
            }
        }
        val snapshot = kotlinx.coroutines.flow.MutableStateFlow(GenerationSnapshot(null, GenerationState.IDLE, "conv_1"))
        val repository = object : RecordingRepository() {
            override val generationSnapshot: kotlinx.coroutines.flow.StateFlow<GenerationSnapshot> = snapshot
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
                sent += message
                return MessageAcceptance("user-a", message.clientMessageId.value, "turn-a", authoritative = false)
            }
        }
        val atomsByThread = linkedMapOf<String, List<LocalSendAtom>>()
        var checkpoint: WorkbenchCheckpoint? = null
        val persistence = object : WorkbenchPersistence {
            override fun load() = checkpoint
            override fun save(checkpointValue: WorkbenchCheckpoint) { checkpoint = checkpointValue }
            override fun loadSendAtoms(conversationId: String) = atomsByThread[conversationId].orEmpty()
            override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) {
                atomsByThread[conversationId] = atoms.toList()
            }
        }
        val controller = WorkbenchController(
            workbenchTestScope(),
            repository,
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            { ConversationScope("profile", "gateway", "account", "install") },
            persistence = persistence,
            persistenceDispatcher = gatedPersistenceDispatcher,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()

        controller.editDraft("并发确认消息")
        controller.sendDraft()
        runCurrent()

        val clientId = controller.state.value.pendingBatch.single().key.removePrefix("local_")
        // 模拟原生用户回声先到但尚未携带 clientMessageId。
        eventFlow.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_user_raw",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(
                    id = "user-a",
                    sender = "user",
                    parts = listOf(MessagePart.Text("并发确认消息")),
                    timestamp = 1000L,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_1"),
                    generationId = "turn-a",
                ),
            ),
        )
        runCurrent()

        // 暂停 acceptSendAtom 初次持久化调度：即使终态快照提前到达，也不得在事件落盘完成前放出半结算状态。
        pausePersistence = true
        val acceptedJob = launch {
            eventFlow.emit(
                VerifiedConversationEvent.MessageAccepted(
                    eventId = "user-accepted:$clientId",
                    occurredAt = 1001L,
                    messageId = "user-a",
                    correlationId = clientId,
                    conversationId = ConversationId("conv_1"),
                ),
            )
        }
        runCurrent()
        assertTrue("应已停在 acceptSendAtom 持久化调度挂起点", pausedWrites.isNotEmpty())

        // 持久化写盘尚未完成时，generationJob 收到终态 COMPLETED，应等待在途事件应用完毕再结算。
        snapshot.value = GenerationSnapshot("turn-a", GenerationState.COMPLETED, "conv_1")
        runCurrent()
        assertNotEquals(GenerationState.COMPLETED, controller.state.value.generation)

        pausePersistence = false
        while (pausedWrites.isNotEmpty()) {
            while (pausedWrites.isNotEmpty()) pausedWrites.removeFirst().run()
            runCurrent()
        }
        acceptedJob.join()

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
        controller.cancel()
        coroutineContext.cancelChildren()
    }

    private fun TestScope.controllerWithAttachments(
        repository: RecordingRepository,
        coordinator: AttachmentDraftCoordinator,
        supportsMessageBatches: Boolean = false,
    ) = WorkbenchController(
        workbenchTestScope(), repository,
        object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        { ConversationScope("profile", "gateway", "account", "install") },
        attachmentCoordinator = coordinator,
        supportsMessageBatches = supportsMessageBatches,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    /** Verifies immediately, so a send can be driven without a real upload. */
    private open class RecordingAttachmentCoordinator : AttachmentDraftCoordinator {
        private var created = 0

        override suspend fun prepare(selection: LocalAttachmentSelection): AttachmentDraft {
            created++
            val bytes = selection.contentSource.openStream().use { it.readBytes() }
            return AttachmentDraft(
                id = AttachmentDraftId("draft_$created"),
                filename = selection.filename,
                mediaType = selection.mediaType,
                sizeBytes = bytes.size.toLong(),
                sha256 = "sha256:" + "0".repeat(64),
                state = AttachmentState.VERIFIED,
            )
        }

        override suspend fun armSubmission(draftId: String, revision: Long) = PendingSubmissionIntent(
            intentId = SubmitIntentId("intent_$draftId"),
            clientMessageId = ClientMessageId("client_$draftId"),
            draftRevision = revision,
            text = "",
        )

        override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)

        override fun observe(draftId: String): kotlinx.coroutines.flow.Flow<AttachmentDraftState> =
            kotlinx.coroutines.flow.flowOf(
                AttachmentDraftState(draftId = AttachmentDraftId(draftId), state = AttachmentState.VERIFIED, progress = 1f),
            )

        override fun retry(draftId: String) = Unit
        override suspend fun discard(draftId: String) = Unit
        override suspend fun releaseAfterSubmit(draftId: String) = Unit

        override fun remoteAttachmentId(draftId: String): String? = "att_$draftId"
    }

    private fun TestScope.batchedController(
        repository: RecordingRepository,
        replyTimeouts: WorkbenchController.ReplyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    ) = WorkbenchController(
        workbenchTestScope(), repository,
        object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        { ConversationScope("profile", "gateway", "account", "install") },
        supportsMessageBatches = true,
        // 客户端默认不合并；这些用例验证窗口内的聚合，因此显式给一个短窗口。
        debouncePolicy = DebouncePolicy(delay = 1_500.milliseconds),
        replyTimeouts = replyTimeouts,
    )

    private fun TestScope.controller(
        repository: RecordingRepository,
        replyTimeouts: WorkbenchController.ReplyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    ) = WorkbenchController(
        workbenchTestScope(), repository,
        object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        { ConversationScope("profile", "gateway", "account", "install") },
        // A virtual clock would run the reply watchdog's real minutes instantly,
        // so the watchdog is off here and covered by its own tests instead.
        replyTimeouts = replyTimeouts,
    ).apply { conversationNoticeText = Int::toString }

    private open class RecordingRepository : ConversationRepository, GenerationTracker {
        var creates = 0
        var failCreate = false
        val sent = mutableListOf<OutgoingMessage>()
        override val generationId = kotlinx.coroutines.flow.MutableStateFlow<String?>("gen_test_id")
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation {
            creates++
            if (failCreate) error("CREATE_FAILED:offline")
            return Conversation(ConversationId("conv_created"), "", 0)
        }
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance {
            sent += batch.messages
            return BatchAcceptance(batch.batchId, batch.messages.associate { it.clientMessageId.value to "msg_server" })
        }
        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
            sent += message
            return MessageAcceptance("msg_server", message.clientMessageId.value)
        }
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.CANCELLED, "已停止生成")
    }
}
