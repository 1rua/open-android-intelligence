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
class WorkbenchGenerationLifecycleTest {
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

    @Test fun confirmedCancellationAndLegacyAssociationSurviveAControllerRestart() = runTest {
        for (eventConfirmation in listOf(false, true)) {
            val saved = MemoryPersistence()
            val repository = Repository()
            val first = controller(repository, persistence=saved)
            runCurrent()
            repository.generationId.value = "gen_a"
            repository.events.emit(question()); runCurrent()
            repository.events.emit(terminal("gen_a", AgentMessageStatus.DELIVERED).copy(eventId="delivered",revision=1)); runCurrent()
            repository.events.emit(stream("progress", "gen_a", "已生成的内容")); runCurrent()
            if (eventConfirmation) {
                repository.events.emit(VerifiedConversationEvent.GenerationCancelled("cancelled",3,"gen_a",ConversationId("conv_a"))); runCurrent()
            } else {
                first.stopGeneration(); runCurrent()
                repository.cancelResult.complete(CancelGenerationResult(CancelGenerationOutcome.CANCELLED)); runCurrent()
            }
            repository.events.emit(terminal(null, AgentMessageStatus.FAILED).copy(eventId="legacy_failure")); runCurrent()
            first.flushPendingPersistence()
            assertTrue(saved.checkpoint!!.cancellations.contains(SavedCancellation("conv_a","gen_a")))
            assertTrue(saved.checkpoint!!.messageGenerations.any { it.messageId=="cm_question" && it.generationId=="gen_a" })
            if (eventConfirmation) assertTrue("cancelled" in saved.checkpoint!!.eventIds)
            first.close()
            val restartedRepository = Repository()
            val restarted = controller(restartedRepository, persistence=saved)
            runCurrent()
            assertFalse(rows(restarted).any { it.messageStatus==AgentMessageStatus.FAILED || it.isStreaming })
            assertTrue(rows(restarted).any { it.text=="已生成的内容" })
            restartedRepository.generationId.value="gen_a"
            restartedRepository.generationState.value=GenerationState.FAILED; runCurrent()
            assertEquals(GenerationState.CANCELLED,restarted.state.value.generation)
            restartedRepository.events.emit(terminal(null, AgentMessageStatus.FAILED).copy(eventId="late_legacy_failure",revision=3)); runCurrent()
            assertFalse(rows(restarted).any { it.messageStatus==AgentMessageStatus.FAILED })
            restartedRepository.generationId.value="gen_b"
            restartedRepository.events.emit(terminal("gen_b",AgentMessageStatus.FAILED).copy(eventId="new_real_failure",revision=4)); runCurrent()
            assertEquals(GenerationState.FAILED,restarted.state.value.generation)
            assertTrue(rows(restarted).any { it.messageStatus==AgentMessageStatus.FAILED })
            restarted.close()
        }
    }

    @Test fun uncertainCancelReconcilesFailureStreamingAndComposerWithOrWithoutAClearedTracker() = runTest {
        for (outcome in listOf(null, CancelGenerationOutcome.OUTCOME_UNKNOWN, CancelGenerationOutcome.UNSUPPORTED, CancelGenerationOutcome.ALREADY_COMPLETED)) {
            for (clearTracker in listOf(false,true)) {
                val repository=Repository()
                val controller=controller(repository)
                runCurrent()
                repository.generationId.value="gen_a"
                repository.events.emit(question()); runCurrent()
                repository.events.emit(stream("partial","gen_a","保留部分输出")); runCurrent()
                repository.events.emit(terminal("gen_a",AgentMessageStatus.DELIVERED).copy(eventId="delivered",revision=1)); runCurrent()
                controller.stopGeneration(); runCurrent()
                if (clearTracker) repository.generationId.value=null
                repository.events.emit(terminal(if (clearTracker) null else "gen_a",AgentMessageStatus.FAILED)); runCurrent()
                repository.generationState.value=GenerationState.FAILED; runCurrent()
                assertEquals(GenerationState.CANCEL_REQUESTED,controller.state.value.generation)
                if (outcome==null) repository.cancelResult.completeExceptionally(java.io.IOException("lost cancel response"))
                else repository.cancelResult.complete(CancelGenerationResult(outcome,"STOP_UNCONFIRMED"))
                runCurrent()
                assertEquals(GenerationState.FAILED,controller.state.value.generation)
                assertNull(controller.state.value.notice)
                assertEquals(1, rows(controller).count { it.failureDiagnostic })
                assertFalse(rows(controller).any { it.isStreaming })
                assertTrue(rows(controller).any { it.text=="保留部分输出" })
                assertEquals(ComposerState.EDITING,controller.state.value.composer)
                controller.editDraft("下一条消息")
                assertTrue(controller.state.value.canSend)
                controller.sendDraft(); runCurrent()
                assertEquals(1,repository.submissions)
                controller.close()
            }
        }
    }

