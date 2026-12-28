package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteStreamingDeliveryIntegrationTest : RemoteSessionDeliveryTestSupport() {
    @Test fun `另一个窗口仍在处理上一帧时当前工作台也能结束思考`() = runBlocking {
        val main = ready()
        val observer = requireNotNull(runtime.hotRepository)
        val release = CompletableDeferred<Unit>()
        val readyToObserve = CompletableDeferred<Unit>()
        val receiving = CompletableDeferred<Unit>()
        val consumer = launch(start = CoroutineStart.UNDISPATCHED) {
            observer.observeEvents(main.localConversationScope).collect { event ->
                val upsert = event as? VerifiedConversationEvent.TimelineUpsert ?: return@collect
                if (upsert.message.id == "subscription-ready") readyToObserve.complete(Unit)
                if (upsert.message.id == "live-reply") {
                    receiving.complete(Unit)
                    release.await()
                }
            }
        }
        try {
            confirmSubscription(readyToObserve)
            connection.rpc.frame("turn/started", obj("turn" to obj("id" to "live-turn")))
            emitReplyDelta("完整的前段")
            withTimeout(5_000) { receiving.await() }
            awaitReply(main, "完整的前段")
            assertEquals(GenerationState.RUNNING, main.state.value.generation)

            completeReply("完整的前段与末段")
            connection.rpc.frame("turn/completed", obj("turn" to obj("id" to "live-turn", "status" to "completed")))
            awaitReply(main, "完整的前段与末段")
            withTimeout(5_000) { main.state.first { it.generation == GenerationState.COMPLETED } }
            assertEquals("live-turn", rows(main).single { it.key == "live-reply" }.generationId)
        } finally {
            release.complete(Unit)
            consumer.cancelAndJoin()
        }
    }

    @Test fun `慢订阅者仍能顺序看到终态前的连续正文`() = runBlocking {
        val main = ready()
        val mirror = EncryptedConversationMirror(context, main.localConversationScope, key)
        val observer = requireNotNull(runtime.hotRepository)
        val release = CompletableDeferred<Unit>()
        val readyToObserve = CompletableDeferred<Unit>()
        val observed = Channel<String>(capacity = 4)
        val consumer = launch(start = CoroutineStart.UNDISPATCHED) {
            observer.observeEvents(main.localConversationScope).buffer(0).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().collect { event ->
                if (event.message.id == "subscription-ready") readyToObserve.complete(Unit)
                if (event.message.id != "live-reply") return@collect
                observed.send(event.message.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value })
                release.await()
            }
        }
        try {
            confirmSubscription(readyToObserve)
            connection.rpc.frame("turn/started", obj("turn" to obj("id" to "live-turn")))
            emitReplyDelta("第一段")
            assertEquals("第一段", withTimeout(5_000) { observed.receive() })
            emitReplyDelta("第二段")
            emitReplyDelta("第三段")
            emitReplyDelta("第四段")
            awaitReply(main, "第一段第二段第三段第四段")
            awaitOpenedReply(OfflineMirrorRepository(mirror), "第一段第二段第三段第四段")
            release.complete(Unit)
            assertEquals("第一段第二段", withTimeout(5_000) { observed.receive() })
            assertEquals("第一段第二段第三段", withTimeout(5_000) { observed.receive() })
            assertEquals("第一段第二段第三段第四段", withTimeout(5_000) { observed.receive() })
            completeReply("第一段第二段第三段第四段，最终确认。")
            assertEquals("第一段第二段第三段第四段，最终确认。", withTimeout(5_000) { observed.receive() })
        } finally {
            consumer.cancelAndJoin()
            mirror.closeStore()
        }
    }

    @Test fun `慢窗口仍能收到具有同一身份的完整思考前缀`() = runBlocking {
        val main = ready()
        val observer = requireNotNull(runtime.hotRepository)
        val release = CompletableDeferred<Unit>()
        val readyToObserve = CompletableDeferred<Unit>()
        val observed = Channel<String>(capacity = 6)
        val consumer = launch(start = CoroutineStart.UNDISPATCHED) {
            observer.observeEvents(main.localConversationScope).buffer(0)
                .filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().collect { event ->
                    if (event.message.id == "subscription-ready") readyToObserve.complete(Unit)
                    if (event.message.id != "reasoning") return@collect
                    observed.send(event.message.reasoning.single().text)
                    release.await()
                }
        }
        try {
            confirmSubscription(readyToObserve)
            connection.rpc.frame("turn/started", obj("turn" to obj("id" to "live-turn")))
            suspend fun add(text: String) = connection.rpc.frame("item/reasoning/textDelta",
                obj("turnId" to "live-turn", "itemId" to "reasoning", "delta" to text))
            add("一")
            assertEquals("一", withTimeout(5_000) { observed.receive() })
            add("二")
            add("三")
            add("四")
            withTimeout(5_000) { main.state.first { rows(main).any { it.reasoning.singleOrNull()?.text == "一二三四" } } }
            release.complete(Unit)
            assertEquals("一二", withTimeout(5_000) { observed.receive() })
            assertEquals("一二三", withTimeout(5_000) { observed.receive() })
            assertEquals("一二三四", withTimeout(5_000) { observed.receive() })
        } finally {
            consumer.cancelAndJoin()
        }
    }

    @Test fun `用户看到第二段时已能离线读取该段及对应游标`() = runBlocking {
        val controller = ready()
        val mirror = EncryptedConversationMirror(context, controller.localConversationScope, key)
        val offline = OfflineMirrorRepository(mirror)
        try {
            connection.rpc.frame("turn/started", obj("turn" to obj("id" to "live-turn")))
            emitReplyDelta("第一段")
            awaitReply(controller, "第一段")
            assertEquals("第一段", openedReply(offline))
            val checkpoint = mirror.loadCursor(controller.localConversationScope.accountId)
            emitReplyDelta("第二段")
            awaitReply(controller, "第一段第二段")
            assertEquals("第一段第二段", openedReply(offline))
            assertNotEquals(checkpoint, mirror.loadCursor(controller.localConversationScope.accountId))
            completeReply("第一段第二段，最终确认。")
            awaitReply(controller, "第一段第二段，最终确认。")
            assertEquals("第一段第二段，最终确认。", openedReply(offline))
        } finally {
            mirror.closeStore()
        }
    }

    @Test fun `后台会话的已显示正文在应用关闭前已保存且重开可读`() = runBlocking {
        val main = ready()
        val otherThread = "other-thread"
        val other = RemoteLocalIds.encode(otherThread)
        requireNotNull(runtime.hotRepository).readRecentHistory(other)
        emitReplyDelta("后台一段", otherThread)
        awaitBackgroundReply(other, "后台一段")
        emitReplyDelta("和二段", otherThread)
        awaitBackgroundReply(other, "后台一段和二段")
        assertEquals(local, main.state.value.activeThreadId)
        val beforeClose = EncryptedConversationMirror(context, main.localConversationScope, key)
        try {
            assertEquals("后台一段和二段", openedReply(OfflineMirrorRepository(beforeClose), other))
        } finally {
            beforeClose.closeStore()
        }

        runtime.closeRuntimeWithoutClearingCacheForTest()
        assertNull(runtime.controller.value)
        val reopened = EncryptedConversationMirror(context, main.localConversationScope, key)
        try {
            assertEquals("后台一段和二段", openedReply(OfflineMirrorRepository(reopened), other))
        } finally {
            reopened.closeStore()
        }
    }

    private suspend fun awaitBackgroundReply(conversationId: String, expected: String) = withTimeout(5_000) {
        runtime.nativeConversationNotifications.sessions.first { sessions ->
            sessions.any { it.target.conversationId == conversationId && it.latestReply == expected }
        }
    }

    private suspend fun openedReply(offline: OfflineMirrorRepository, conversationId: String = local): String =
        offline.timeline(conversationId, PageRequest()).messages.single { it.id == "live-reply" }.parts
            .filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

    private suspend fun awaitOpenedReply(offline: OfflineMirrorRepository, expected: String) = withTimeout(5_000) {
        while (openedReply(offline) != expected) delay(10)
    }

    private suspend fun confirmSubscription(ready: CompletableDeferred<Unit>) = withTimeout(5_000) {
        while (!ready.isCompleted) {
            connection.rpc.frame("item/completed", obj("turnId" to "subscription-turn", "item" to obj(
                "id" to "subscription-ready", "type" to "agentMessage", "text" to "订阅已就绪",
            )))
            delay(10)
        }
    }

    private suspend fun emitReplyDelta(text: String, thread: String = native) = connection.rpc.frame(
        "item/agentMessage/delta", obj("turnId" to "live-turn", "itemId" to "live-reply", "delta" to text), thread,
    )

    private suspend fun completeReply(text: String) = connection.rpc.frame("item/completed", obj(
        "turnId" to "live-turn", "item" to obj("id" to "live-reply", "type" to "agentMessage", "text" to text),
    ))
}
