package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchCancellationTest : WorkbenchGenerationLifecycleFixture() {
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
}
