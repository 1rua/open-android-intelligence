package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentWorkbenchSendRegressionTest : WorkbenchSendFixture() {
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

    @Test fun attachmentCanBeSentDuringReplyWithoutCancellingItOrJoiningTextBatch() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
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
        events.emit(upsert(
            "evt_attachment_active_generation", 1L, 1L, "msg_attachment_active_generation", "conv_attachment_running",
            "正在回答", "STREAMING", generation = "gen_attachment_current",
        ))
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
        events.emit(upsert(
            "evt_attachment_in_flight_active", 1L, 1L, "msg_attachment_in_flight_active", "conv_attachment_in_flight",
            "仍在回答", "STREAMING", generation = "gen_attachment_in_flight_old",
        ))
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
        events.emit(upsert(
            "evt_failed_attachment_active", 1L, 1L, "msg_failed_attachment_active", "conv_failed_attachment_follow_up",
            "仍在回答", "STREAMING", generation = "gen_failed_attachment_old",
        ))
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
        assertEquals("断线时原稿只由发送记录恢复", "", controller.state.value.draft)
        assertTrue(controller.state.value.hasUnknownSubmissionOutcome)
        assertTrue("控制器的同一 client ID 查询重试路径仍可用", controller.state.value.canSend)
        assertTrue(controller.state.value.inFlightAttachmentIds.isEmpty())
        assertEquals(1, controller.state.value.attachments.size)
        controller.cancel()
    }

    /** 回执丢失时保留原附件和提交身份，不能直接发出新的用户正文。 */
    @Test fun aLostReceiptKeepsTheAttachmentAndOriginalRequest() = runTest {
        val attempts = mutableListOf<OutgoingMessage>()
        val queries = mutableListOf<ClientMessageId>()
        val repository = object : RecordingRepository(), MessageOutcomeQuery {
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
                attempts += message
                throw java.io.IOException("offline")
            }
            override suspend fun queryMessage(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? {
                queries += clientMessageId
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

        assertEquals("", controller.state.value.draft)
        assertTrue(controller.state.value.hasRecoverableSubmissions)
        assertTrue((controller.state.value.timeline as Loadable.Ready).value.none { it.isUser })
        assertEquals("失败的附件必须留在编辑器里，否则用户无从重试", 1, controller.state.value.attachments.size)
        assertTrue("失败的发送不得残留待发条目", controller.state.value.pendingBatch.isEmpty())
        // 未编辑就再次点击，只能查询原请求，不能单独把附件再发一遍。
        val original = attempts.single()
        val retry = controller.enqueueDraft()
        advanceUntilIdle()
        assertEquals(original.clientMessageId.value, retry)
        assertEquals(listOf(original.clientMessageId), queries)
        assertEquals(listOf(original), attempts)
        controller.cancel()
    }
}
