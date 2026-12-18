package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FollowUpWorkbenchSendRegressionTest : WorkbenchSendFixture() {
    @Test fun sendingConsecutiveMessagesDuringReplyKeepsCurrentGenerationAndDebouncesThem() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = BatchRepository(events)
        val batches = repository.batches
        val controller = batchedController(repository)
        runCurrent()
        controller.openThread("conv_running")
        runCurrent()
        events.emit(upsert(
            "evt_active_generation", 1L, 1L, "msg_active_generation", "conv_running",
            "仍在生成的回复", "STREAMING", generation = "gen_current",
        ))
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
        assertEquals(0, repository.cancellations)
        controller.cancel()
    }

    private class BatchRepository(private val events: MutableSharedFlow<VerifiedConversationEvent>) : RecordingRepository() {
        val batches = mutableListOf<MessageBatch>()
        var cancellations = 0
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
        events.emit(upsert(
            "evt_failed_batch_active", 1L, 1L, "msg_failed_batch_active", "conv_failed_follow_up",
            "仍在回答", "STREAMING", generation = "gen_failed_batch_old",
        ))
        runCurrent()
        controller.editDraft("后续消息")
        controller.sendDraft()
        advanceTimeBy(1_500L)
        runCurrent()

        assertTrue(controller.state.value.notice.orEmpty().startsWith("SEND_FAILED:"))
        assertEquals("后续批次失败不能把仍在工作的旧 generation 置为 IDLE", GenerationState.RUNNING, controller.state.value.generation)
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

        controller.stopGeneration()
        runCurrent()
        assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        assertEquals(UiR.string.conv_composer_generation_cancelled.toString(), controller.state.value.notice)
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

        advanceTimeBy(20_000L)
        runCurrent()
        assertTrue("超时后应当重新拉取时间线补偿", repository.timelineCalls > beforeSend)

        advanceTimeBy(100_000L)
        runCurrent()
        assertTrue(
            "始终无回复必须明确提示，实际: ${controller.state.value.notice}",
            controller.state.value.notice.orEmpty().contains("REPLY_TIMEOUT"),
        )
        controller.cancel()
    }

    @Test fun anArrivingAssistantMessageDisarmsTheWatchdog() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = eventRepository(events)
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

        events.emit(upsert(
            "evt_1", 0L, 0L, "msg_assistant", "conv_a",
            "正在处理", "STREAMING", timestamp = System.currentTimeMillis() + 1_000L,
        ))
        runCurrent()

        advanceTimeBy(120_000L)
        runCurrent()
        assertNull("已经收到回复就不该再报超时", controller.state.value.notice)
        controller.cancel()
    }

    @Test fun olderGenerationEventsDoNotDisarmTheFollowUpWatchdog() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = WatchdogRepository(events)
        val controller = batchedController(
            repository,
            WorkbenchController.ReplyTimeouts(firstReplyMillis = 20_000L, giveUpMillis = 120_000L),
        )
        runCurrent()
        controller.openThread("conv_watchdog_follow_up")
        runCurrent()
        val timelineCallsBeforeSend = repository.timelineCalls
        events.emit(upsert(
            "evt_watchdog_old_stream_before_follow_up", 1L, 1L, "msg_watchdog_old_stream", "conv_watchdog_follow_up",
            "旧轮次仍在输出", "STREAMING", generation = "gen_watchdog_old",
        ))
        runCurrent()
        controller.editDraft("新的后续消息")
        controller.sendDraft()
        advanceTimeBy(1_500L)
        runCurrent()

        val laterTimestamp = System.currentTimeMillis() + 10_000L
        events.emit(upsert(
            "evt_watchdog_old_stream_late", laterTimestamp, 2L, "msg_watchdog_old_stream", "conv_watchdog_follow_up",
            "旧轮次的迟到片段", "STREAMING", generation = "gen_watchdog_old",
        ))
        runCurrent()
        events.emit(upsert(
            "evt_watchdog_old_confirmed_late", laterTimestamp + 1L, 3L, "msg_watchdog_old_confirmed", "conv_watchdog_follow_up",
            "旧轮次的确认消息", "CONFIRMED", generation = "gen_watchdog_old",
        ))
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

    private class WatchdogRepository(private val events: MutableSharedFlow<VerifiedConversationEvent>) : RecordingRepository() {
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

    @Test fun reloadTimelinePullingConfirmedReplyDisarmsWatchdog() = runTest {
        var replyReady = false
        val repository = replyRepository { replyReady }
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

        replyReady = true

        advanceTimeBy(20_000L)
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(2, entries.size) // 一条提问和一条回复
        assertEquals("补偿拉取成功获取回复", entries.last().text)

        advanceTimeBy(100_000L)
        runCurrent()

        assertNull("reloadTimeline 既然已拉取到确认回复，看门狗必须解除，不得报超时", controller.state.value.notice)
        controller.cancel()
    }

    private fun replyRepository(ready: () -> Boolean) = object : RecordingRepository() {
        override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
            return if (ready()) {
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
}
