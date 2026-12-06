package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.composer.UnifiedComposerPrimaryMode
import com.openandroidintelligence.conversation.composer.resolveUnifiedPrimaryActionMode
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchGenerationConvergenceTest {
    @Test fun `停止先于界面收到空闲快照时恢复输入且不发送取消`() = runTest {
        val host = Host()
        val controller = openWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            assertEquals(UnifiedComposerPrimaryMode.STOP, controller.primaryAction())
            // 快照已清除活动轮次，界面还未从同一次更新中收敛。
            host.setGeneration(null, GenerationState.IDLE, idleConfirmed = true)
            controller.stopGeneration()
            runCurrent()

            assertEquals(GenerationState.IDLE, controller.state.value.generation)
            assertEquals(UnifiedComposerPrimaryMode.VOICE, controller.primaryAction())
            assertTrue(host.cancellations.isEmpty())
            assertNull(controller.state.value.notice)
        } finally {
            controller.close()
        }
    }

    @Test fun `停止遇到尚未核实的空闲状态时主动对账且不误发取消`() = runTest {
        val host = Host()
        val controller = openWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            host.setGeneration(null, GenerationState.IDLE)
            runCurrent()
            assertEquals(UnifiedComposerPrimaryMode.STOP, controller.primaryAction())

            host.onTimelineRead = { host.setGeneration(null, GenerationState.IDLE, idleConfirmed = true) }
            controller.stopGeneration()
            runCurrent()

            assertEquals(GenerationState.IDLE, controller.state.value.generation)
            assertEquals(UnifiedComposerPrimaryMode.VOICE, controller.primaryAction())
            assertTrue(host.cancellations.isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test fun `新轮正文先于运行快照时旧空闲快照不会拦掉新轮停止`() = runTest {
        val host = Host()
        val controller = openWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            host.setGeneration(null, GenerationState.IDLE, idleConfirmed = true)
            runCurrent()
            assertEquals(GenerationState.IDLE, controller.state.value.generation)

            val incoming = reply("新轮先到的正文", "STREAMING", 4L, id = "early-turn-b")
            host.emit(incoming.copy(message = incoming.message.copy(generationId = "turn-b")))
            runCurrent()
            assertEquals(GenerationState.IDLE, controller.state.value.generation)
            assertTrue((controller.state.value.timeline as Loadable.Ready).value.any { it.text == "新轮先到的正文" })
            controller.stopGeneration()
            runCurrent()
            assertTrue(host.cancellations.isEmpty())

            host.setGeneration("turn-b", GenerationState.RUNNING)
            runCurrent()
            assertEquals(UnifiedComposerPrimaryMode.STOP, controller.primaryAction())
            controller.stopGeneration()
            runCurrent()
            assertEquals(listOf("turn-b"), host.cancellations)
        } finally {
            controller.close()
        }
    }

    @Test fun `工具完成不结束轮次且等待持久化时清除活动身份不丢失最终回执`() = runTest {
        val host = Host()
        val controller = openWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            host.emit(reply("说明", "STREAMING", 2L))
            host.emit(reply("说明", "CONFIRMED", 3L))
            host.emit(steps())
            runCurrent()
            assertEquals(UnifiedComposerPrimaryMode.STOP, controller.primaryAction())

            host.emit(reply("最终回复", "CONFIRMED", 4L, id = "answer"))
            runCurrent()
            val commit = CompletableDeferred<Unit>()
            host.commit = commit
            host.setGeneration("turn-a", GenerationState.COMPLETED)
            runCurrent()
            assertEquals(GenerationState.RUNNING, controller.state.value.generation)

            host.setGeneration(null, GenerationState.IDLE, idleConfirmed = true)
            commit.complete(Unit)
            runCurrent()
            host.emit(reply("迟到的分片", "STREAMING", 5L, id = "late"))
            runCurrent()

            assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
            assertEquals(UnifiedComposerPrimaryMode.VOICE, controller.primaryAction())
            val rows = (controller.state.value.timeline as Loadable.Ready).value
            assertTrue(rows.any { it.text == "最终回复" && !it.isStreaming })
            assertTrue(rows.none { it.isStreaming })
        } finally {
            controller.close()
        }
    }

    @Test fun `恢复读到当前轮的终态回执后旧流式历史不能重新显示停止`() = runTest {
        val host = Host()
        val controller = openWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            host.emit(reply("部分回复", "STREAMING", 2L))
            runCurrent()
            host.setGeneration("turn-a", GenerationState.OUTCOME_UNKNOWN)
            runCurrent()
            host.timeline = listOf(
                TimelineMessage("question", "user", emptyList(), 1L, "COMPLETED", thread,
                    clientMessageId = ClientMessageId("client-a"), generationId = "turn-a"),
                reply("部分回复", "STREAMING", 2L).message,
                reply("最终回复", "CONFIRMED", 3L, id = "answer").message,
            )
            host.setGeneration(null, GenerationState.IDLE, idleConfirmed = true)
            host.emit(VerifiedConversationEvent.SnapshotInvalidated("recover", 4, 4, thread))
            runCurrent()

            assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
            assertEquals(UnifiedComposerPrimaryMode.VOICE, controller.primaryAction())
            assertTrue((controller.state.value.timeline as Loadable.Ready).value.none { it.isStreaming })
        } finally {
            controller.close()
        }
    }

    @Test fun `停止不能把等待首个轮次身份的新请求当作旧轮次取消`() = runTest {
        val host = Host()
        val controller = openWorkbench(host)
        try {
            controller.editDraft("刚发送的问题")
            controller.sendDraft()
            runCurrent()
            assertEquals(GenerationState.QUEUED, controller.state.value.generation)
            controller.stopGeneration()
            runCurrent()
            assertEquals(GenerationState.QUEUED, controller.state.value.generation)
            assertTrue(host.cancellations.isEmpty())
            assertNull(controller.state.value.notice)
        } finally {
            controller.close()
        }
    }

    @Test fun `取消请求目标已消失且同会话空闲时恢复输入`() = runTest {
        val host = Host()
        val cancel = CompletableDeferred<CancelGenerationResult>()
        host.cancelReply = cancel
        val controller = openWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            controller.stopGeneration()
            runCurrent()
            assertEquals(GenerationState.CANCEL_REQUESTED, controller.state.value.generation)
            assertEquals(listOf("turn-a"), host.cancellations)

            host.setGeneration(null, GenerationState.IDLE, idleConfirmed = true)
            runCurrent()
            assertEquals(GenerationState.CANCEL_REQUESTED, controller.state.value.generation)
            cancel.completeExceptionally(IllegalStateException("STALE_GENERATION"))
            runCurrent()

            assertEquals(GenerationState.IDLE, controller.state.value.generation)
            assertEquals(UnifiedComposerPrimaryMode.VOICE, controller.primaryAction())
            assertNull(controller.state.value.notice)
        } finally {
            controller.close()
        }
    }

    @Test fun `停止受理回执不含终态时立即读取宿主状态恢复发送`() = runTest {
        val host = Host()
        val cancel = CompletableDeferred<CancelGenerationResult>()
        host.cancelReply = cancel
        val controller = openWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            controller.stopGeneration()
            runCurrent()
            assertEquals(GenerationState.CANCEL_REQUESTED, controller.state.value.generation)

            val reading = CompletableDeferred<Unit>()
            val history = CompletableDeferred<Unit>()
            host.onTimelineRead = {
                reading.complete(Unit)
                history.await()
                host.setGeneration(null, GenerationState.IDLE, idleConfirmed = true)
            }
            cancel.complete(CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN))
            runCurrent()
            assertTrue(reading.isCompleted)
            assertEquals(GenerationState.OUTCOME_UNKNOWN, controller.state.value.generation)
            host.emit(reply("迟到的同轮分片", "STREAMING", 4L))
            runCurrent()
            assertEquals(GenerationState.OUTCOME_UNKNOWN, controller.state.value.generation)

            history.complete(Unit)
            runCurrent()
            assertEquals(listOf("turn-a"), host.cancellations)
            assertEquals(GenerationState.IDLE, controller.state.value.generation)
            host.emit(reply("确认空闲后迟到的旧轮分片", "STREAMING", 5L, id = "old-after-idle"))
            runCurrent()
            assertEquals(GenerationState.IDLE, controller.state.value.generation)
            controller.editDraft("下一条消息")
            assertEquals(UnifiedComposerPrimaryMode.SEND, controller.primaryAction())
            host.setGeneration("turn-b", GenerationState.RUNNING)
            runCurrent()
            assertEquals("turn-b", controller.state.value.generationSnapshot?.generationId)
            assertEquals(UnifiedComposerPrimaryMode.STOP, controller.primaryAction())
        } finally {
            controller.close()
        }
    }

    @Test fun `失去连接后的空快照和工具输出不替代未知结果`() = runTest {
        val host = Host()
        val controller = openWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            host.setGeneration("turn-a", GenerationState.OUTCOME_UNKNOWN)
            runCurrent()
            controller.setRemoteConversationOnline(false)
            host.setGeneration(null, GenerationState.IDLE, idleConfirmed = true)
            runCurrent()
            assertEquals(GenerationState.OUTCOME_UNKNOWN, controller.state.value.generation)

            host.timeline = listOf(reply("工具运行说明", "CONFIRMED", 3L).message)
            controller.setRemoteConversationOnline(true)
            host.emit(VerifiedConversationEvent.SnapshotInvalidated("reconnect", 4, 4, thread))
            runCurrent()

            assertEquals(GenerationState.OUTCOME_UNKNOWN, controller.state.value.generation)
            assertTrue(host.cancellations.isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test fun `取消回执在仓储解绑后到达且重连不需要用户消息终态`() = runTest {
        val host = Host()
        val cancel = CompletableDeferred<CancelGenerationResult>()
        host.cancelReply = cancel
        val controller = openWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            host.emit(reply("部分回复", "STREAMING", 2L))
            runCurrent()
            controller.stopGeneration()
            runCurrent()
            assertEquals(GenerationState.CANCEL_REQUESTED, controller.state.value.generation)

            controller.setRemoteConversationOnline(false)
            host.setGeneration(null, GenerationState.IDLE, conversationId = null)
            runCurrent()
            cancel.completeExceptionally(java.io.IOException("CANCEL_REPLY_NOT_RECEIVED"))
            runCurrent()
            val unknownNotice = UiR.string.conv_state_outcome_unknown.toString()
            assertEquals(GenerationState.OUTCOME_UNKNOWN, controller.state.value.generation)
            assertEquals(unknownNotice, controller.state.value.notice)

            host.timeline = listOf(reply("最终回复", "CONFIRMED", 3L, id = "answer").message)
            host.setGeneration(null, GenerationState.IDLE, idleConfirmed = true)
            runCurrent()
            assertEquals(GenerationState.OUTCOME_UNKNOWN, controller.state.value.generation)
            controller.setRemoteConversationOnline(true)
            controller.onForegrounded()
            runCurrent()

            assertEquals(GenerationState.IDLE, controller.state.value.generation)
            controller.editDraft("下一条消息")
            assertEquals(UnifiedComposerPrimaryMode.SEND, controller.primaryAction())
            assertEquals(unknownNotice, controller.state.value.notice)
            assertTrue((controller.state.value.timeline as Loadable.Ready).value.any { it.text == "最终回复" })
            assertEquals(listOf("turn-a"), host.cancellations)
        } finally {
            controller.close()
        }
    }

    @Test fun `等待终态落盘时切换到新轮次不回写旧终态`() = runTest {
        val host = Host()
        val controller = openWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            val commit = CompletableDeferred<Unit>()
            host.commit = commit
            host.setGeneration("turn-a", GenerationState.COMPLETED)
            runCurrent()

            host.setGeneration("turn-b", GenerationState.RUNNING)
            commit.complete(Unit)
            runCurrent()

            assertEquals(GenerationState.RUNNING, controller.state.value.generation)
            assertEquals("turn-b", controller.state.value.generationId)
            assertEquals(UnifiedComposerPrimaryMode.STOP, controller.primaryAction())
        } finally {
            controller.close()
        }
    }

    @Test fun `重连的默认空闲快照保留停止结果未知直到收到真实轮次`() = runTest {
        val host = Host()
        val cancel = CompletableDeferred<CancelGenerationResult>()
        host.cancelReply = cancel
        val controller = openWorkbench(host)
        try {
            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            controller.stopGeneration()
            runCurrent()
            controller.setRemoteConversationOnline(false)
            host.setGeneration(null, GenerationState.IDLE, conversationId = null)
            runCurrent()
            cancel.complete(CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN))
            runCurrent()

            controller.setRemoteConversationOnline(true)
            host.setGeneration(null, GenerationState.IDLE)
            controller.onForegrounded()
            controller.stopGeneration()
            runCurrent()
            assertEquals(GenerationState.OUTCOME_UNKNOWN, controller.state.value.generation)
            assertEquals(listOf("turn-a"), host.cancellations)

            host.setGeneration("turn-a", GenerationState.RUNNING)
            runCurrent()
            assertEquals(GenerationState.RUNNING, controller.state.value.generation)
            assertEquals(UnifiedComposerPrimaryMode.STOP, controller.primaryAction())
            host.setGeneration("turn-a", GenerationState.COMPLETED)
            runCurrent()
            assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
            assertEquals(UnifiedComposerPrimaryMode.VOICE, controller.primaryAction())
        } finally {
            controller.close()
        }
    }

    @Test fun `停止异常使用本地资源且隐藏任意宿主详情`() = runTest {
        val rawDetails = "RAW_CANCEL_DETAIL:UNEXPECTED_HOST_TEXT"
        val cases = listOf(
            Result.success(CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED, rawDetails)) to
                UiR.string.conv_composer_generation_stop_unsupported,
            Result.success(CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN, rawDetails)) to
                UiR.string.conv_state_outcome_unknown,
            Result.failure<CancelGenerationResult>(IllegalArgumentException(rawDetails)) to UiR.string.conv_state_outcome_unknown,
            Result.success(CancelGenerationResult(CancelGenerationOutcome.CANCELLED, rawDetails)) to
                UiR.string.conv_composer_generation_cancelled,
        )
        for ((result, resource) in cases) {
            val host = Host()
            val reply = CompletableDeferred<CancelGenerationResult>()
            host.cancelReply = reply
            val controller = openWorkbench(host)
            try {
                host.setGeneration("turn-a", GenerationState.RUNNING)
                runCurrent()
                controller.stopGeneration()
                runCurrent()
                result.fold(reply::complete, reply::completeExceptionally)
                runCurrent()

                assertEquals(listOf(resource), host.stopNoticeResources)
                assertEquals(resource.toString(), controller.state.value.notice)
            } finally {
                controller.close()
            }
        }
    }

    private fun WorkbenchController.primaryAction() = resolveUnifiedPrimaryActionMode(
        state.value.generation, hasPendingInput = state.value.draft.isNotBlank(), supportsBusyDelivery = false,
    )

    private fun TestScope.openWorkbench(host: Host) = WorkbenchController(
        workbenchTestScope(), host,
        object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        { ConversationScope("profile", "gateway", "account", "install") },
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    ).also { controller ->
        controller.stopNoticeText = host::resolveStopNotice
        runCurrent()
        controller.openThread(thread.value)
        runCurrent()
    }

    private fun reply(text: String, state: String, revision: Long, id: String = "progress") =
        VerifiedConversationEvent.TimelineUpsert("event-$revision", revision, revision,
            TimelineMessage(id, "assistant", listOf(MessagePart.Text(text)), revision, state, thread,
                contentRevision = revision, generationId = "turn-a"))

    private fun steps() = VerifiedConversationEvent.ExecutionStepsUpdated("steps", 3, thread, "turn-a", 2,
        listOf(NativeExecutionStep("step", "tool-result", "read", "{}", output = "data",
            status = NativeExecutionStatus.COMPLETED, revision = 2)))

    private class Host : ConversationRepository, GenerationTracker, EventCommitBarrier {
        private val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 16)
        override val generationId = MutableStateFlow<String?>(null)
        override val generationSnapshot = MutableStateFlow(GenerationSnapshot(null, GenerationState.IDLE, thread.value))
        var timeline = emptyList<TimelineMessage>()
        var onTimelineRead: (suspend () -> Unit)? = null
        var commit: CompletableDeferred<Unit>? = null
        var cancelReply: CompletableDeferred<CancelGenerationResult>? = null
        val cancellations = mutableListOf<String>()
        val stopNoticeResources = mutableListOf<Int>()

        fun setGeneration(
            id: String?, state: GenerationState, conversationId: String? = thread.value, idleConfirmed: Boolean = false,
        ) {
            generationId.value = id
            generationSnapshot.value = GenerationSnapshot(id, state, conversationId, idleConfirmed = idleConfirmed)
        }

        fun resolveStopNotice(resource: Int): String {
            stopNoticeResources += resource
            return resource.toString()
        }

        suspend fun emit(event: VerifiedConversationEvent) = events.emit(event)
        override suspend fun awaitPendingEventCommits() { commit?.await() }
        override fun observeEvents(scope: ConversationScope) = events
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
            ConversationPage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            Conversation(thread, "", 0)
        override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
            onTimelineRead?.invoke()
            return TimelinePage(timeline, null)
        }
        override suspend fun submitMessage(message: OutgoingMessage) =
            MessageAcceptance(message.clientMessageId.value, message.clientMessageId.value, authoritative = false)
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("UNEXPECTED_BATCH")
        override suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult {
            cancellations += generationId
            return cancelReply?.await() ?: CancelGenerationResult(CancelGenerationOutcome.CANCELLED)
        }
    }

    companion object {
        private val thread = ConversationId("conv-a")
    }
}
