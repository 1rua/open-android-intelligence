package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchStopAcknowledgementTest {
    @Test fun `中断受理后保留正在停止且只发送一次直到同轮结束`() = runTest {
        val receipt = CompletableDeferred<CancelGenerationResult>()
        val host = WorkbenchGenerationHost().apply { cancelReply = receipt }
        val controller = openGenerationWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            controller.stopGeneration()
            runCurrent()
            receipt.complete(CancelGenerationResult(CancelGenerationOutcome.REQUESTED))
            runCurrent()

            assertEquals(GenerationState.CANCEL_REQUESTED, controller.state.value.generation)
            assertNull(controller.state.value.notice)
            controller.stopGeneration()
            runCurrent()
            assertEquals(listOf("turn-a"), host.cancellations)
            host.setGeneration("turn-a", GenerationState.CANCELLED)
            runCurrent()

            assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
            assertNull(controller.state.value.notice)
        } finally {
            controller.close()
        }
    }

    @Test fun `自然完成先于中断回执时保持已完成且没有提示`() = runTest {
        val receipt = CompletableDeferred<CancelGenerationResult>()
        val host = WorkbenchGenerationHost().apply { cancelReply = receipt }
        val controller = openGenerationWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            controller.stopGeneration()
            runCurrent()
            host.setGeneration("turn-a", GenerationState.COMPLETED)
            runCurrent()
            receipt.complete(CancelGenerationResult(CancelGenerationOutcome.REQUESTED))
            runCurrent()

            assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
            assertNull(controller.state.value.notice)
        } finally {
            controller.close()
        }
    }

    @Test fun `远端失败先于停止回执时立即结束等待`() = runTest {
        val receipt = CompletableDeferred<CancelGenerationResult>()
        val host = WorkbenchGenerationHost().apply { cancelReply = receipt }
        val controller = openGenerationWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            controller.stopGeneration()
            runCurrent()
            host.setGeneration("turn-a", GenerationState.FAILED)
            runCurrent()

            assertEquals(GenerationState.FAILED, controller.state.value.generation)
            receipt.complete(CancelGenerationResult(CancelGenerationOutcome.REQUESTED))
            runCurrent()
            assertEquals(GenerationState.FAILED, controller.state.value.generation)
        } finally {
            controller.close()
        }
    }

    @Test fun `受理后断连时退出停止等待且重连后仍认可同轮终态`() = runTest {
        val receipt = CompletableDeferred<CancelGenerationResult>()
        val host = WorkbenchGenerationHost().apply { cancelReply = receipt }
        val controller = openGenerationWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            controller.stopGeneration()
            runCurrent()
            receipt.complete(CancelGenerationResult(CancelGenerationOutcome.REQUESTED))
            runCurrent()
            controller.setRemoteConversationOnline(false)
            host.setGeneration(null, GenerationState.IDLE, conversationId = null)
            runCurrent()

            assertEquals(GenerationState.OUTCOME_UNKNOWN, controller.state.value.generation)
            assertNull(controller.state.value.notice)
            controller.setRemoteConversationOnline(true)
            host.setGeneration("turn-a", GenerationState.CANCELLED)
            runCurrent()
            assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        } finally {
            controller.close()
        }
    }

    @Test fun `回执前收到同会话已确认空闲时停止状态收敛`() = runTest {
        val receipt = CompletableDeferred<CancelGenerationResult>()
        val host = WorkbenchGenerationHost().apply { cancelReply = receipt }
        val controller = openGenerationWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            controller.stopGeneration()
            runCurrent()
            host.setGeneration(null, GenerationState.IDLE, idleConfirmed = true)
            runCurrent()
            receipt.complete(CancelGenerationResult(CancelGenerationOutcome.REQUESTED))
            runCurrent()

            assertEquals(GenerationState.IDLE, controller.state.value.generation)
            assertNull(controller.state.value.notice)
        } finally {
            controller.close()
        }
    }
}