    @Test fun aNewerCompletedReceiptWinsOverADeferredFailureAndAnUnknownCancelResponse() = runTest {
        val repository=Repository()
        val controller=controller(repository)
        runCurrent()
        repository.generationId.value="gen_a"
        repository.events.emit(stream("partial","gen_a","输出")); runCurrent()
        controller.stopGeneration(); runCurrent()
        repository.events.emit(terminal("gen_a",AgentMessageStatus.FAILED)); runCurrent()
        repository.events.emit(terminal("gen_a",AgentMessageStatus.COMPLETED).copy(eventId="completed",revision=3)); runCurrent()
        repository.cancelResult.complete(CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN)); runCurrent()
        assertEquals(GenerationState.COMPLETED,controller.state.value.generation)
        assertNull(controller.state.value.notice)
        assertFalse(rows(controller).any { it.isStreaming })
        controller.close()
    }

    @Test fun pendingFailureAndLateCancelExceptionCannotSettleANewerTurnOrAnotherConversation() = runTest {
        for (switchThread in listOf(false,true)) {
            val repository=Repository()
            val controller=controller(repository)
            runCurrent()
            repository.generationId.value="gen_a"
            controller.stopGeneration(); runCurrent()
            repository.events.emit(terminal("gen_a",AgentMessageStatus.FAILED)); runCurrent()
            if (switchThread) controller.openThread("conv_b")
            repository.generationId.value="gen_b"
            repository.generationState.value=GenerationState.RUNNING; runCurrent()
            repository.cancelResult.completeExceptionally(java.io.IOException("old cancel failed")); runCurrent()
            assertEquals(GenerationState.RUNNING,controller.state.value.generation)
            assertNull(controller.state.value.notice)
            controller.close()
        }
    }

    @Test fun confirmedCancellationEventWinsOverDeferredFailureAndAnUncertainHttpResponse() = runTest {
        val repository=Repository()
        val controller=controller(repository)
        runCurrent()
        repository.generationId.value="gen_a"
        controller.stopGeneration(); runCurrent()
        repository.events.emit(terminal("gen_a",AgentMessageStatus.FAILED)); runCurrent()
        repository.events.emit(VerifiedConversationEvent.GenerationCancelled("cancel",4,"gen_a",ConversationId("conv_a"))); runCurrent()
        repository.cancelResult.completeExceptionally(java.io.IOException("lost response")); runCurrent()
        assertEquals(GenerationState.CANCELLED,controller.state.value.generation)
        assertNull(controller.state.value.notice)
        controller.close()
    }

    @Test fun confirmedCancellationHidesFailureReceiptsInEitherArrivalOrderAndPreservesOutput() = runTest {
        for (failureFirst in listOf(false, true)) {
            val repository = Repository()
            val controller = controller(repository)
            runCurrent()
            repository.generationId.value = "gen_a"
            repository.events.emit(VerifiedConversationEvent.TimelineUpsert("question", 1, 1,
                TimelineMessage("msg_question", "user", listOf(MessagePart.Text("问题")), 1, "DELIVERED",
                    ConversationId("conv_a"), clientMessageId = ClientMessageId("cm_question")))); runCurrent()
            repository.events.emit(stream("progress", "gen_a", "保留这段回复")); runCurrent()
            controller.stopGeneration(); runCurrent()
            if (failureFirst) {
                repository.events.emit(terminal("gen_a", AgentMessageStatus.FAILED)); runCurrent()
                assertEquals(GenerationState.CANCEL_REQUESTED, controller.state.value.generation)
                assertFalse(controller.state.value.notice.orEmpty().startsWith("AGENT_MESSAGE_FAILED:"))
                assertFalse(rows(controller).any { it.messageStatus == AgentMessageStatus.FAILED })
            }
            repository.cancelResult.complete(CancelGenerationResult(CancelGenerationOutcome.CANCELLED)); runCurrent()
            if (!failureFirst) { repository.events.emit(terminal("gen_a", AgentMessageStatus.FAILED)); runCurrent() }
            assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
            assertFalse(controller.state.value.notice.orEmpty().startsWith("AGENT_MESSAGE_FAILED:"))
            assertTrue(rows(controller).any { it.text == "保留这段回复" && !it.isStreaming })
            assertFalse(rows(controller).any { it.messageStatus == AgentMessageStatus.FAILED })
            repository.generationState.value = GenerationState.FAILED; runCurrent()
            assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
            repository.generationId.value = "gen_b"
            repository.events.emit(terminal("gen_b", AgentMessageStatus.FAILED).copy(
                eventId = "real_failure", revision = 3,
            )); runCurrent()
            assertEquals(GenerationState.FAILED, controller.state.value.generation)
            assertNull(controller.state.value.notice)
            assertEquals(1, rows(controller).count { it.failureDiagnostic })
            assertTrue(rows(controller).any { it.isUser && it.messageStatus == AgentMessageStatus.FAILED })
            controller.editDraft("继续发送")
            assertTrue(controller.state.value.canSend)
            controller.close()
        }
    }

    @Test fun aFailureReceiptWithoutGenerationUsesItsEarlierMessageAssociation() = runTest {
        val repository = Repository()
        val controller = controller(repository)
        runCurrent()
        repository.generationId.value = "gen_a"
        repository.events.emit(terminal("gen_a", AgentMessageStatus.DELIVERED)); runCurrent()
        controller.stopGeneration(); runCurrent()
        repository.cancelResult.complete(CancelGenerationResult(CancelGenerationOutcome.CANCELLED)); runCurrent()
        repository.events.emit(terminal(null, AgentMessageStatus.FAILED).copy(eventId = "legacy_failure", revision = 3)); runCurrent()
        assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        assertNull(controller.state.value.notice)
        controller.close()
    }

    @Test fun anUnconfirmedStopDoesNotPermanentlyHideARealFailure() = runTest {
        val repository = Repository()
        val controller = controller(repository)
        runCurrent()
        repository.generationId.value = "gen_a"
        repository.events.emit(VerifiedConversationEvent.TimelineUpsert("question", 1, 1,
            TimelineMessage("msg_question", "user", listOf(MessagePart.Text("问题")), 1, "DELIVERED",
                ConversationId("conv_a"), clientMessageId = ClientMessageId("cm_question")))); runCurrent()
        controller.stopGeneration(); runCurrent()
        repository.events.emit(terminal("gen_a", AgentMessageStatus.FAILED)); runCurrent()
        assertFalse(rows(controller).any { it.messageStatus == AgentMessageStatus.FAILED })
        repository.cancelResult.complete(CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN)); runCurrent()
        assertTrue(rows(controller).any { it.messageStatus == AgentMessageStatus.FAILED })
        controller.close()
    }

    @Test fun cancellationEventClearsAnEarlierFailureAndLateFailureCannotRestoreIt() = runTest {
        val repository = Repository()
        val controller = controller(repository)
        runCurrent()
        repository.generationId.value = "gen_a"
        repository.events.emit(stream("progress", "gen_a", "部分内容")); runCurrent()
        repository.events.emit(terminal("gen_a", AgentMessageStatus.FAILED)); runCurrent()
        repository.events.emit(VerifiedConversationEvent.GenerationCancelled("cancel", 4, "gen_a", ConversationId("conv_a"))); runCurrent()
        repository.events.emit(terminal("gen_a", AgentMessageStatus.FAILED).copy(eventId = "late_failure", revision = 4)); runCurrent()
        assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        assertNull(controller.state.value.notice)
        assertTrue(rows(controller).any { it.text == "部分内容" && !it.isStreaming })
        controller.close()
    }

    @Test fun stopUsesTheCapturedConversationAndDoesNotWriteItsResultIntoAnotherThread() = runTest {
        val repository=Repository()
        val controller=controller(repository)
        advanceUntilIdle()
        repository.generationId.value="gen_a"
        repository.generationState.value=GenerationState.RUNNING
        runCurrent()
        controller.stopGeneration()
        controller.openThread("conv_b")
        runCurrent()
        assertEquals(listOf("conv_a" to "gen_a"),repository.cancellations)
        repository.cancelResult.complete(CancelGenerationResult(CancelGenerationOutcome.CANCELLED,"stopped A"))
        advanceUntilIdle()
        assertEquals("conv_b",controller.state.value.activeThreadId)
        assertEquals(GenerationState.IDLE,controller.state.value.generation)
        assertNull(controller.state.value.notice)
    }

    @Test fun aStopResponseCannotOverwriteANewerGenerationInTheSameThread() = runTest {
        val repository=Repository()
        val controller=controller(repository)
        advanceUntilIdle()
        repository.generationId.value="gen_a"
        controller.stopGeneration()
        runCurrent()
        repository.generationId.value="gen_b"
        repository.generationState.value=GenerationState.RUNNING
        runCurrent()
        repository.cancelResult.complete(CancelGenerationResult(CancelGenerationOutcome.CANCELLED))
        advanceUntilIdle()
        assertEquals(GenerationState.RUNNING,controller.state.value.generation)
    }

    @Test fun `旧取消失败反馈不能清除新轮次正在等待的停止操作`() = runTest {
        val repository = Repository().apply { useSnapshot = true }
        val first = CompletableDeferred<CancelGenerationResult>()
        val second = CompletableDeferred<CancelGenerationResult>()
        repository.cancelResults["gen_a"] = first
        repository.cancelResults["gen_b"] = second
        val controller = controller(repository)
        runCurrent()
        assertNotNull(repository.generationSnapshot)
        repository.publishSnapshot("gen_a", GenerationState.RUNNING)
        runCurrent()
        controller.stopGeneration(); runCurrent()
        repository.publishSnapshot("gen_b", GenerationState.RUNNING)
        runCurrent()
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)
        controller.stopGeneration(); runCurrent()
        assertEquals(GenerationState.CANCEL_REQUESTED, controller.state.value.generation)
        first.completeExceptionally(IllegalStateException("STALE_GENERATION")); runCurrent()
        assertEquals(GenerationState.CANCEL_REQUESTED, controller.state.value.generation)
        assertNull(controller.state.value.notice)
        controller.stopGeneration(); runCurrent()
        assertEquals(listOf("conv_a" to "gen_a", "conv_a" to "gen_b"), repository.cancellations)
        second.complete(CancelGenerationResult(CancelGenerationOutcome.CANCELLED)); runCurrent()
        assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        controller.close()
    }

    @Test fun `无新消息时仍发布当前会话快照的轮次身份`() = runTest {
        val repository = Repository().apply { useSnapshot = true }
        val controller = controller(repository)
        runCurrent()

        repository.publishSnapshot("old-turn", GenerationState.RUNNING)
        runCurrent()
        assertEquals("old-turn", controller.state.value.generationId)

        repository.publishSnapshot("new-turn", GenerationState.RUNNING)
        runCurrent()
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)
        assertEquals("new-turn", controller.state.value.generationId)

        repository.publishSnapshot("other-turn", GenerationState.RUNNING, conversationId = "other-thread")
        runCurrent()
        assertEquals("new-turn", controller.state.value.generationId)
        controller.close()
    }

    @Test fun `同帧轮次快照不会把旧终态拼接到新轮次`() = runTest {
        val repository = Repository().apply { useSnapshot = true }
        val first = CompletableDeferred<CancelGenerationResult>()
        val second = CompletableDeferred<CancelGenerationResult>()
        repository.cancelResults["gen_a"] = first
        repository.cancelResults["gen_b"] = second
        val controller = controller(repository)
        runCurrent()
        repository.publishSnapshot("gen_a", GenerationState.RUNNING)
        runCurrent()
        controller.stopGeneration(); runCurrent()
        // 模拟仓储内部的两个原始流乱序更新：界面只能看到随后发布的同帧快照。
        repository.generationId.value = "gen_b"
        repository.generationState.value = GenerationState.COMPLETED
        runCurrent()
        repository.publishSnapshot("gen_b", GenerationState.RUNNING)
        runCurrent()
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)
        controller.stopGeneration(); runCurrent()
        assertEquals(listOf("conv_a" to "gen_a", "conv_a" to "gen_b"), repository.cancellations)
        first.completeExceptionally(IllegalStateException("STALE_GENERATION")); runCurrent()
        assertEquals(GenerationState.CANCEL_REQUESTED, controller.state.value.generation)
        second.complete(CancelGenerationResult(CancelGenerationOutcome.CANCELLED)); runCurrent()
        assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        controller.close()
    }

    @Test fun `跨会话迟到快照不能改写当前界面或充当停止身份`() = runTest {
        val repository = Repository().apply { useSnapshot = true }
        val first = CompletableDeferred<CancelGenerationResult>()
        val second = CompletableDeferred<CancelGenerationResult>()
        repository.cancelResults["gen_a"] = first
        repository.cancelResults["gen_b"] = second
        val controller = controller(repository)
        runCurrent()
        repository.publishSnapshot("gen_a", GenerationState.RUNNING, "conv_a"); runCurrent()
        controller.stopGeneration(); runCurrent()
        controller.openThread("conv_b"); runCurrent()
        repository.publishSnapshot("gen_b", GenerationState.RUNNING, "conv_b"); runCurrent()
        repository.publishSnapshot("gen_a", GenerationState.COMPLETED, "conv_a"); runCurrent()
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)
        controller.stopGeneration(); runCurrent()
        assertEquals(listOf("conv_a" to "gen_a"), repository.cancellations)
        repository.publishSnapshot("gen_b", GenerationState.RUNNING, "conv_b"); runCurrent()
        controller.stopGeneration(); runCurrent()
        assertEquals(listOf("conv_a" to "gen_a", "conv_b" to "gen_b"), repository.cancellations)
        first.completeExceptionally(IllegalStateException("STALE_GENERATION")); runCurrent()
        assertEquals(GenerationState.CANCEL_REQUESTED, controller.state.value.generation)
        repository.publishSnapshot("gen_a", GenerationState.COMPLETED, "conv_a"); runCurrent()
        second.complete(CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN)); runCurrent()
        assertEquals("当前停止结果也不能借用另一会话快照结束本会话", GenerationState.CANCEL_REQUESTED, controller.state.value.generation)
        repository.publishSnapshot("gen_b", GenerationState.CANCELLED, "conv_b"); runCurrent()
        assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        controller.close()
    }

    @Test fun successfulStopStillSettlesTheSameGenerationWhenALateDeltaArrivesBeforeItsReceipt() = runTest {
        for (outcome in listOf(CancelGenerationOutcome.CANCELLED,CancelGenerationOutcome.ALREADY_COMPLETED)) {
            val repository=Repository()
            val controller=controller(repository)
            runCurrent()
            repository.generationId.value="gen_a"
            controller.stopGeneration(); runCurrent()
            // The HTTP wrapper clears the tracker before returning the authoritative acknowledgement.
            repository.generationId.value=null
            repository.events.emit(stream("late_a","gen_a","同轮迟到的输出")); runCurrent()
            repository.cancelResult.complete(CancelGenerationResult(outcome)); runCurrent()
            assertEquals(if (outcome==CancelGenerationOutcome.CANCELLED) GenerationState.CANCELLED else GenerationState.COMPLETED,controller.state.value.generation)
            assertFalse(rows(controller).any { it.isStreaming })
            repository.events.emit(stream("after_ack_a","gen_a","回执后的过时输出")); runCurrent()
            assertFalse(rows(controller).any { it.isStreaming || it.text=="回执后的过时输出" })
            controller.close()
        }
    }

    @Test fun aStopReceiptDoesNotCloseAnUnacknowledgedNewLocalSubmission() = runTest {
        val repository=Repository().apply { sendGate=CompletableDeferred() }
        val controller=controller(repository)
        runCurrent()
        repository.generationId.value="gen_a"
        controller.stopGeneration(); runCurrent()
        repository.generationId.value=null
        controller.editDraft("下一轮问题")
        controller.sendDraft(); runCurrent()
        assertEquals(GenerationState.QUEUED,controller.state.value.generation)
        repository.cancelResult.complete(CancelGenerationResult(CancelGenerationOutcome.CANCELLED)); runCurrent()
        assertEquals(GenerationState.QUEUED,controller.state.value.generation)
        repository.sendGate!!.complete(Unit); runCurrent()
    }

    @Test fun aStopReceiptDoesNotOverwriteANewerRemoteGenerationAfterItsTrackerWasCleared() = runTest {
        val repository=Repository()
        val controller=controller(repository)
        runCurrent()
        repository.generationId.value="gen_a"
        controller.stopGeneration(); runCurrent()
        repository.generationId.value=null
        repository.events.emit(stream("progress_b","gen_b","下一轮输出")); runCurrent()
        repository.events.emit(terminal("gen_b",AgentMessageStatus.COMPLETED)); runCurrent()
        assertEquals(GenerationState.COMPLETED,controller.state.value.generation)
        repository.cancelResult.complete(CancelGenerationResult(CancelGenerationOutcome.CANCELLED)); runCurrent()
        assertEquals("An acknowledgement for A must not replace B's terminal outcome",GenerationState.COMPLETED,controller.state.value.generation)
    }

    @Test fun aStopReceiptDoesNotOverwriteAnExplicitOrdinaryMessageRetry() = runTest {
        assertStopDoesNotOverwriteRetry(batch=false)
    }

    @Test fun aStopReceiptDoesNotOverwriteAnExplicitBatchRetry() = runTest {
        assertStopDoesNotOverwriteRetry(batch=true)
    }

    private suspend fun TestScope.assertStopDoesNotOverwriteRetry(batch: Boolean) {
        val repository=Repository().apply { submitFailure=IllegalStateException("SEND_MESSAGE_FAILED:400") }
        val controller=controller(repository,batches=batch)
        runCurrent()
        controller.editDraft("先前失败的消息")
        controller.sendDraft(); advanceTimeBy(1501); runCurrent()
        assertTrue(controller.state.value.hasRecoverableSubmissions)
        repository.submitFailure=null
        repository.sendGate=CompletableDeferred()
        repository.generationId.value="gen_a"
        repository.generationState.value=GenerationState.RUNNING
        runCurrent()
        controller.stopGeneration(); runCurrent()
        repository.generationId.value=null
        controller.retryPendingSubmissions(); runCurrent()
        val awaitingRetry=controller.state.value.generation
        repository.cancelResult.complete(CancelGenerationResult(CancelGenerationOutcome.CANCELLED)); runCurrent()
        assertEquals("The stop receipt belongs to A, not the retry waiting for its own receipt",awaitingRetry,controller.state.value.generation)
        assertNotEquals(GenerationState.CANCELLED,controller.state.value.generation)
        repository.sendGate!!.complete(Unit); runCurrent()
        controller.close()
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

    private fun question() = VerifiedConversationEvent.TimelineUpsert("question",1,1,
        TimelineMessage("msg_question","user",listOf(MessagePart.Text("问题")),1,"DELIVERED",
            ConversationId("conv_a"),clientMessageId=ClientMessageId("cm_question"),generationId="gen_a"))

    private class MemoryPersistence : WorkbenchPersistence {
        var checkpoint: WorkbenchCheckpoint? = null
        private val atoms=mutableMapOf<String,List<LocalSendAtom>>()
        override fun load()=checkpoint
        override fun save(checkpoint:WorkbenchCheckpoint) { this.checkpoint=checkpoint }
        override fun loadSendAtoms(conversationId:String)=atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId:String,atoms:List<LocalSendAtom>) { this.atoms[conversationId]=atoms }
    }

    private fun rows(controller:WorkbenchController)=(controller.state.value.timeline as Loadable.Ready).value
    private fun stream(id:String,generation:String?,text:String,state:String="STREAMING")=VerifiedConversationEvent.TimelineUpsert(
        "event_$id",2,1,TimelineMessage(id,"assistant",listOf(MessagePart.Text(text)),2,state,ConversationId("conv_a"),generationId=generation))
    private fun terminal(generation:String?,status:AgentMessageStatus)=VerifiedConversationEvent.MessageStatus(
        "terminal_$generation",3,ConversationId("conv_a"),"msg_question",ClientMessageId("cm_question"),status,2,
        if(status==AgentMessageStatus.FAILED) AgentMessageErrorCode.AGENT_UNAVAILABLE else null,generation)
    private fun TestScope.controller(repository:Repository,batches:Boolean=false,persistence:WorkbenchPersistence?=null)=WorkbenchController(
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

    private class Repository : ConversationRepository,GenerationTracker,MessageOutcomeQuery {
        override suspend fun queryMessage(conversationId:String,clientMessageId:ClientMessageId):TimelineMessage?=null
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
