package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectionWorkbenchSendRegressionTest : WorkbenchSendFixture() {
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
            verifyRetractions(controller, events, assistant, echo, original) { snapshot = it }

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

    private suspend fun TestScope.verifyRetractions(
        controller: WorkbenchController, events: MutableSharedFlow<VerifiedConversationEvent>, assistant: TimelineMessage,
        echo: TimelineMessage, original: String, restore: (TimelinePage) -> Unit,
    ) {
        fun userRow() = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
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
        restore(TimelinePage(emptyList(), null, projectionRetractions = mapOf(assistant.id to 11L, echo.id to 11L)))
        controller.retryTimeline()
        runCurrent()
        assertFalse(assistantVisible())
        assertEquals(original, userRow().text)

        // 镜像为新连接分配更高的修订，后续事件仍按同一序列比较。
        val reconnected = assistant.copy(contentRevision = 200L)
        restore(TimelinePage(listOf(reconnected), null))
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
    }

    @Test fun streamingWithTempIdFollowedByConfirmedWithPermanentIdDoesNotDuplicate() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = eventRepository(events)
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()

        events.emit(upsert(
            "evt_1", 1000L, 1L, "stream_temp_123", "conv_1",
            "你好！我是智能助手。", "STREAMING",
        ))
        runCurrent()

        var entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("流式阶段应只有1条消息", 1, entries.size)
        assertTrue(entries.first().isStreaming)
        assertEquals("stream_temp_123", entries.first().key)

        events.emit(upsert(
            "evt_2", 1020L, 2L, "msg_confirmed_456", "conv_1",
            "你好！我是智能助手。", "CONFIRMED", timestamp = 1000L,
        ))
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
        val events = MutableSharedFlow<VerifiedConversationEvent>()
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

        events.emit(upsert(
            "evt_stream", 1000L, 1L, "stream_worker_chunk", "conv_race",
            "执行结果如下：", "STREAMING",
        ))
        runCurrent()

        controller.retryTimeline()
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("接口补偿与流式事件并发时，必须合并去重，只保留1条回复", 1, entries.size)
        assertEquals("msg_server_1", entries.first().key)
        assertEquals("执行结果如下：成功", entries.first().text)
        assertFalse(entries.first().isStreaming)
        controller.cancel()
    }

    @Test fun delayedStreamingChunkDoesNotReintroduceDuplicateAfterConfirmedReply() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = eventRepository(events)
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_delayed")
        runCurrent()

        events.emit(upsert(
            "evt_conf", 1010L, 10L, "msg_final", "conv_delayed",
            "完整处理结果", "CONFIRMED", timestamp = 1000L,
        ))
        runCurrent()

        events.emit(upsert(
            "evt_delayed_chunk", 1005L, 5L, "stream_chunk_delayed", "conv_delayed",
            "完整", "STREAMING", timestamp = 1000L,
        ))
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("迟到的流式分块不得重新插入已经确认的消息前，保持唯一回复", 1, entries.size)
        assertEquals("msg_final", entries.first().key)
        assertEquals("完整处理结果", entries.first().text)
        assertFalse(entries.first().isStreaming)
        controller.cancel()
    }

    @Test fun confirmedEventFollowedByReloadWithDifferentIdDoesNotDuplicateReply() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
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

        events.emit(upsert(
            "evt_transport_1", 1000L, 1L, "msg_transport_ephemeral_id", "conv_dup_test",
            "你好！有什么我可以帮你的？", "CONFIRMED",
        ))
        runCurrent()

        controller.retryTimeline()
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("即使服务端事件与历史拉取的 confirmed 消息 ID 不同，内容相同也绝不能在界面双倍渲染", 1, entries.size)
        assertEquals("你好！有什么我可以帮你的？", entries.first().text)
        controller.cancel()
    }

    @Test fun streamingReplyAfterToolExecutionConfirmedMessageIsPreserved() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = eventRepository(events)
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_tool")
        runCurrent()

        events.emit(upsert(
            "evt_tool", 1000L, 1L, "msg_tool_step", "conv_tool",
            "正在查询天气信息...", "CONFIRMED",
        ))
        runCurrent()

        events.emit(upsert(
            "evt_final_stream", 1005L, 2L, "stream_final_reply", "conv_tool",
            "今天北京晴天，气温20度。", "STREAMING",
        ))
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
}
