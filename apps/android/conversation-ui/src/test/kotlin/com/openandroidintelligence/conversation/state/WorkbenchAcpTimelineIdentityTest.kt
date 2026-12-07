package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.EventCommitBarrier
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchAcpTimelineIdentityTest {
    @Test fun `旧归档先到时保留正文相同的新轮实时回复`() = runTest {
        val archive = archiveReply(turn = "1", timestamp = 1_000L)
        val live = liveReply(turn = "new-host-turn", timestamp = 4_000L)
        val host = WorkbenchGenerationHost().apply { timeline = listOf(archive) }
        withTwoSurfaces(host) { main, assistant ->
            host.emit(live.upsert())
            runCurrent()

            assertReplies(main, archive, live)
            assertReplies(assistant, archive, live)
        }
    }

    @Test fun `同轮两条独立正文在实时回复确认后均保留`() = runTest {
        val archive = archiveReply(turn = "1", timestamp = 1_000L)
        val live = liveReply(turn = "1", timestamp = 4_000L)
        val completion = live.copy(state = "CONFIRMED", contentRevision = 3)
        val host = WorkbenchGenerationHost().apply { timeline = listOf(archive) }
        withTwoSurfaces(host) { main, assistant ->
            host.emit(live.upsert())
            runCurrent()
            assertReplies(main, archive, live)
            assertReplies(assistant, archive, live)

            host.emit(completion.upsert())
            runCurrent()
            assertReplies(main, archive, completion)
            assertReplies(assistant, archive, completion)
        }
    }

    @Test fun `晚到的实时投影收到明确撤回后在两个表面收为一条`() = runTest {
        val archive = archiveReply(turn = "1", timestamp = 0L)
        val live = liveReply(turn = "acp-turn:4d755806-d213-4168-8929-844f706bfe05:1", timestamp = 20_000L)
        val host = WorkbenchGenerationHost().apply { timeline = listOf(archive) }
        val history = HistoryWithRetractions(host)
        withTwoSurfaces(history) { main, assistant ->
            host.emit(live.upsert())
            runCurrent()
            assertReplies(main, archive, live)
            assertReplies(assistant, archive, live)

            history.retractions = mapOf(live.id to 3L)
            main.retryTimeline()
            assistant.retryTimeline()
            runCurrent()
            assertReplies(main, archive)
            assertReplies(assistant, archive)
        }
    }

    private suspend fun TestScope.withTwoSurfaces(
        repository: ConversationRepository,
        verify: suspend (WorkbenchController, WorkbenchController) -> Unit,
    ) {
        val main = openSurface(repository)
        val assistant = openSurface(repository)
        try {
            verify(main, assistant)
        } finally {
            main.close()
            assistant.close()
        }
    }

    private fun TestScope.openSurface(repository: ConversationRepository) = WorkbenchController(
        scope = workbenchTestScope(),
        repository = repository,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        scopeFactory = { ConversationScope("profile", "gateway", "account", "install") },
        authoritativeMessageIds = true,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    ).also { controller ->
        controller.openThread(generationTestThread.value)
        runCurrent()
    }

    private fun assertReplies(surface: WorkbenchController, vararg expected: TimelineMessage) {
        val replies = (surface.state.value.displayedTimeline as Loadable.Ready).value.filter { it.sender == "assistant" }
        assertEquals(expected.associate { it.id to (it.state == "STREAMING") }, replies.associate { it.key to it.isStreaming })
        assertEquals(expected.map { (it.parts.single() as MessagePart.Text).value }, replies.map { it.text })
    }

    private fun TimelineMessage.upsert() = VerifiedConversationEvent.TimelineUpsert(
        "update-$id-$contentRevision", timestamp, requireNotNull(contentRevision), this,
    )

    private fun archiveReply(turn: String, timestamp: Long) = TimelineMessage(
        id = "opencode-history:native-session:3", sender = "assistant", parts = listOf(MessagePart.Text("相同正文")),
        timestamp = timestamp, conversationId = generationTestThread, generationId = turn,
        contentRevision = 1, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
    )

    private fun liveReply(turn: String, timestamp: Long) = archiveReply(turn, timestamp).copy(
        id = "remote-acp-stream:4d755806-d213-4168-8929-844f706bfe05:2", state = "STREAMING",
        contentRevision = 2, localPlaceholder = true,
    )

    private class HistoryWithRetractions(private val host: WorkbenchGenerationHost) : ConversationRepository by host,
        GenerationTracker by host, EventCommitBarrier by host {
        var retractions: Map<String, Long> = emptyMap()

        override suspend fun timeline(conversationId: String, page: PageRequest) =
            host.timeline(conversationId, page).copy(projectionRetractions = retractions)
    }
}
