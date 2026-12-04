package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.WorkbenchLocalFirstTest.Host
import com.openandroidintelligence.conversation.state.WorkbenchLocalFirstTest.MemoryStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchIncompleteHistoryStreamingTest {
    @Test fun `部分历史回退后只有新轮回复保持流式直到取消`() = runTest {
        val old = reply("old", "old-turn", "缓存里的旧回复", 1)
        val live = reply("live", "live-turn", "本轮实时回复", 2)
        val store = MemoryStore(null).apply {
            cachedTimelines[thread.value] = TimelinePage(listOf(old), null, hasCompleteHistory = false)
        }
        val host = Host().apply { historyFailure = "REMOTE_HISTORY_NOT_RETURNED" }
        val controller = WorkbenchController(backgroundScope, host, catalog,
            { ConversationScope("profile", "gateway", "account", "install") }, restoreLastThread = false,
            persistence = store, persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            controller.openThread(thread.value)
            runCurrent()
            assertEquals("local", controller.state.value.timelineDataSource)
            assertEquals(mapOf(old.text() to false), streamingFlags(controller))

            host.events.emit(VerifiedConversationEvent.TimelineUpsert("live-reply", 2, 1, live, StreamPresentationOrigin.LIVE))
            runCurrent()
            assertEquals(GenerationState.RUNNING, controller.state.value.generation)
            val expected = mapOf(old.text() to false, live.text() to true)
            assertEquals(expected, streamingFlags(controller))

            controller.retryTimeline()
            runCurrent()
            assertEquals("HISTORY_SYNC_FAILED:REMOTE_HISTORY_NOT_RETURNED", controller.state.value.notice)
            assertEquals(expected, streamingFlags(controller))

            host.events.emit(VerifiedConversationEvent.GenerationCancelled("cancel-live", 3, "live-turn", thread))
            runCurrent()
            assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
            assertEquals(mapOf(old.text() to false, live.text() to false), streamingFlags(controller))
        } finally {
            controller.close()
        }
    }

    private fun streamingFlags(controller: WorkbenchController): Map<String, Boolean> =
        (controller.state.value.displayedTimeline as Loadable.Ready).value.associate { it.text to it.isStreaming }

    private fun reply(id: String, turn: String, text: String, timestamp: Long) =
        TimelineMessage(id, "assistant", listOf(MessagePart.Text(text)), timestamp, "STREAMING", thread, generationId = turn)

    private fun TimelineMessage.text() = (parts.single() as MessagePart.Text).value

    private val thread = ConversationId("cached")
    private val catalog = object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) =
            AgentCommandCatalog(CatalogVersion("test"), emptyList())
    }
}
