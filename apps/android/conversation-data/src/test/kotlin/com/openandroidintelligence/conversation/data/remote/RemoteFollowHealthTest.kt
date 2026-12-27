package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteFollowHealthTest : RemoteRepositoryFixture() {
    private val a = RemoteLocalIds.encode("A")
    private val c = RemoteLocalIds.encode("C")
    private val workspace = RemoteWorkspace(AgentEndpoint(key("workspace", "codex"), "工作区"), "/workspace")

    @Test fun 首个会话尚未就绪就被宿主拒绝仍显示在线并可重试() = runTest {
        val channel = Channel()
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { a })
        val surface = repository.openSurface { a }
        try {
            channel.open = { throw RemoteRpcException("METHOD_NOT_ALLOWED", origin = RemoteRpcFailureOrigin.REMOTE) }
            assertFailsWith<ConversationFailureException> { repository.timeline(a, PageRequest()) }
            assertEquals(StreamHealth.LIVE, surface.streamHealth.first())
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
            assertTrue(repository.streamFailureDetail.first()?.sessionNotice == true)
            channel.open = {}
            surface.timeline(a, PageRequest())
            assertNull(repository.streamFailureDetail.first())
            assertEquals(2, channel.streams.size)
        } finally {
            repository.close()
        }
    }

    @Test fun 首个会话等待宿主应答期间仓储和窗口均显示连接中() = runTest {
        val channel = Channel()
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { a })
        val surface = repository.openSurface { a }
        val resume = CompletableDeferred<Unit>()
        try {
            channel.open = { resume.await() }
            val opening = async { repository.timeline(a, PageRequest()) }
            runCurrent()
            assertEquals(StreamHealth.CONNECTING, repository.streamHealth.first())
            assertEquals(StreamHealth.CONNECTING, surface.streamHealth.first())
            resume.complete(Unit)
            opening.await()
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
        } finally {
            resume.complete(Unit)
            repository.close()
        }
    }

    @Test fun 远端拒绝开流保留原始详情和会话重试入口且不报告断连() = runTest {
        val channel = Channel()
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { a })
        val other = repository.openSurface { c }
        try {
            repository.timeline(a, PageRequest())
            val message = "The CodeX call parameters are invalid."
            channel.open = {
                throw RemoteRpcException("INVALID_MESSAGE", origin = RemoteRpcFailureOrigin.REMOTE,
                    diagnostic = RemoteRpcDiagnostic("INVALID_MESSAGE", obj("message" to message)))
            }
            val failure = assertFailsWith<ConversationFailureException> { other.timeline(c, PageRequest()) }
            val detail = requireNotNull(other.streamFailureDetail.first())
            assertEquals(ConversationFailure(ConversationFailureOrigin.REMOTE, "INVALID_MESSAGE", message), failure.failure)
            assertEquals(ConversationStreamFailure(c, failure.failure, sessionNotice = true, canRetry = true), detail)
            assertEquals(StreamHealth.LIVE, other.streamHealth.first())
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
            assertNull(repository.streamFailureDetail.first())
        } finally {
            repository.close()
        }
    }

    @Test fun 开流期间仅选中该会话的窗口显示连接中且切换后即时更新() = runTest {
        val channel = Channel()
        var current = a
        var selected = c
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { current })
        val other = repository.openSurface { selected }
        val main = repository.openSurface { a }
        val resume = CompletableDeferred<Unit>()
        try {
            repository.timeline(a, PageRequest())
            channel.open = { resume.await() }
            val opening = async { other.timeline(c, PageRequest()) }
            runCurrent()
            assertEquals(StreamHealth.CONNECTING, other.streamHealth.first())
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
            assertEquals(StreamHealth.LIVE, main.streamHealth.first())
            current = c
            selected = a
            repository.activeConversationChanged()
            assertEquals(StreamHealth.CONNECTING, repository.streamHealth.first())
            assertEquals(StreamHealth.LIVE, other.streamHealth.first())
            resume.complete(Unit)
            opening.await()
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
            assertEquals(StreamHealth.LIVE, main.streamHealth.first())
        } finally {
            resume.complete(Unit)
            repository.close()
        }
    }

    @Test fun 单次开流本机超时仅提示会话重试并保持连接在线() = runTest {
        verifyOpeningFailure("RPC_TIMEOUT", sessionNotice = true)
    }

    @Test fun 传输中断只令失败会话可重试并且重开成功清除故障() = runTest {
        verifyOpeningFailure("TRANSPORT_CLOSED", sessionNotice = false)
    }

    private suspend fun TestScope.verifyOpeningFailure(code: String, sessionNotice: Boolean) {
        val channel = Channel()
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { a })
        val other = repository.openSurface { c }
        try {
            repository.timeline(a, PageRequest())
            channel.open = {
                throw RemoteRpcException(code, RemoteDeliveryOutcome.UNKNOWN, RemoteRpcFailureOrigin.LOCAL_TRANSPORT)
            }
            assertFailsWith<ConversationFailureException> { other.timeline(c, PageRequest()) }
            val detail = requireNotNull(other.streamFailureDetail.first())
            assertTrue(detail.canRetry)
            assertEquals(code, detail.failure.code)
            assertEquals(sessionNotice, detail.sessionNotice)
            assertEquals(if (sessionNotice) StreamHealth.LIVE else StreamHealth.FAILED, other.streamHealth.first())
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
            channel.open = {}
            other.timeline(c, PageRequest())
            assertEquals(StreamHealth.LIVE, other.streamHealth.first())
            assertNull(other.streamFailureDetail.first())
        } finally {
            repository.close()
        }
    }

    @Test fun 反复就绪后马上断流的订阅也会单独退避() = runTest {
        val channel = Channel()
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { a })
        try {
            repeat(2) {
                repository.timeline(c, PageRequest())
                channel.events.emit(RemoteRpcEvent("codex.app.stream.closed", obj("streamId" to channel.streams.last(),
                    "reason" to "failed", "failure" to obj("code" to "INVALID_MESSAGE"))))
                runCurrent()
            }
            val retry = async { repository.timeline(c, PageRequest()) }
            runCurrent()
            assertFalse(retry.isCompleted)
            assertEquals(2, channel.streams.size)
            repository.timeline(a, PageRequest())
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
            advanceTimeBy(251)
            retry.await()
            assertEquals(4, channel.streams.size)
        } finally {
            repository.close()
        }
    }

    @Test fun 原流仍在线时重读只清除重试开始时的业务提示且不重发正文() = runTest {
        val host = Channel()
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), workspace, backgroundScope, { a })
        try {
            repo.timeline(a, PageRequest())
            suspend fun notice() {
                val frame = obj("type" to "emit", "event" to "api-session/error", "args" to listOf("A", obj("code" to "INVALID_MESSAGE")))
                host.events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to host.streams.single(), "frame" to frame)))
                runCurrent()
            }
            notice()
            assertNotNull(repo.streamFailureDetail.first())
            // 历史读取在后台执行，先停在宿主回包前，再由测试线程投递并处理同码的新提示。
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            host.onRead = {
                reading.complete(Unit)
                release.await()
            }
            val retry = async { repo.readRecentHistory(a) }
            try {
                reading.await()
                notice()
            } finally {
                release.complete(Unit)
            }
            retry.await()
            assertNotNull(repo.streamFailureDetail.first())
            host.onRead = {}
            repo.readRecentHistory(a)
            assertNull(repo.streamFailureDetail.first())
            assertEquals(1, host.streams.size)
        } finally {
            repo.close()
        }
    }

    @Test fun 会话业务提示可重试且该会话恢复时清除() = runTest {
        val channel = Channel()
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { a })
        try {
            repository.timeline(a, PageRequest())
            val frame = obj("type" to "emit", "event" to "api-session/error", "args" to listOf("A", obj("code" to "INVALID_MESSAGE")))
            val id = channel.streams.last()
            channel.events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to id, "frame" to frame)))
            runCurrent()
            val notice = requireNotNull(repository.streamFailureDetail.first())
            assertTrue(notice.canRetry && notice.sessionNotice)
            channel.events.emit(RemoteRpcEvent("codex.app.stream.closed", obj("streamId" to id, "reason" to "completed")))
            runCurrent()
            repository.timeline(a, PageRequest())
            assertNull(repository.streamFailureDetail.first())
        } finally {
            repository.close()
        }
    }

    @Test fun 切回会话后立即结束该会话的后台退避() = runTest {
        val channel = Channel()
        var selected = a
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { selected })
        try {
            repository.timeline(a, PageRequest())
            channel.open = { throw RemoteRpcException("METHOD_NOT_FOUND", origin = RemoteRpcFailureOrigin.REMOTE) }
            assertFailsWith<ConversationFailureException> { repository.timeline(c, PageRequest()) }
            channel.open = {}
            val retry = async { repository.timeline(c, PageRequest()) }
            runCurrent()
            assertEquals(2, channel.streams.size)
            assertFalse(retry.isCompleted)
            selected = c
            repository.activeConversationChanged()
            runCurrent()
            assertTrue(retry.isCompleted)
            retry.await()
            assertEquals(3, channel.streams.size)
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
            assertNull(repository.streamFailureDetail.first())
        } finally {
            repository.close()
        }
    }

    @Test fun 非问答载体正常关闭和远端报错均可重开且同名传输码只作会话提示() = runTest {
        val channel = Channel()
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { a })
        try {
            repository.timeline(a, PageRequest())
            for (reason in listOf("completed", "cancelled", "failed")) {
                val stream = channel.streams.last()
                channel.events.emit(RemoteRpcEvent("codex.app.stream.closed", obj("streamId" to stream, "reason" to reason,
                    "failure" to obj("code" to "TRANSPORT_CLOSED"))))
                runCurrent()
                assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
                if (reason == "failed") {
                    val detail = requireNotNull(repository.streamFailureDetail.first())
                    assertTrue(detail.sessionNotice && detail.canRetry)
                    assertEquals(ConversationFailureOrigin.REMOTE, detail.failure.origin)
                } else {
                    assertNull(repository.streamFailureDetail.first())
                }
                repository.timeline(a, PageRequest())
                assertNotEquals(stream, channel.streams.last())
                assertNull(repository.streamFailureDetail.first())
            }
        } finally {
            repository.close()
        }
    }

    @Test fun 事件通道实际结束后报告故障并且重试建立新的订阅() = runTest {
        val channel = Channel()
        val connection = CompletableDeferred<Unit>()
        val wire = object : RemoteRpcChannel by channel {
            override val events = flow {
                if (channel.streams.isEmpty()) connection.await() else emitAll(channel.events)
            }
        }
        val repository = RemoteConversationRepository(CodexSessionCarrier(wire), workspace, backgroundScope, { a })
        try {
            repository.timeline(a, PageRequest())
            connection.complete(Unit)
            runCurrent()
            assertEquals(StreamHealth.FAILED, repository.streamHealth.first())
            val detail = requireNotNull(repository.streamFailureDetail.first())
            assertEquals("REMOTE_CHANNEL_CLOSED", detail.failure.code)
            assertTrue(detail.canRetry)
            assertFalse(detail.sessionNotice)
            repository.timeline(a, PageRequest())
            assertEquals(2, channel.streams.size)
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
            assertNull(repository.streamFailureDetail.first())
        } finally {
            repository.close()
        }
    }

    @Test fun 首次开流被载体取消后下一次读取不复用旧绑定() = runTest {
        val channel = Channel()
        var attempts = 0
        val wire = object : RemoteSessionCarrier by CodexSessionCarrier(channel) {
            override fun sessionFollows(scope: CoroutineScope) = RemoteSessionFollows(open = {
                flow {
                    if (++attempts == 1) throw CancellationException("上游已取消")
                    emit(RemoteFollowFrame(obj("type" to "remote-stream-ready")))
                    awaitCancellation()
                }
            })
        }
        val repository = RemoteConversationRepository(wire, workspace, backgroundScope, { a })
        try {
            assertFailsWith<CancellationException> { repository.timeline(a, PageRequest()) }
            assertNull(repository.streamFailureDetail.first())
            assertEquals(StreamHealth.IDLE, repository.streamHealth.first())
            repository.timeline(a, PageRequest())
            assertEquals(2, attempts)
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
        } finally {
            repository.close()
        }
    }

    @Test fun 落盘瞬时故障重试成功后订阅保持在线且仅交付一次() = runTest {
        val channel = Channel()
        var attempts = 0
        var delivered = 0
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { a },
            commitEvent = { _, _ -> if (++attempts == 1) throw IOException("首次写入失败") },
            onEvent = { _, _ -> delivered++ })
        try {
            repository.timeline(a, PageRequest())
            val frame = obj("method" to "item/agentMessage/delta", "params" to
                obj("threadId" to "A", "turnId" to "t", "itemId" to "reply", "delta" to "正文"))
            channel.events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to channel.streams.last(), "frame" to frame)))
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(0, delivered)
            advanceTimeBy(251)
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(1, delivered)
            assertEquals(1, channel.streams.size)
            assertEquals(StreamHealth.LIVE, repository.streamHealth.first())
            assertNull(repository.streamFailureDetail.first())
        } finally {
            repository.close()
        }
    }

    /** 只替换宿主 RPC，开流、分片历史及关闭仍经过实际的 Codex 载体。 */
    private class Channel : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "link", 1)
        override val capabilities = emptySet<String>()
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val streams = mutableListOf<String>()
        var onRead: suspend () -> Unit = {}
        var open: suspend (String) -> Unit = {}

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "codex.app.stream.open" -> {
                    streams.add(params.requiredText("streamId"))
                    open(params.requiredText("threadId"))
                    obj()
                }
                "codex.app.stream.close", "codex.app.transfer.open", "codex.app.transfer.chunk", "codex.app.transfer.close" -> obj()
                "codex.app.transfer.commit" -> obj("kind" to "inline",
                    "response" to obj("records" to emptyList<JsonValue>(), "cursor" to 0L)).also { onRead() }
                else -> error("意外的远端请求")
            }

        override suspend fun close() = Unit
    }
}
