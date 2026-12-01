package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchSendPersistenceTest {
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
        assertEquals(listOf("重启后需要确认"), userTexts(second))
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

    @Test fun anUnknownOrdinarySendIsQueriedBeforeRetryAfterRestart() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val first = controller(repository, persistence)
        runCurrent(); first.openThread("conv_a"); runCurrent()
        first.editDraft("普通消息的回执丢失"); first.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId
        first.close()

        repository.loseMessageReceipt = false
        val second = controller(repository, persistence)
        runCurrent()
        assertTrue(second.state.value.hasRecoverableSubmissions)
        second.retryPendingSubmissions(); runCurrent()

        assertEquals("重启后先按原身份查询", 1, repository.queries)
        assertEquals("已受理的普通消息不能再次执行", 1, repository.messages.size)
        assertEquals(originalId, persistence.loadSendAtoms("conv_a").single().clientMessageId)
        assertEquals(LocalSubmissionState.ACCEPTED, persistence.loadSendAtoms("conv_a").single().submissionState)
        assertEquals(listOf("普通消息的回执丢失"), userTexts(second))
        second.close()
    }

    /**
     * 失败后输入框自动回填的原始草稿仍是同一条消息：用户直接再点发送时，必须先按原身份查询，
     * 不能因为「结果未知」就换一个新身份再发一次，否则远端其实已受理时会被执行两遍。
     */
    @Test fun resendingTheAutomaticallyRestoredDraftQueriesTheOriginalIdentity() = runTest {
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val controller = controller(repository)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("未知结果的原消息"); controller.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId
        assertEquals("失败后正文回到输入框", "未知结果的原消息", controller.state.value.draft)

        repository.loseMessageReceipt = false
        controller.sendDraft(); runCurrent()

        assertEquals("必须按原身份查询，而不是直接发第二条", 1, repository.queries)
        assertEquals("同一草稿不能产生第二个客户端身份", listOf(originalId), repository.messages.map { it.clientMessageId })
        controller.close()
    }

    @Test fun editingTheRestoredDraftBeforeResendingCreatesANewIdentity() = runTest {
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val controller = controller(repository)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("会被用户改写的内容"); controller.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId

        repository.loseMessageReceipt = false
        controller.editDraft("用户改写后的内容"); controller.sendDraft(); runCurrent()

        assertEquals("改写后是新的用户操作", 2, repository.messages.size)
        assertNotEquals(originalId, repository.messages.last().clientMessageId)
        assertEquals(0, repository.queries)
        controller.close()
    }

    @Test fun unknownOrdinarySubmissionDoesNotReuseItsIdentityForNewSends() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val controller = controller(repository, persistence)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        val originalText = "回执丢失的原消息"
        controller.editDraft(originalText); controller.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId
        assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN,
            persistence.loadSendAtoms("conv_a").single { it.clientMessageId == originalId }.submissionState)

        repository.loseMessageReceipt = false
        controller.editDraft("后续不同正文"); controller.sendDraft(); runCurrent()
        controller.editDraft(originalText); controller.sendDraft(); runCurrent()

        val sent = repository.messages
        assertEquals(listOf(originalText, "后续不同正文", originalText), sent.map { it.text })
        assertEquals("主动的新发送必须各自取得独立身份", 3, sent.map { it.clientMessageId }.toSet().size)
        assertNotEquals("相同正文的新点击不能复用旧未知身份", originalId, sent.last().clientMessageId)
        assertEquals("主动新发送不应自动查询或重发旧消息", 0, repository.queries)
        assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN,
            persistence.loadSendAtoms("conv_a").single { it.clientMessageId == originalId }.submissionState)
        val renderedUsers = (controller.state.value.timeline as Loadable.Ready).value.filter { it.isUser }
        assertEquals("旧记录和两条主动新消息必须全部保留", 3, renderedUsers.size)
        assertEquals("按独立客户端身份保留每条消息的正文",
            sent.associate { it.clientMessageId to it.text },
            renderedUsers.associate { it.clientMessageId to it.text })
        controller.close()
    }

    @Test fun lateRecoveryOfUnknownSendDoesNotSwallowANewSameTextSubmission() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val controller = controller(repository, persistence)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        val text = "新旧内容相同但身份不同"
        controller.editDraft(text); controller.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId
        repository.loseMessageReceipt = false
        val queryGate = CompletableDeferred<TimelineMessage?>()
        repository.queryGates[originalId.value] = queryGate

        controller.retryPendingSubmissions(); runCurrent()
        assertEquals("旧提交结果查询已挂起", 1, repository.queries)
        controller.editDraft(text); controller.sendDraft(); runCurrent()
        val newId = repository.messages.last().clientMessageId
        assertNotEquals("恢复中的旧消息不能吞并主动的新发送", originalId, newId)

        queryGate.complete(TimelineMessage(
            id = "server_${originalId.value}",
            sender = "user",
            parts = listOf(MessagePart.Text(text)),
            timestamp = 0,
            state = "queued",
            conversationId = ConversationId("conv_a"),
            clientMessageId = originalId,
        ))
        runCurrent()

        assertEquals(listOf(originalId, newId), repository.messages.map { it.clientMessageId })
        assertEquals(setOf(originalId, newId),
            persistence.loadSendAtoms("conv_a").map { it.clientMessageId }.toSet())
        assertEquals(setOf(LocalSubmissionState.ACCEPTED),
            persistence.loadSendAtoms("conv_a").map { it.submissionState }.toSet())
        val rows = (controller.state.value.timeline as Loadable.Ready).value.filter { it.isUser }
        assertEquals(listOf(text, text), rows.map { it.text })
        assertEquals(setOf(originalId, newId), rows.mapNotNull { it.clientMessageId }.toSet())
        controller.close()
    }

    @Test fun ordinaryRecoveryDoesNotReplaceANewerDraft() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val first = controller(repository, persistence)
        runCurrent(); first.openThread("conv_a"); runCurrent()
        first.editDraft("等待查询的旧消息"); first.sendDraft(); runCurrent()
        first.editDraft("用户刚写的新草稿")
        first.close()
        repository.loseMessageReceipt = false
        val restarted = controller(repository, persistence)
        runCurrent(); restarted.retryPendingSubmissions(); runCurrent()

        assertEquals(1, repository.queries)
        assertEquals(1, repository.messages.size)
        assertEquals("用户刚写的新草稿", restarted.state.value.draft)
        assertEquals(listOf("等待查询的旧消息"), userTexts(restarted))
        restarted.close()
    }

    @Test fun aFailedExplicitOutcomeQueryRetainsTheUnknownMessageWithoutResending() = runTest {
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val controller = controller(repository)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("查询失败时先保留"); controller.sendDraft(); runCurrent()
        repository.queryFailure = true
        controller.retryPendingSubmissions(); runCurrent()

        assertEquals(1, repository.queries)
        assertEquals("查询失败不能自动重发", 1, repository.messages.size)
        assertEquals(listOf("查询失败时先保留"), userTexts(controller))
        assertTrue(controller.state.value.notice?.startsWith("SEND_OUTCOME_UNKNOWN:") == true)
        controller.close()
    }

    @Test fun anExplicitlyAbsentOrdinaryMessageRetriesWithTheOriginalIdentity() = runTest {
        val repository = EmptyHostHistory().apply {
            loseMessageReceipt = true
            commitOrdinaryMessage = false
        }
        val controller = controller(repository)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("查询不存在后重试"); controller.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId
        repository.loseMessageReceipt = false
        repository.commitOrdinaryMessage = true
        controller.retryPendingSubmissions(); runCurrent()

        assertEquals(1, repository.queries)
        assertEquals(listOf(originalId, originalId), repository.messages.map { it.clientMessageId })
        assertEquals(listOf("查询不存在后重试"), userTexts(controller))
        controller.close()
    }

    @Test fun anotherThreadsLateReceiptCannotEraseAnUnknownSendIdentity() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply {
            ordinaryGates["conv_a"] = CompletableDeferred()
            loseReceiptOnConversation = "conv_b"
        }
        val first = controller(repository, persistence)
        runCurrent(); first.openThread("conv_a"); runCurrent()
        first.editDraft("A 的慢请求"); first.sendDraft(); runCurrent()
        first.openThread("conv_b"); runCurrent()
        first.editDraft("B 的未知请求"); first.sendDraft(); runCurrent()
        val originalId = repository.messages.last().clientMessageId
        repository.ordinaryGates.getValue("conv_a").complete(Unit); runCurrent()
        first.close()
        repository.loseReceiptOnConversation = null
        val restarted = controller(repository, persistence)
        runCurrent(); restarted.retryPendingSubmissions(); runCurrent()

        assertEquals("B 的结果必须先查询", 1, repository.queries)
        assertEquals("A 的回执不能导致 B 重复提交", 2, repository.messages.size)
        assertEquals(originalId, persistence.loadSendAtoms("conv_b").single().clientMessageId)
        restarted.close()
    }

    @Test fun anotherThreadsLateFailureCannotChangeTheCurrentComposerOrNotice() = runTest {
        val repository = EmptyHostHistory().apply {
            ordinaryGates["conv_a"] = CompletableDeferred()
            loseReceiptOnConversation = "conv_a"
        }
        val controller = controller(repository)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("A 的迟到错误"); controller.sendDraft(); runCurrent()
        controller.openThread("conv_b"); runCurrent()
        controller.editDraft("B 的新草稿")
        repository.ordinaryGates.getValue("conv_a").complete(Unit); runCurrent()

        assertEquals("B 的新草稿", controller.state.value.draft)
        assertEquals(ComposerState.EDITING, controller.state.value.composer)
        assertNull("A 的错误不能提示到 B", controller.state.value.notice)
        assertTrue(userTexts(controller).isEmpty())
        controller.close()
    }

    @Test fun anOldSendFailureCannotRestoreATextThatTheUserAlreadyReplacedAndCleared() = runTest {
        val gate = CompletableDeferred<Unit>()
        val repository = EmptyHostHistory().apply {
            ordinaryGates["conv_a"] = gate
            loseMessageReceipt = true
            commitOrdinaryMessage = false
        }
        val controller = controller(repository)
        try {
            runCurrent(); controller.openThread("conv_a"); runCurrent()
            controller.editDraft("已经提交的旧文字"); controller.sendDraft(); runCurrent()
            controller.editDraft("后来输入的新文字"); controller.editDraft("")
            gate.complete(Unit); runCurrent()
            assertEquals("用户清空的新草稿不属于旧提交", "", controller.state.value.draft)
        } finally { gate.complete(Unit); controller.close() }
    }

    @Test fun aRetryInitiationWithoutRemoteReceiptDoesNotConfirmTheMessage() = runTest {
        val store = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true; commitOrdinaryMessage = false }
        val controller = controller(repository, store)
        try {
            runCurrent(); controller.openThread("conv_a"); runCurrent()
            controller.editDraft("等待真实受理"); controller.sendDraft(); runCurrent()
            val original = store.loadSendAtoms("conv_a").single().clientMessageId
            repository.loseMessageReceipt = false
            repository.initiationOnly = true
            controller.retryPendingSubmissions(); runCurrent()
            assertEquals(original, repository.messages.last().clientMessageId)
            assertNotEquals("只有远端回执能确认受理", LocalSubmissionState.ACCEPTED,
                store.loadSendAtoms("conv_a").single().submissionState)
        } finally { controller.close() }
    }

    private fun TestScope.controller(repository: ConversationRepository, persistence: WorkbenchPersistence? = null, batched: Boolean = false) = WorkbenchController(
        this,
        repository,
        object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("test"), emptyList())
        },
        { ConversationScope("profile", "gateway", "account", "install") },
        persistence = persistence,
        persistenceDispatcher = UnconfinedTestDispatcher(testScheduler),
        supportsMessageBatches = batched,
        // 客户端默认不合并；批处理用例需要一个可推进的窗口，显式给 1.5 秒。
        debouncePolicy = if (batched) DebouncePolicy(delay = 1_500.milliseconds) else DebouncePolicy(),
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    private fun userTexts(controller: WorkbenchController): List<String> =
        (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().filter { it.isUser }.map { it.text }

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

    private class MemoryPersistence : WorkbenchPersistence {
        var failNextAcceptanceWrite = false
        var failNextDispatchWrite = false
        private var checkpoint: WorkbenchCheckpoint? = null
        private val atoms = linkedMapOf<String, List<LocalSendAtom>>()
        override fun load() = checkpoint
        override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
        override fun loadSendAtoms(conversationId: String) = atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) {
            if (failNextDispatchWrite && atoms.any { it.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN && it.submissionErrorCode == null }) {
                failNextDispatchWrite = false
                throw java.io.IOException("DISPATCH_WRITE_FAILED")
            }
            if (failNextAcceptanceWrite && atoms.any { it.submissionState == LocalSubmissionState.ACCEPTED }) {
                failNextAcceptanceWrite = false
                error("MIRROR_WRITE_FAILED")
            }
            this.atoms[conversationId] = atoms.toList()
        }
    }

    private class EmptyHostHistory : ConversationRepository, MessageOutcomeQuery {
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 16)
        val batches = mutableListOf<MessageBatch>()
        val messages = mutableListOf<OutgoingMessage>()
        var queries = 0
        var beforeMessage: (() -> Unit)? = null
        var beforeBatch: (() -> Unit)? = null
        var batchGate: CompletableDeferred<Unit>? = null
        var loseBatchReceipt = false
        var loseMessageReceipt = false
        var initiationOnly = false
        var commitOrdinaryMessage = true
        var queryFailure = false
        var cancelBatchRequest = false
        var loseReceiptOnConversation: String? = null
        val ordinaryGates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val queryGates = mutableMapOf<String, CompletableDeferred<TimelineMessage?>>()
        private val accepted = linkedMapOf<String, TimelineMessage>()
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
            listOf("conv_a", "conv_b").mapIndexed { index, id -> ConversationSummary(ConversationId(id), id, index.toLong()) },
            null,
        )
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            Conversation(ConversationId("conv_a"), "conv_a", 0)
        override suspend fun submitMessage(message: OutgoingMessage) = submitMessage("conv_a", message)
        override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
            messages += message
            beforeMessage?.invoke()
            if (commitOrdinaryMessage) {
                accepted[message.clientMessageId.value] = TimelineMessage(
                    "server_${message.clientMessageId.value}", "user", emptyList(), 0, "queued",
                    ConversationId(conversationId), clientMessageId = message.clientMessageId,
                )
            }
            ordinaryGates[conversationId]?.await()
            if (loseMessageReceipt || loseReceiptOnConversation == conversationId) throw java.io.IOException("RESPONSE_LOST")
            return MessageAcceptance("server_${message.clientMessageId.value}", message.clientMessageId.value, authoritative = !initiationOnly)
        }
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance {
            batches += batch
            beforeBatch?.invoke()
            if (cancelBatchRequest) throw kotlinx.coroutines.CancellationException("REQUEST_CANCELLED")
            batch.messages.forEach { message -> accepted[message.clientMessageId.value] = TimelineMessage(
                "server_${message.clientMessageId.value}", "user", emptyList(), 0, "queued",
                ConversationId(batch.clientConversationId!!), clientMessageId = message.clientMessageId,
            ) }
            batchGate?.await()
            if (loseBatchReceipt) throw java.io.IOException("RESPONSE_LOST")
            return BatchAcceptance(batch.batchId, batch.messages.associate { it.clientMessageId.value to "server_${it.clientMessageId.value}" })
        }
        override suspend fun queryMessage(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? {
            queries++
            if (queryFailure) throw java.io.IOException("QUERY_UNAVAILABLE")
            queryGates[clientMessageId.value]?.let { return it.await() }
            return accepted[clientMessageId.value]?.takeIf { it.conversationId?.value == conversationId }
        }
        override suspend fun steerMessage(conversationId: String, message: OutgoingMessage) = submitMessage(conversationId, message)
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        override fun observeEvents(scope: ConversationScope) = events
    }
}
