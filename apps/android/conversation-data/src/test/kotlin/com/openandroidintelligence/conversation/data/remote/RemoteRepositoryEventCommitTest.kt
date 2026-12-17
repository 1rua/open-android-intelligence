package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteRepositoryEventCommitTest {
    private val identity = RemoteRpcConnectionScope(
        "https://fixture-origin.example", "fixture-account", "fixture-host", "fixture-client", "fixture-connection", 302,
    )

    @Test fun 短暂停顿时继续发布且取消订阅后结算缓冲事件() = runTest {
        val host = RemoteStreamTestHost()
        val rpc = RemoteRpcSession(identity, setOf("codex.appserver.v1"), host, backgroundScope)
        val carrier = CodexSessionCarrier(rpc)
        val local = RemoteLocalIds.encode("fixture-thread")
        val scope = ConversationScope("fixture-profile", "fixture-endpoint", "fixture-account", "fixture-install")
        val published = mutableListOf<String>()
        val delivered = mutableListOf<String>()
        val ids = listOf("fixture-first", "fixture-second", "fixture-third")
        val releaseFirst = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local },
            onEvent = { _, event -> event.messageId()?.let(published::add) })
        val collector = backgroundScope.launch {
            repository.observeEvents(scope).collect { event ->
                val id = event.messageId() ?: return@collect
                delivered += id
                when (id) {
                    ids[0] -> releaseFirst.await()
                    ids[1] -> releaseSecond.await()
                }
            }
        }
        try {
            repository.timeline(local, PageRequest())
            ids.forEach {
                host.offerReply(it)
                runCurrent()
            }
            assertEquals(ids.take(1), delivered)
            assertEquals("消费者暂停时仓储仍可发布短批次", ids, published)
            val commits = backgroundScope.async { repository.awaitPendingEventCommits() }
            runCurrent()
            assertFalse(commits.isCompleted)

            releaseFirst.complete(Unit)
            runCurrent()
            assertEquals(ids.take(2), delivered)
            assertFalse(commits.isCompleted)
            collector.cancelAndJoin()
            runCurrent()
            assertTrue(commits.isCompleted)
            commits.await()
        } finally {
            collector.cancel()
            repository.close()
            rpc.close()
        }
    }

    @Test fun 断线清理时已订阅和迟到的工作台都能结束收集() = runTest {
        val rpc = RemoteRpcSession(identity, setOf("codex.appserver.v1"), RemoteStreamTestHost(), backgroundScope)
        val carrier = CodexSessionCarrier(rpc)
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null })
        val events = repository.observeEvents(ConversationScope("fixture-profile", "fixture-endpoint", "fixture-account", "fixture-install"))
        try {
            val active = backgroundScope.launch { events.collect() }
            runCurrent()
            assertFalse(active.isCompleted)
            repository.close()
            // 工作台已取得事件流，协程在断开旧连接后才被调度。
            val late = backgroundScope.launch { events.collect() }
            runCurrent()
            assertTrue(active.isCompleted)
            assertTrue(late.isCompleted)
        } finally {
            rpc.close()
        }
    }

    private fun VerifiedConversationEvent.messageId() = (this as? VerifiedConversationEvent.TimelineUpsert)?.message?.id
}
