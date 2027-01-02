package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchSteeringDeliveryTest : WorkbenchDuplicateAndDeliveryFixture() {
    @Test fun `引导派发前轮次变化会退回原稿且不会调用宿主`() = runTest {
        val repository = Repository().apply {
            generationId.value = "before"
            generationState.value = GenerationState.RUNNING
        }
        val persistence = MemoryPersistence()
        val controller = controller(repository, resetGenerationOnOpen = false, persistence = persistence)
        try {
            controller.openThread("conv_a"); runCurrent()
            controller.editDraft("保留引导原稿")
            controller.sendDraft(MessageDeliveryMode.STEER)
            repository.generationId.value = "after"
            runCurrent()
            assertTrue(repository.steeringClientIds.isEmpty())
            assertEquals("保留引导原稿", controller.state.value.draft)
            assertTrue(rows(controller).none { it.isUser })
            val atom = persistence.loadSendAtoms("conv_a").single()
            assertTrue(atom.confirmedNotDelivered)
            assertEquals("STEERING_GENERATION_CHANGED", atom.submissionErrorCode)
        } finally { controller.close() }
    }

    @Test
    fun queueChoiceCreatesASeparateCardUntilTheHostAcceptsTheMessage() = runTest {
        val repository = Repository()
        repository.queueNextSend = true
        repository.generationId.value = "gen_live"
        repository.generationState.value = GenerationState.RUNNING
        val controller = controller(repository, resetGenerationOnOpen = false)
        runCurrent()
        controller.editDraft("等当前任务结束后再发")
        controller.sendDraft(MessageDeliveryMode.QUEUE)
        runCurrent()

        val queued = controller.state.value.pendingDeliveries.single()
        assertEquals("等当前任务结束后再发", queued.text)
        assertEquals(PendingDeliveryState.QUEUED, queued.state)
        assertEquals("", controller.state.value.draft)
        assertFalse("排队项不能提前变成普通用户气泡", rows(controller).any { it.isUser })

        repository.events.emit(
            VerifiedConversationEvent.MessageAccepted(
                eventId = "accepted_queue",
                occurredAt = 100,
                messageId = "server_queue",
                correlationId = queued.clientMessageId.value,
                conversationId = ConversationId("conv_a"),
            ),
        )
        runCurrent()

        assertTrue(controller.state.value.pendingDeliveries.isEmpty())
        assertEquals(1, rows(controller).count { it.isUser })
        controller.close()
    }

    @Test
    fun steeringChoiceUsesTheLiveTurnAndNeverBecomesAQueuedNewTurn() = runTest {
        val repository = Repository()
        repository.generationId.value = "gen_live"
        repository.generationState.value = GenerationState.RUNNING
        val controller = controller(repository, resetGenerationOnOpen = false)
        runCurrent()
        controller.editDraft("先检查失败用例")
        controller.sendDraft(MessageDeliveryMode.STEER)
        runCurrent()

        assertEquals(listOf("先检查失败用例"), repository.steered)
        assertTrue(repository.submitted.isEmpty())
        assertTrue(controller.state.value.pendingDeliveries.isEmpty())
        assertEquals("STEERED:CURRENT_TURN", controller.state.value.notice)
        // 新规格：引导始终保留用户身份，原文不拼接系统前缀，同任务不结束运行状态
        val userRow = rows(controller).single { it.isUser }
        assertEquals("先检查失败用例", userRow.text)
        assertTrue("引导输入不得拼接已引导系统前缀", rows(controller).none { it.text.contains("已引导") })
        assertEquals("任务保持运行，引导不提前终态", GenerationState.RUNNING, repository.generationState.value)
        controller.close()
    }

    @Test
    fun steeringWithProvisionalAcceptanceKeepsUserRowAndPreservesGenerationForRecovery() = runTest {
        val repository = Repository()
        repository.generationId.value = "gen_live"
        repository.generationState.value = GenerationState.RUNNING
        val controller = controller(repository, resetGenerationOnOpen = false)
        runCurrent()
        controller.editDraft("引导保留用户原文且记住generation")
        controller.sendDraft(MessageDeliveryMode.STEER)
        runCurrent()

        val userRow = rows(controller).single { it.isUser }
        assertEquals("引导保留用户原文且记住generation", userRow.text)
        assertEquals(AgentMessageStatus.DELIVERED, userRow.messageStatus)
        // 验证迟到的远端权威用户行到达后能够原位升级且不会拆分为两行
        repository.events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                "user_remote_authoritative", 50, 1,
                TimelineMessage(
                    id = "msg_server_authoritative_steer_1",
                    sender = "user",
                    parts = listOf(MessagePart.Text("引导保留用户原文且记住generation")),
                    timestamp = userRow.timestamp,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_a"),
                    clientMessageId = userRow.clientMessageId,
                    generationId = "gen_live",
                )
            )
        )
        runCurrent()

        val updatedUserRow = rows(controller).single { it.isUser }
        assertEquals("msg_server_authoritative_steer_1", updatedUserRow.key)
        assertFalse("获得权威服务端消息后不应是占位符", updatedUserRow.pendingAcceptance)
        assertEquals("gen_live", updatedUserRow.generationId)
        controller.close()
    }

    @Test
    fun steeringFailureOrOutcomeUnknownRetainsDiagnosticIdentity() = runTest {
        for (loseReceipt in listOf(false, true)) {
            val repository = Repository()
            repository.generationId.value = "gen_live"
            repository.generationState.value = GenerationState.RUNNING
            if (loseReceipt) {
                repository.loseNextSteerReceipt = true
            } else {
                repository.failNextSteer = true
            }
            val controller = controller(repository, resetGenerationOnOpen = false)
            runCurrent()
            controller.editDraft(if (loseReceipt) "网络丢失回执的引导" else "明确失败的引导")
            controller.sendDraft(MessageDeliveryMode.STEER)
            runCurrent()

            // 失败或断线只保留与原请求对应的诊断，已有任务继续运行。
            assertTrue(rows(controller).none { it.isUser })
            val diagnostic = rows(controller).single { it.failureDiagnostic }
            assertEquals(repository.steeringClientIds.single(), diagnostic.clientMessageId)
            assertEquals(if (loseReceipt) "STEERING_RECEIPT_LOST" else "STEER_UNAVAILABLE", diagnostic.submissionFailureCode)
            assertEquals("原任务保持运行", GenerationState.RUNNING, repository.generationState.value)
            controller.close()
        }
    }

    @Test
    fun remoteAuthoritativeUserArrivingBeforeSteerAcceptanceResolvesCleanly() = runTest {
        val repository = Repository()
        repository.generationId.value = "gen_live"
        repository.generationState.value = GenerationState.RUNNING
        val gate = kotlinx.coroutines.CompletableDeferred<MessageAcceptance>()
        repository.steerGate = gate
        val controller = controller(repository, resetGenerationOnOpen = false)
        runCurrent()
        controller.editDraft("乱序先到引导")
        controller.sendDraft(MessageDeliveryMode.STEER)
        runCurrent()

        // 此时 steerMessage 仍在等待 gate，本地已记录 clientMessageId 并上屏占位行
        assertEquals(1, repository.steeringClientIds.size)
        val clientId = repository.steeringClientIds.single()
        val prompt = rows(controller).single { it.isUser }
        assertEquals(clientId, prompt.clientMessageId)

        emitEarlySteer(repository, clientId, prompt)
        runCurrent()

        // 随后 acceptance 终于到达并 complete
        gate.complete(
            MessageAcceptance(
                clientId.value,
                clientId.value,
                "gen_live",
                MessageDeliveryMode.STEER,
                authoritative = false,
            ),
        )
        runCurrent()

        val rendered = rows(controller)
        assertEquals("乱序先到的远端行与本地引导记录必须唯一合并，不得拆分为两行", 1, rendered.count { it.isUser })
        val finalUser = rendered.single { it.isUser }
        assertEquals("msg_server_early_steer", finalUser.key)
        assertFalse("获得权威服务端消息后不应是占位符", finalUser.pendingAcceptance)
        assertEquals("gen_live", finalUser.generationId)
        assertEquals("原任务保持运行", GenerationState.RUNNING, repository.generationState.value)
        controller.close()
    }

    private suspend fun emitEarlySteer(repository: Repository, clientId: ClientMessageId, prompt: TimelineEntry) {
        // 远端真实权威 user 消息在 acceptance 前先到达
        repository.events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                "user_remote_early", 60, 1,
                TimelineMessage(
                    id = "msg_server_early_steer",
                    sender = "user",
                    parts = listOf(MessagePart.Text("乱序先到引导")),
                    timestamp = prompt.timestamp,
                    state = "CONFIRMED",
                    conversationId = ConversationId("conv_a"),
                    clientMessageId = clientId,
                    generationId = "gen_live",
                ),
            ),
        )
    }

    @Test
    fun steeringAcceptedPersistsAcceptedStateAndRealGenerationWithoutResendingOnRestart() = runTest {
        val repository = Repository()
        repository.generationId.value = "gen_live"
        repository.generationState.value = GenerationState.RUNNING
        val persistence = MemoryPersistence()
        val controller = controller(repository, resetGenerationOnOpen = false, persistence = persistence)
        runCurrent()

        controller.editDraft("持久化保存的引导")
        controller.sendDraft(MessageDeliveryMode.STEER)
        runCurrent()
        controller.flushPendingPersistence()

        // 1. 验证 LocalSendAtom 明确为 ACCEPTED，且无合成的假服务器 ID（仍然保留 clientId 占位），记录 generation
        val atoms = persistence.loadSendAtoms("conv_a")
        val steerAtom = atoms.single { it.clientMessageId.value in repository.steeringClientIds.map { id -> id.value } }
        assertEquals("已受理工件必须持久化为 ACCEPTED", LocalSubmissionState.ACCEPTED, steerAtom.submissionState)
        assertFalse("禁止产生 steer_ 假服务器 ID", steerAtom.messageId?.startsWith("steer_") == true)
        assertEquals("steer 投递模式正确", MessageDeliveryMode.STEER, steerAtom.delivery)

        // 2. 验证 checkpoint 中持久化记录了真实 generationId
        val checkpoint = persistence.checkpoint!!
        assertTrue(
            "checkpoint 必须持久记住 clientId 与真实 generationId 的关联",
            checkpoint.messageGenerations.any {
                it.conversationId == "conv_a" &&
                it.messageId == steerAtom.clientMessageId.value &&
                it.generationId == "gen_live"
            },
        )

        controller.close()

        // 3. 重启 Controller，验证不会重新触发第二轮 steerMessage 投递
        val restartedRepo = Repository()
        restartedRepo.generationId.value = "gen_live"
        restartedRepo.generationState.value = GenerationState.RUNNING
        val restarted = controller(restartedRepo, resetGenerationOnOpen = false, persistence = persistence)
        runCurrent()

        assertEquals("重启后已 ACCEPTED 的引导绝不二次投递", 0, restartedRepo.steered.size)
        val reopenedRow = rows(restarted).single { it.isUser }
        assertEquals("持久化恢复后用户正文完整", "持久化保存的引导", reopenedRow.text)
        assertEquals("gen_live", reopenedRow.generationId)
        restarted.close()
    }

    @Test
    fun steeringDoesNotRequireAClientCapabilityAndKeepsTheOriginalCommandText() = runTest {
        val repository = Repository()
        repository.generationId.value = "gen_live"
        repository.generationState.value = GenerationState.RUNNING
        val controller = controller(repository, resetGenerationOnOpen = false)
        runCurrent()
        val text = " /host-command 'a b'\n 保留末尾空白  "
        controller.editDraft(text)
        controller.sendDraft(MessageDeliveryMode.STEER)
        runCurrent()

        assertEquals(listOf(text), repository.steered)
        assertTrue(repository.submitted.isEmpty())
        assertTrue(controller.state.value.pendingDeliveries.isEmpty())
        controller.close()
    }

    @Test
    fun selectedSteeringIsNotChangedIntoANormalMessageWhenLocalStateIsIdle() = runTest {
        val repository = Repository()
        val controller = controller(repository)
        runCurrent()
        controller.editDraft("将已选择的引导交给宿主处理")
        controller.sendDraft(MessageDeliveryMode.STEER)
        runCurrent()

        assertEquals(listOf("将已选择的引导交给宿主处理"), repository.steered)
        assertTrue(repository.submitted.isEmpty())
        controller.close()
    }

    @Test
    fun aKnownSteeringFailureCanBeSentAsTheNewlySelectedQueueMode() = runTest {
        val repository = Repository()
        repository.generationId.value = "gen_live"
        repository.generationState.value = GenerationState.RUNNING
        repository.failNextSteer = true
        val controller = controller(repository, resetGenerationOnOpen = false)
        runCurrent()
        val text = "保留内容并改选排队"
        controller.editDraft(text)
        controller.sendDraft(MessageDeliveryMode.STEER)
        runCurrent()
        assertEquals(text, controller.state.value.draft)
        val failedClientId = repository.steeringClientIds.single()

        repository.queueNextSend = true
        controller.sendDraft(MessageDeliveryMode.QUEUE)
        runCurrent()

        assertEquals(listOf(MessageDeliveryMode.QUEUE), repository.submittedModes)
        assertEquals(listOf(text), repository.steered)
        assertNotEquals("改变发送方式后不得复用已提交的请求身份", failedClientId, repository.submittedClientIds.single())
        controller.close()
    }

    @Test
    fun retryingSteeringAfterAnExplicitNotForwardedResponseUsesANewIdentity() = runTest {
        val repository = Repository()
        repository.generationId.value = "gen_live"
        repository.generationState.value = GenerationState.RUNNING
        repository.failNextSteer = true
        val controller = controller(repository, resetGenerationOnOpen = false)
        runCurrent()
        val text = "宿主尚未开始当前轮次，稍后再次引导"
        controller.editDraft(text)
        controller.sendDraft(MessageDeliveryMode.STEER)
        runCurrent()
        assertEquals(text, controller.state.value.draft)
        val rejectedClientId = repository.steeringClientIds.single()

        controller.sendDraft(MessageDeliveryMode.STEER)
        runCurrent()

        assertEquals(listOf(text, text), repository.steered)
        assertNotEquals("明确未转交的重试必须创建新请求", rejectedClientId, repository.steeringClientIds.last())
        assertEquals("明确未转交不得查询为旧操作", 0, repository.messageQueries)
        assertTrue(repository.submitted.isEmpty())
        controller.close()
    }

    @Test
    fun anUnknownSteeringOutcomeDoesNotBlockANewSendUnderAnotherDeliveryMode() = runTest {
        val repository = Repository()
        repository.generationId.value = "gen_live"
        repository.generationState.value = GenerationState.RUNNING
        repository.loseNextSteerReceipt = true
        val controller = controller(repository, resetGenerationOnOpen = false)
        runCurrent()
        val text = "先确认当前引导是否已被接收"
        controller.editDraft(text)
        controller.sendDraft(MessageDeliveryMode.STEER)
        runCurrent()
        assertTrue(controller.state.value.hasUnknownSubmissionOutcome)
        assertEquals("", controller.state.value.draft)
        val unknownClientId = repository.steeringClientIds.single()

        controller.editDraft(text)
        controller.sendDraft(MessageDeliveryMode.QUEUE)
        runCurrent()

        assertEquals(listOf(text), repository.steered)
        assertEquals(listOf(text), repository.submitted)
        assertEquals(listOf(MessageDeliveryMode.QUEUE), repository.submittedModes)
        assertNotEquals(unknownClientId, repository.submittedClientIds.single())
        assertTrue(controller.state.value.pendingDeliveries.isEmpty())
        assertEquals("", controller.state.value.draft)
        assertTrue("旧 steer 结果仍保留为未知", controller.state.value.hasUnknownSubmissionOutcome)
        assertEquals(repository.submittedClientIds.single(), rows(controller).single { it.isUser }.clientMessageId)
        assertEquals(unknownClientId, rows(controller).single { it.failureDiagnostic }.clientMessageId)
        assertEquals(0, repository.messageQueries)
        controller.close()
    }

    @Test
    fun multipleUnknownSubmissionsWithTheSameTextDoNotBlockAnotherExplicitSend() = runTest {
        val repository = Repository()
        repository.generationId.value = "gen_live"
        repository.generationState.value = GenerationState.RUNNING
        val controller = controller(repository, resetGenerationOnOpen = false)
        runCurrent()
        val text = "重复正文也代表一次新的用户操作"

        repeat(2) {
            repository.loseNextSteerReceipt = true
            controller.editDraft(text)
            controller.sendDraft(MessageDeliveryMode.STEER)
            runCurrent()
        }
        val unknownIds = repository.steeringClientIds.toList()
        assertEquals(2, unknownIds.size)
        assertEquals(2, unknownIds.toSet().size)
        assertTrue(controller.state.value.hasUnknownSubmissionOutcome)
        assertEquals("", controller.state.value.draft)
        controller.editDraft(text)
        controller.sendDraft(MessageDeliveryMode.STEER)
        runCurrent()

        assertEquals(listOf(text, text, text), repository.steered)
        assertEquals(3, repository.steeringClientIds.toSet().size)
        assertTrue("新发送不得复用任一未知提交身份", repository.steeringClientIds.last() !in unknownIds)
        assertEquals(1, rows(controller).count { it.isUser })
        assertEquals(unknownIds.toSet(), rows(controller).filter { it.failureDiagnostic }.mapNotNull { it.clientMessageId }.toSet())
        assertEquals(0, repository.messageQueries)
        controller.close()
    }

    @Test
    fun queuedMessagesSurviveSessionChangeAndFailedStateIsRetriable() = runTest {
        val repository = Repository()
        repository.queueNextSend = true
        repository.generationId.value = "gen_live"
        repository.generationState.value = GenerationState.RUNNING
        val first = controller(repository, resetGenerationOnOpen = false)
        runCurrent()
        first.editDraft("重连后仍需保留")
        first.sendDraft(MessageDeliveryMode.QUEUE)
        runCurrent()
        val queued = first.state.value.pendingDeliveries.single()
        first.close()

        val reopened = controller(repository, resetGenerationOnOpen = false)
        runCurrent()
        assertEquals(
            listOf("重连后仍需保留"),
            reopened.state.value.pendingDeliveries.map { it.text },
        )

        repository.events.emit(
            VerifiedConversationEvent.PendingDeliveryUpdated(
                eventId = "queue_failed",
                occurredAt = 200,
                delivery = queued.copy(
                    state = PendingDeliveryState.FAILED,
                    errorCode = "AGENT_OFFLINE",
                ),
            ),
        )
        runCurrent()
        assertEquals(PendingDeliveryState.FAILED, reopened.state.value.pendingDeliveries.single().state)

        reopened.retryPendingDeliveries()
        runCurrent()
        assertEquals(1, repository.retryCalls)
        reopened.close()
    }
}
