package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchSendPersistenceTest : WorkbenchSendPersistenceFixture() {
    @Test fun `同轮远端诊断和本地投递失败合并后保留具体错误和原请求编号`() = runTest {
        val store = MemoryPersistence()
        val host = EmptyHostHistory()
        val atom = LocalSendAtom(ConversationId("conv_a"), ClientMessageId("original"),
            listOf(MessagePart.Text("未确认的原文")), 1, generationId = "turn",
            submissionState = LocalSubmissionState.OUTCOME_UNKNOWN, submissionErrorCode = "RESPONSE_LOST")
        store.saveSendAtoms("conv_a", listOf(atom))
        val controller = controller(host, store)
        try {
            runCurrent()
            controller.openThread("conv_a")
            runCurrent()
            val reason = ConversationFailure(ConversationFailureOrigin.REMOTE, message = "助手连接中断")
            val report = TimelineMessage("report", "assistant", emptyList(), 2, state = "FAILED",
                conversationId = atom.conversationId, generationId = "turn",
                bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, failure = reason)
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("report", 1, 1, report, StreamPresentationOrigin.LIVE))
            runCurrent()
            val rows = (controller.state.value.displayedTimeline as Loadable.Ready).value
            val diagnostic = rows.single { it.failureDiagnostic }
            assertEquals(reason, diagnostic.failure)
            assertEquals(atom.clientMessageId, diagnostic.clientMessageId)
            assertEquals("RESPONSE_LOST", diagnostic.submissionFailureCode)
            assertTrue(rows.none { it.isUser })
        } finally { controller.close() }
    }

    @Test fun sendClickImmediatelyMovesTheFrozenDraftIntoTheTimeline() = runTest {
        val repository = EmptyHostHistory()
        val controller = controller(repository)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("立即显示的本地消息")
        controller.sendDraft()
        assertEquals("点击返回前清空已冻结草稿", "", controller.state.value.draft)
        assertEquals("不等待 IO 调度或服务端", listOf("立即显示的本地消息"), userTexts(controller))
        assertTrue("网络尚未被调度", repository.messages.isEmpty())
        controller.close()
    }

    @Test fun acceptedMessageSurvivesSwitchingAwayBeforeHostHistoryIsAvailable() = runTest {
        val repository = EmptyHostHistory()
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_a")
        runCurrent()
        controller.editDraft("尚未收到回复的用户消息")
        controller.sendDraft()
        runCurrent()
        assertEquals(listOf("尚未收到回复的用户消息"), userTexts(controller))

        controller.openThread("conv_b")
        runCurrent()
        assertTrue(userTexts(controller).isEmpty())
        controller.openThread("conv_a")
        runCurrent()

        assertEquals("空的宿主历史不能删除已提交消息", listOf("尚未收到回复的用户消息"), userTexts(controller))
        controller.close()
    }

    @Test fun delayedBatchAcceptanceBelongsToTheOriginalConversation() = runTest {
        val repository = EmptyHostHistory()
        val controller = controller(repository, batched = true)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("只属于 A 的消息"); controller.sendDraft(); runCurrent()
        val originalTime = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }.timestamp
        controller.openThread("conv_b"); runCurrent()
        advanceTimeBy(1_501); runCurrent()
        assertEquals(1, repository.batches.size)
        assertTrue("A 的回执不能写到 B", userTexts(controller).isEmpty())
        controller.openThread("conv_a"); runCurrent()
        assertEquals(listOf("只属于 A 的消息"), userTexts(controller))
        assertEquals(originalTime, (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }.timestamp)
        controller.close()
    }

    @Test fun completionBeforeHttpAcceptanceIsNotDowngradedByTheLateReceipt() = runTest {
        val repository = EmptyHostHistory().apply { batchGate = CompletableDeferred() }
        val controller = controller(repository, batched = true)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("立即完成的请求"); controller.sendDraft(); runCurrent()
        advanceTimeBy(1_501); runCurrent()
        val member = repository.batches.single().messages.single()
        repository.events.emit(VerifiedConversationEvent.MessageStatus(
            "evt_completed", 3, ConversationId("conv_a"), "server_${member.clientMessageId.value}",
            member.clientMessageId, AgentMessageStatus.COMPLETED, 3, null,
        ))
        runCurrent()
        repository.batchGate!!.complete(Unit); runCurrent()
        val row = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
        assertEquals(AgentMessageStatus.COMPLETED, row.messageStatus)
        assertEquals("完成回执不能重新进入等待回复", GenerationState.COMPLETED, controller.state.value.generation)
        controller.close()
    }

    @Test fun cancellationBeforeAcceptanceStaysTerminalAndANewSendCanStart() = runTest {
        val repository = EmptyHostHistory().apply { batchGate = CompletableDeferred() }
        val controller = controller(repository, batched = true)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("已经取消的回合"); controller.sendDraft(); runCurrent()
        advanceTimeBy(1_501); runCurrent()
        val sent = repository.batches.single().messages.single()
        repository.events.emit(VerifiedConversationEvent.MessageStatus(
            "evt_delivered", 2, ConversationId("conv_a"), "server_${sent.clientMessageId.value}",
            sent.clientMessageId, AgentMessageStatus.DELIVERED, 1, null, "gen_old",
        ))
        runCurrent()
        repository.events.emit(VerifiedConversationEvent.GenerationCancelled(
            "evt_cancelled", 3, "gen_old", ConversationId("conv_a"),
        ))
        runCurrent()
        repository.batchGate!!.complete(Unit); runCurrent()
        assertEquals("迟到回执不能撤销取消", GenerationState.CANCELLED, controller.state.value.generation)
        repository.batchGate = null
        controller.editDraft("下一回合"); controller.sendDraft(); runCurrent()
        advanceTimeBy(1_501); runCurrent()
        assertEquals("新提交可以正常排队", GenerationState.QUEUED, controller.state.value.generation)
        controller.close()
    }

    @Test fun acceptanceStorageFailureKeepsTheFrozenBatchForQueryRecovery() = runTest {
        val persistence = MemoryPersistence().apply { failNextAcceptanceWrite = true }
        val repository = EmptyHostHistory()
        val controller = controller(repository, persistence, true)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("已受理但本地写盘失败"); controller.sendDraft(); runCurrent()
        advanceTimeBy(1_501); runCurrent()
        controller.retryPendingSubmissions(); runCurrent()

        assertEquals("写盘失败后仍能按原身份查询", 1, repository.queries)
        assertEquals("已受理请求不再次执行", 1, repository.batches.size)
        assertEquals(LocalSubmissionState.ACCEPTED, persistence.loadSendAtoms("conv_a").single().submissionState)
        assertEquals(listOf("已受理但本地写盘失败"), userTexts(controller))
        controller.close()
    }

    @Test fun cancelledTransportReleasesTheBatchGuardForConfirmedRecovery() = runTest {
        val repository = EmptyHostHistory().apply { cancelBatchRequest = true }
        val controller = controller(repository, batched = true)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("请求中断后确认恢复"); controller.sendDraft(); runCurrent()
        advanceTimeBy(1_501); runCurrent()
        repository.cancelBatchRequest = false
        controller.retryPendingSubmissions(); runCurrent()

        assertEquals(1, repository.queries)
        assertEquals("取消后仍可恢复同一个批次", 2, repository.batches.size)
        assertEquals(repository.batches.first().batchId, repository.batches.last().batchId)
        assertEquals(listOf("请求中断后确认恢复"), userTexts(controller))
        controller.close()
    }

    @Test fun preparedBatchSurvivesRestartWithoutAutomaticallySending() = runTest {
        val persistence = MemoryPersistence()
        val firstRepository = EmptyHostHistory()
        val first = controller(firstRepository, persistence, true)
        runCurrent(); first.openThread("conv_a"); runCurrent()
        first.editDraft("重启后需要确认"); first.sendDraft(); runCurrent()
        first.close()
        val secondRepository = EmptyHostHistory()
        val second = controller(secondRepository, persistence, true)
        runCurrent()
        assertTrue("重启后待查发送记录不能冒充已提交正文", userTexts(second).isEmpty())
        assertTrue(secondRepository.batches.isEmpty())
        assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, persistence.loadSendAtoms("conv_a").single().submissionState)
        second.retryPendingSubmissions(); runCurrent()
        assertEquals(1, secondRepository.queries)
        assertEquals(1, secondRepository.batches.size)
        assertEquals(persistence.loadSendAtoms("conv_a").single().clientMessageId, secondRepository.batches.single().messages.single().clientMessageId)
        second.close()
    }

    @Test fun recoveryQueriesAcceptedBatchInsteadOfExecutingItAgain() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseBatchReceipt = true }
        val first = controller(repository, persistence, true)
        runCurrent(); first.openThread("conv_a"); runCurrent()
        first.editDraft("只运行一次"); first.sendDraft(); runCurrent()
        advanceTimeBy(1_501); runCurrent()
        assertEquals(1, repository.batches.size)
        first.close()
        repository.loseBatchReceipt = false
        val second = controller(repository, persistence, true)
        runCurrent()
        second.retryPendingSubmissions(); runCurrent()
        assertEquals(1, repository.queries)
        assertEquals("已经受理的批次不得再次执行", 1, repository.batches.size)
        assertEquals(listOf("只运行一次"), userTexts(second))
        second.close()
    }

    @Test fun `原生已执行但回执丢失重连和进程恢复不会再次发送原消息`() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true; queryFailure = true }
        val first = controller(repository, persistence)
        runCurrent(); first.openThread("conv_a"); runCurrent()
        first.editDraft("只执行一次"); first.sendDraft(); runCurrent()
        val original = persistence.loadSendAtoms("conv_a").single()
        assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, original.submissionState)
        first.retryPendingSubmissions(); runCurrent()
        assertEquals(1, repository.messages.size)
        first.close(); runCurrent()
        val restored = controller(repository, persistence)
        runCurrent(); restored.openThread("conv_a"); runCurrent()
        restored.retryPendingSubmissions(); runCurrent()
        assertEquals(1, repository.messages.size)
        assertEquals(original.clientMessageId, persistence.loadSendAtoms("conv_a").single().clientMessageId)
        assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, persistence.loadSendAtoms("conv_a").single().submissionState)
        restored.close()
    }

    @Test fun `原生异步返回连接关闭后撤下占位并保留原请求与错误`() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { initiationOnly = true }
        val controller = controller(repository, persistence)
        try {
            runCurrent(); controller.openThread("conv_a"); runCurrent()
            controller.editDraft("只提交一次"); controller.sendDraft(); runCurrent()
            val original = repository.messages.single()
            val failure = ConversationFailure(ConversationFailureOrigin.LOCAL_TRANSPORT, code = "TRANSPORT_CLOSED")
            repository.events.emit(VerifiedConversationEvent.PendingDeliveryUpdated("closed", 2,
                PendingDelivery(original.clientMessageId, ConversationId("conv_a"), original.text, 0,
                    PendingDeliveryState.OUTCOME_UNKNOWN, "REMOTE_SUBMISSION_OUTCOME_UNKNOWN", failure = failure)))
            runCurrent()

            assertTrue("已结束的发送不再保留普通用户气泡", userTexts(controller).isEmpty())
            val diagnostic = (controller.state.value.timeline as Loadable.Ready).value.single { it.failureDiagnostic }
            assertEquals(failure, diagnostic.failure)
            assertEquals(original.clientMessageId, persistence.loadSendAtoms("conv_a").single().clientMessageId)
            assertEquals("", controller.state.value.draft)
        } finally { controller.close() }
    }

    @Test fun `明确未发送的原请求可在原生查询不可用时真实重试`() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { initiationOnly = true; queryFailure = true }
        val controller = controller(repository, persistence)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("已确定未发送"); controller.sendDraft(); runCurrent()
        val original = repository.messages.single()
        repository.events.emit(VerifiedConversationEvent.PendingDeliveryUpdated("not-sent", 2,
            PendingDelivery(original.clientMessageId, ConversationId("conv_a"), original.text, 0,
                PendingDeliveryState.FAILED, "REMOTE_SUBMISSION_NOT_SENT")))
        runCurrent()
        controller.retryPendingSubmissions(); runCurrent()
        assertEquals(2, repository.messages.size)
        assertEquals(original.clientMessageId, repository.messages.last().clientMessageId)
        assertEquals(0, repository.queries)
        controller.close()
    }

    @Test fun `明确未发送或被拒绝后原样点击发送沿用原消息且不查询`() = runTest {
        for (code in listOf("REMOTE_SUBMISSION_NOT_SENT", "REMOTE_SUBMISSION_REJECTED")) {
            val persistence = MemoryPersistence()
            val repository = EmptyHostHistory().apply {
                initiationOnly = true
                commitOrdinaryMessage = false
                queryFailure = true
            }
            val controller = controller(repository, persistence)
            try {
                runCurrent(); controller.openThread("conv_a"); runCurrent()
                controller.editDraft("原样再次发送"); controller.sendDraft(); runCurrent()
                val original = repository.messages.single()
                val diagnostic = ConversationFailure(ConversationFailureOrigin.REMOTE, message = "宿主未受理请求")
                repository.events.emit(VerifiedConversationEvent.PendingDeliveryUpdated("failed", 2,
                    PendingDelivery(original.clientMessageId, ConversationId("conv_a"), original.text, 0,
                        PendingDeliveryState.FAILED, code, generationId = "original-turn", failure = diagnostic)))
                runCurrent()
                val failed = persistence.loadSendAtoms("conv_a").single()
                assertEquals(LocalSubmissionState.FAILED, failed.submissionState)
                assertEquals(code, failed.submissionErrorCode)
                assertEquals(diagnostic, failed.failure)

                repository.initiationOnly = false
                repository.commitOrdinaryMessage = true
                repository.beforeMessage = {
                    val dispatched = persistence.loadSendAtoms("conv_a").single()
                    assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, dispatched.submissionState)
                    assertNull("真实重试前消耗旧的未送达凭据", dispatched.submissionErrorCode)
                }
                controller.editDraft(original.text); controller.sendDraft(); runCurrent()

                assertEquals("确定未送达时无需远端查询", 0, repository.queries)
                assertEquals(listOf(original, original), repository.messages)
                assertEquals(LocalSubmissionState.ACCEPTED, persistence.loadSendAtoms("conv_a").single().submissionState)
                assertEquals(listOf(original.text), userTexts(controller))
            } finally {
                controller.close()
            }
        }
    }

    @Test fun `原消息安全重试许可在实际执行前落盘消费且崩溃后不再使用旧许可`() = runTest {
        for (delivery in listOf(MessageDeliveryMode.NORMAL, MessageDeliveryMode.STEER)) {
            val persistence = MemoryPersistence()
            val original = LocalSendAtom(ConversationId("conv_a"), ClientMessageId("safe_${delivery.name}"),
                listOf(MessagePart.Text("只执行本次重试")), 1, submissionState = LocalSubmissionState.FAILED,
                submissionErrorCode = "REMOTE_SUBMISSION_NOT_SENT", delivery = delivery)
            persistence.saveSendAtoms("conv_a", listOf(original))
            val repository = EmptyHostHistory().apply {
                queryFailure = true
                beforeMessage = {
                    val durable = persistence.loadSendAtoms("conv_a").single()
                    assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, durable.submissionState)
                    assertNull(durable.submissionErrorCode)
                    throw kotlinx.coroutines.CancellationException("执行后进程中断")
                }
            }
            val first = controller(repository, persistence)
            runCurrent(); first.openThread("conv_a"); runCurrent()
            first.retryPendingSubmissions(); runCurrent()
            assertEquals(1, repository.messages.size)
            first.close(); runCurrent()
            val reopened = controller(repository, persistence)
            runCurrent(); reopened.openThread("conv_a"); runCurrent()
            reopened.retryPendingSubmissions(); runCurrent()
            assertEquals("旧许可不能产生第二次执行", 1, repository.messages.size)
            assertTrue(repository.queries > 0)
            reopened.close()
        }
    }

    @Test fun `发送边界写盘失败不能执行普通消息重试`() = runTest {
        val persistence = MemoryPersistence()
        persistence.saveSendAtoms("conv_a", listOf(LocalSendAtom(ConversationId("conv_a"), ClientMessageId("safe"),
            listOf(MessagePart.Text("写盘失败不发")), 1, submissionState = LocalSubmissionState.FAILED,
            submissionErrorCode = "REMOTE_SUBMISSION_NOT_SENT")))
        val repository = EmptyHostHistory().apply { queryFailure = true }
        val controller = controller(repository, persistence)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        persistence.failNextDispatchWrite = true
        controller.retryPendingSubmissions(); runCurrent()
        assertTrue(repository.messages.isEmpty())
        controller.close()
    }

    @Test fun `批次安全重试许可先整体消费崩溃重建后只查询且写盘失败不发送`() = runTest {
        for (failWrite in listOf(false, true)) {
            val persistence = MemoryPersistence()
            val repository = EmptyHostHistory().apply { loseBatchReceipt = true; queryFailure = true }
            val first = controller(repository, persistence, batched = true)
            runCurrent(); first.openThread("conv_a"); runCurrent()
            first.editDraft("批次原请求"); first.sendDraft(); runCurrent()
            advanceTimeBy(1_501); runCurrent()
            val original = persistence.loadSendAtoms("conv_a").single()
            repository.events.emit(VerifiedConversationEvent.PendingDeliveryUpdated("not-sent", 2,
                PendingDelivery(original.clientMessageId, ConversationId("conv_a"), "批次原请求", 0,
                    PendingDeliveryState.FAILED, "REMOTE_SUBMISSION_NOT_SENT")))
            runCurrent()
            persistence.failNextDispatchWrite = failWrite
            repository.beforeBatch = {
                val durable = persistence.loadSendAtoms("conv_a").single()
                assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, durable.submissionState)
                assertNull(durable.submissionErrorCode)
                throw kotlinx.coroutines.CancellationException("批次执行后进程中断")
            }
            first.retryPendingSubmissions(); runCurrent()
            assertEquals(if (failWrite) 1 else 2, repository.batches.size)
            first.close(); runCurrent()
            val reopened = controller(repository, persistence, batched = true)
            runCurrent(); reopened.openThread("conv_a"); runCurrent()
            reopened.retryPendingSubmissions(); runCurrent()
            assertEquals("重建只能查询已消费许可的批次", if (failWrite) 1 else 2, repository.batches.size)
            reopened.close()
        }
    }
}
