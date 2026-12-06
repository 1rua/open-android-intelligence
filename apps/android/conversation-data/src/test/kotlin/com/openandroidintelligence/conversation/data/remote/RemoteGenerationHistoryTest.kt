package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteGenerationHistoryTest {
    @Test fun `真实仓储等待宿主历史以及宿主仍在运行时都不确认空闲`() = runTest {
        val firstReply = CompletableDeferred<JsonValue>()
        val requested = CompletableDeferred<Unit>()
        val channel = CodexHistoryChannel { requested.complete(Unit); firstReply.await() }
        withCodexRepository(channel) { repository ->
            repository.openSurface { local }.use { surface ->
                repository.activeConversationChanged()
                assertEquals(local, surface.generationSnapshot.value.conversationId)
                assertFalse(surface.generationSnapshot.value.idleConfirmed)

                val reading = async { repository.timeline(local, PageRequest()) }
                runCurrent()
                assertTrue(requested.isCompleted)
                assertFalse(surface.generationSnapshot.value.idleConfirmed)

                firstReply.complete(history("running-turn"))
                reading.await()
                assertFalse(surface.generationSnapshot.value.idleConfirmed)

                channel.emitTurnStarted("running-turn")
                runCurrent()
                val running = surface.generationSnapshot.value
                assertEquals("running-turn", running.generationId)
                assertEquals(GenerationState.RUNNING, running.state)
                assertFalse(running.idleConfirmed)
            }
        }
    }

    @Test fun `历史读取期间收到的实时轮次优先于较旧的空闲结果`() = runTest {
        val stale = CompletableDeferred<JsonValue>()
        val channel = CodexHistoryChannel { stale.await() }
        withCodexRepository(channel) { repository ->
            val reading = async { repository.timeline(local, PageRequest()) }
            runCurrent()
            channel.emitTurnStarted("new-turn")
            runCurrent()
            stale.complete(history(null))
            reading.await()
            assertEquals("new-turn", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
            assertFalse(repository.generationSnapshot.value.idleConfirmed)
        }
    }

    @Test fun `真实仓储在有效的首屏宿主历史返回后才确认空闲`() = runTest {
        withCodexRepository({ history(null) }) { repository ->
            repository.activeConversationChanged()
            assertFalse(repository.generationSnapshot.value.idleConfirmed)
            repository.timeline(local, PageRequest())
            val idle = repository.generationSnapshot.value
            assertEquals(local, idle.conversationId)
            assertEquals(GenerationState.IDLE, idle.state)
            assertTrue(idle.idleConfirmed)
        }
    }

    @Test fun `较旧的空闲历史迟到时不能覆盖新读到的活跃轮次`() = runTest {
        val firstReply = CompletableDeferred<JsonValue>()
        var reads = 0
        val channel = CodexHistoryChannel { if (++reads == 1) firstReply.await() else history("running-turn") }
        withCodexRepository(channel) { repository ->
            val reading = async { repository.timeline(local, PageRequest()) }
            runCurrent()
            assertEquals(1, reads)
            repository.timeline(local, PageRequest())
            assertEquals(2, reads)
            firstReply.complete(history(null))
            reading.await()
            assertFalse(repository.generationSnapshot.value.idleConfirmed)
        }
    }

    private fun history(activeTurnId: String?) = obj(
        "cursor" to 1, "hasMore" to false, "records" to emptyList<Any>(), "activeTurnId" to activeTurnId,
    )

    private companion object {
        val local = RemoteLocalIds.encode(CODEX_HISTORY_TEST_THREAD)
    }
}
