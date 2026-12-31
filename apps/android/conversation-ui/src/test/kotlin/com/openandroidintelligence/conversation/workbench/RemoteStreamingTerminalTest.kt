package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.snapshots.Snapshot
import com.openandroidintelligence.conversation.data.remote.CodexSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.state.workbenchTestScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 只替代电脑端通道，让实际的消息修订和来源标记一路进入工作台正文呈现。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteStreamingTerminalTest {
    private val prefix = "初稿".repeat(200)

    @Test fun 实时回答收到正式消息快照时直接展示补全的末段() = verifyTerminal(prefix + "正式结尾") { full ->
        frame("item/completed", "turnId" to "turn",
            "item" to mapOf("id" to "reply", "type" to "agentMessage", "text" to full))
    }

    @Test fun 仅收到轮次结束时也直接显示尚未画完的正文() = verifyTerminal(prefix) {
        frame("turn/completed", "turn" to mapOf("id" to "turn", "status" to "completed"))
    }

    private fun verifyTerminal(full: String, complete: suspend Host.(String) -> Unit) = runTest {
        val host = Host()
        val id = RemoteLocalIds.encode("thread")
        val repository = host.repository(this, id)
        val controller = WorkbenchController(workbenchTestScope(), repository, repository.commandCatalog,
            { ConversationScope("profile", "gateway", "account", "install") }, authoritativeMessageIds = true)
        val snapshot = Snapshot.takeMutableSnapshot()
        try {
            runCurrent()
            controller.openThread(id)
            // 首屏历史加载完成后发起的轮次才能在当前窗口实时呈现。
            controller.state.first { it.activeThreadId == id && it.timeline == Loadable.Empty }
            host.frame("turn/started", "turn" to mapOf("id" to "turn"))
            host.frame("item/agentMessage/delta", "turnId" to "turn", "itemId" to "reply", "delta" to prefix)
            runCurrent()
            val first = controller.state.value
            val reading = snapshot.enter { TimelineReadingPlayback(null) { _, _ -> } }
            val registry = snapshot.enter { startLiveReply(first, reading) }

            host.complete(full)
            runCurrent()
            val last = controller.state.value
            snapshot.enter {
                val entries = reading.prepare((last.displayedTimeline as Loadable.Ready).value)
                val answer = entries.single { it.key == "reply" }
                assertEquals(StreamPresentationOrigin.SNAPSHOT, answer.presentation?.origin)
                assertFalse(answer.isStreaming)
                registry.prepare(entries, true)
                registry.accept(entries, true, 1_000_000, last.generation)
                val frame = requireNotNull(registry.frameFor(answer))
                assertEquals(full, frame.text)
                assertFalse(frame.active)
                assertFalse(frame.hapticEligible)
                assertFalse(registry.hasPending)
                // 另一个离开过的窗口仍按已读前缀续读，不能沿用前台窗口的实时身份。
                verifyReturningWindow(first, last)
            }
        } finally {
            snapshot.dispose()
            controller.close()
            repository.close()
        }
    }

    private fun startLiveReply(first: WorkbenchUiState, reading: TimelineReadingPlayback): StreamingPresentationRegistry {
        val live = reading.prepare((first.displayedTimeline as Loadable.Ready).value)
        val row = live.single { it.key == "reply" }
        assertEquals(StreamPresentationOrigin.LIVE, row.presentation?.origin)
        assertTrue(row.isStreaming)
        val window = StreamingPresentationRegistry(emptyList())
        window.reading = reading
        window.prepare(live, true)
        window.accept(live, true, 0, first.generation)
        assertTrue(window.hasPending)
        window.recordDrawn(row, requireNotNull(window.frameFor(row)).end)
        return window
    }

    private fun verifyReturningWindow(first: WorkbenchUiState, last: WorkbenchUiState) {
        val reading = TimelineReadingPlayback(null) { _, _ -> }
        val window = startLiveReply(first, reading)
        val shown = requireNotNull(window.frame).text
        window.hide()
        val resumed = reading.prepare((last.displayedTimeline as Loadable.Ready).value)
        window.prepare(resumed, true)
        window.accept(resumed, true, 1_000_000, last.generation)
        window.accept(resumed, true, 2_000_000, last.generation)
        val frame = requireNotNull(window.frame)
        assertEquals(shown, frame.text)
        assertFalse(frame.hapticEligible)
        assertTrue(window.hasPending)
    }

    private class Host : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("codex.appserver.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private lateinit var stream: String

        fun repository(test: TestScope, id: String): RemoteConversationRepository {
            val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(scope.origin), "account", "host", BackendId("codex"), "workspace")
            val workspace = RemoteWorkspace(AgentEndpoint(key, "工作区"), "workspace")
            return RemoteConversationRepository(CodexSessionCarrier(this), workspace, test.backgroundScope, { id })
        }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "codex.app.stream.open" -> obj().also { stream = requireNotNull(JsonFields.string(params, "streamId")) }
                "codex.app.stream.close", "codex.app.transfer.open", "codex.app.transfer.chunk", "codex.app.transfer.close" -> obj()
                "codex.app.transfer.commit" -> obj("kind" to "inline", "response" to obj(
                    "cursor" to 0, "records" to emptyList<Any>(), "hasMore" to false))
                "codex.app.call" -> obj("data" to emptyList<Any>())
                else -> error("未预期的宿主请求 $method")
            }

        suspend fun frame(method: String, vararg fields: Pair<String, Any>) {
            val frame = obj("method" to method, "params" to obj("threadId" to "thread", *fields))
            events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to stream, "frame" to frame)))
        }

        private fun obj(vararg fields: Pair<String, Any>) = Json.of(mapOf(*fields)) as JsonValue.JObject
        override suspend fun close() = Unit
    }
}
