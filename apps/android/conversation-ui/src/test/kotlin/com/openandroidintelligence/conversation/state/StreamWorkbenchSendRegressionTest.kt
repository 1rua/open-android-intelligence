package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamWorkbenchSendRegressionTest : WorkbenchSendFixture() {
    @Test fun streamingTimelineEventSetsIsStreamingOnEntry() = runTest {
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(
                listOf(
                    TimelineMessage(
                        id = "msg_stream",
                        sender = "assistant",
                        parts = listOf(MessagePart.Text("partial content")),
                        timestamp = 1000L,
                        state = "STREAMING",
                    ),
                ),
                null,
            )
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_created")
        advanceUntilIdle()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        val streamingEntry = entries.find { it.key == "msg_stream" }
        assertNotNull(streamingEntry)
        assertTrue(streamingEntry!!.isStreaming)
        assertEquals("partial content", streamingEntry.text)

        controller.stopGeneration()
        runCurrent()
        val updatedEntries = (controller.state.value.timeline as Loadable.Ready).value
        val cancelledEntry = updatedEntries.find { it.key == "msg_stream" }
        assertNotNull(cancelledEntry)
        assertFalse(cancelledEntry!!.isStreaming)
    }

    @Test fun streamingTimelineUpsertEventsTransitionState() = runTest {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = eventRepository(eventFlow)
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        eventFlow.emit(upsert(
            "evt_1", 1000L, 1L, "msg_stream_1", "conv_1",
            "Thinking and typing...", "STREAMING",
        ))
        advanceUntilIdle()

        var entries = (controller.state.value.timeline as Loadable.Ready).value
        var entry = entries.find { it.key == "msg_stream_1" }
        assertNotNull(entry)
        assertTrue(entry!!.isStreaming)
        assertEquals("Thinking and typing...", entry.text)
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)

        eventFlow.emit(upsert(
            "evt_2", 1010L, 2L, "msg_stream_1", "conv_1",
            "Thinking and typing... done!", "STREAMING", timestamp = 1000L,
        ))
        advanceUntilIdle()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        entry = entries.find { it.key == "msg_stream_1" }
        assertNotNull(entry)
        assertTrue(entry!!.isStreaming)
        assertEquals("Thinking and typing... done!", entry.text)
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)

        eventFlow.emit(upsert(
            "evt_3", 1020L, 3L, "msg_stream_1", "conv_1",
            "Thinking and typing... done!", "CONFIRMED", timestamp = 1000L,
        ))
        advanceUntilIdle()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        entry = entries.find { it.key == "msg_stream_1" }
        assertNotNull(entry)
        assertFalse(entry!!.isStreaming)
        assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
        coroutineContext.cancelChildren()
    }

    @Test fun openThreadResetsGenerationToIdleWhenNotStreaming() = runTest {
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun timeline(conversationId: String, page: PageRequest) = when (conversationId) {
                "thread_streaming" -> TimelinePage(
                    listOf(
                        TimelineMessage(
                            id = "msg_stream",
                            sender = "assistant",
                            parts = listOf(MessagePart.Text("working...")),
                            timestamp = 1000L,
                            state = "STREAMING",
                        ),
                    ),
                    null,
                )
                else -> TimelinePage(
                    listOf(
                        TimelineMessage(
                            id = "msg_done",
                            sender = "assistant",
                            parts = listOf(MessagePart.Text("all done")),
                            timestamp = 2000L,
                            state = "CONFIRMED",
                        ),
                    ),
                    null,
                )
            }
        }
        val controller = controller(repository)
        runCurrent()

        controller.openThread("thread_streaming")
        advanceUntilIdle()
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)

        controller.openThread("thread_finished")
        advanceUntilIdle()
        assertEquals(GenerationState.IDLE, controller.state.value.generation)
    }

    @Test fun otherConversationTimelineUpsertDoesNotPolluteActiveTimeline() = runTest {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>()
        var listConversationsCalls = 0
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest): ConversationPage {
                listConversationsCalls++
                return ConversationPage(emptyList(), null)
            }
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        controller.editDraft("hello from conv_1")
        controller.sendDraft()
        advanceUntilIdle()
        assertEquals(GenerationState.QUEUED, controller.state.value.generation)
        val initialListCalls = listConversationsCalls

        eventFlow.emit(upsert(
            "evt_other_1", 1000L, 1L, "msg_other_stream", "conv_2",
            "Other conversation delta", "STREAMING",
        ))
        advanceUntilIdle()

        val entries1 = (controller.state.value.timeline as Loadable.Ready).value
        assertNull(entries1.find { it.key == "msg_other_stream" })
        assertFalse(entries1.any { it.text.contains("Other conversation delta") })
        assertEquals(GenerationState.QUEUED, controller.state.value.generation)
        assertTrue(listConversationsCalls > initialListCalls)

        val beforeConfirmedCalls = listConversationsCalls
        eventFlow.emit(upsert(
            "evt_other_2", 2000L, 2L, "msg_other_stream", "conv_2",
            "Other conversation complete", "CONFIRMED",
        ))
        advanceUntilIdle()

        val entries2 = (controller.state.value.timeline as Loadable.Ready).value
        assertNull(entries2.find { it.key == "msg_other_stream" })
        assertEquals(GenerationState.QUEUED, controller.state.value.generation)
        assertTrue(listConversationsCalls > beforeConfirmedCalls)
        coroutineContext.cancelChildren()
    }

    @Test fun activeConversationTimelineUpsertUpdatesImmediately() = runTest {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = eventRepository(eventFlow)
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        eventFlow.emit(upsert(
            "evt_act_1", 1000L, 1L, "msg_act_stream", "conv_1",
            "streaming message", "STREAMING",
        ))
        advanceUntilIdle()

        var entries = (controller.state.value.timeline as Loadable.Ready).value
        var entry = entries.find { it.key == "msg_act_stream" }
        assertNotNull(entry)
        assertTrue(entry!!.isStreaming)
        assertEquals("streaming message", entry.text)
        assertEquals(GenerationState.RUNNING, controller.state.value.generation)

        eventFlow.emit(upsert(
            "evt_act_2", 1050L, 2L, "msg_act_stream", "conv_1",
            "streaming message finalized", "CONFIRMED", timestamp = 1000L,
        ))
        advanceUntilIdle()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        entry = entries.find { it.key == "msg_act_stream" }
        assertNotNull(entry)
        assertFalse(entry!!.isStreaming)
        assertEquals("streaming message finalized", entry.text)
        assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
        coroutineContext.cancelChildren()
    }

    @Test fun observeThreadEventsRetriesOnException() = runTest {
        var attempts = 0
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = kotlinx.coroutines.flow.flow {
                attempts++
                if (attempts == 1) {
                    throw java.io.IOException("connection dropped")
                }
                emitAll(eventFlow)
            }
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()

        assertEquals(1, attempts)
        assertTrue(controller.state.value.notice.orEmpty().contains("EVENTS_FAILED"))

        advanceTimeBy(1001L)
        runCurrent()
        assertEquals(2, attempts)

        eventFlow.emit(upsert(
            "evt_reconnected", 2000L, 1L, "msg_after_reconnect", "conv_1",
            "reconnected ok", "CONFIRMED",
        ))
        advanceUntilIdle()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertNotNull(entries.find { it.key == "msg_after_reconnect" })
        coroutineContext.cancelChildren()
    }

    @Test fun outOfOrderTimelineUpsertLowerRevisionDoesNotOverwrite() = runTest {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = eventRepository(eventFlow)
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        eventFlow.emit(upsert(
            "evt_2", 2000L, 2L, "msg_1", "conv_1",
            "final completed text", "CONFIRMED",
        ))
        advanceUntilIdle()

        var entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("final completed text", entries.find { it.key == "msg_1" }?.text)

        eventFlow.emit(upsert(
            "evt_1", 1000L, 1L, "msg_1", "conv_1",
            "stale delta text", "STREAMING",
        ))
        advanceUntilIdle()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals("final completed text", entries.find { it.key == "msg_1" }?.text)
        coroutineContext.cancelChildren()
    }

    @Test fun unownedEventWithoutConversationIdIsIntercepted() = runTest {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = eventFlow
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(
                listOf(
                    TimelineMessage(
                        id = "msg_1",
                        sender = "assistant",
                        parts = listOf(MessagePart.Text("original")),
                        timestamp = 1000L,
                        conversationId = ConversationId("conv_1"),
                    )
                ),
                null,
            )
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        advanceUntilIdle()

        var entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(1, entries.size)

        eventFlow.emit(VerifiedConversationEvent.TimelineTombstoned("evt_tomb_unowned", 2000L, "msg_1", 1L, null))
        advanceUntilIdle()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(1, entries.size)
        assertEquals("msg_1", entries.first().key)

        eventFlow.emit(VerifiedConversationEvent.TimelineTombstoned("evt_tomb_owned", 2000L, "msg_1", 2L, ConversationId("conv_1")))
        advanceUntilIdle()

        entries = (controller.state.value.timeline as Loadable.Ready).value
        assertTrue(entries.isEmpty())
        coroutineContext.cancelChildren()
    }

    @Test fun switchingThreadsCancelsPreviousTimelineJob() = runTest {
        var conv1Loaded = false
        val repository = object : RecordingRepository() {
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
                if (conversationId == "conv_slow") {
                    delay(5000L)
                    conv1Loaded = true
                    return TimelinePage(
                        listOf(TimelineMessage("msg_slow", "assistant", listOf(MessagePart.Text("slow")), 100L)),
                        null,
                    )
                }
                return TimelinePage(
                    listOf(TimelineMessage("msg_fast", "assistant", listOf(MessagePart.Text("fast")), 200L)),
                    null,
                )
            }
        }
        val controller = controller(repository)
        runCurrent()

        controller.openThread("conv_slow")
        runCurrent()

        controller.openThread("conv_fast")
        advanceUntilIdle()

        assertEquals("conv_fast", controller.state.value.activeThreadId)
        val entries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(1, entries.size)
        assertEquals("msg_fast", entries.first().key)
        assertFalse(conv1Loaded)
        coroutineContext.cancelChildren()
    }

    @Test fun switchingThreadsKeepsASingleEventSubscription() = runTest {
        var subscriptions = 0
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope): kotlinx.coroutines.flow.Flow<VerifiedConversationEvent> {
                subscriptions++
                return events
            }
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()
        controller.openThread("conv_2")
        runCurrent()
        controller.openThread("conv_3")
        runCurrent()

        assertEquals(
            "事件流是账号级的：切换会话反复重建订阅会让新旧订阅重叠，同一事件将被处理两次",
            1,
            subscriptions,
        )
        controller.cancel()
    }

    @Test fun aReplayedEventIdIsAppliedOnlyOnce() = runTest {
        var timelineReads = 0
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
                timelineReads++
                return TimelinePage(emptyList(), null)
            }
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_1")
        runCurrent()
        val readsAfterOpen = timelineReads

        val invalidated = VerifiedConversationEvent.SnapshotInvalidated(
            eventId = "evt_snapshot_replayed",
            occurredAt = 1000L,
            snapshotRevision = 1L,
            conversationId = ConversationId("conv_1"),
        )
        // 重连或重新订阅时，Gateway 会重放同一帧：只能生效一次
        events.emit(invalidated)
        runCurrent()
        events.emit(invalidated)
        runCurrent()

        assertEquals("重放同一条事件只允许生效一次", 1, timelineReads - readsAfterOpen)
        controller.cancel()
    }
}
