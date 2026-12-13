package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RemotePushPromptTest {
    @Test fun 先到的当前轮完成事件和受理回执共同确认全文送达() = runTest {
        val host = Host()
        val carrier = AcpSessionCarrier(host, "hermes")
        var dispatched = false
        val result = carrier.dispatchPushText("chat", "request", "第一行\n第二行") { dispatched = true }
        assertEquals(RemotePushResult.DELIVERED, result)
        assertEquals(true, dispatched)
        assertEquals(obj("backend" to "hermes", "sessionId" to "chat",
            "prompt" to listOf(obj("type" to "text", "text" to "第一行\n第二行")),
            "_meta" to obj("openandroidintelligence/clientRequestId" to "request")), host.submitted)
        assertEquals(0, host.events.subscriptionCount.value)
    }

    @Test fun 回放和其他轮次的完成事件不会掩盖当轮失败() = runTest {
        val host = Host { listOf(
            terminal(replayed = true),
            terminal(turn = "earlier-turn"),
            terminal(request = "other-request"),
            terminal(session = "other-chat"),
            terminal(stream = "session:other-chat"),
            terminal(failed = true),
        ) }
        val result = AcpSessionCarrier(host, "hermes").dispatchPushText("chat", "request", "正文") {
            check(host.submitted == null)
        }
        assertEquals(RemotePushResult.REJECTED, result)
        assertEquals(0, host.events.subscriptionCount.value)
    }

    @Test fun 仅当目标线程恢复并在提交后收到有效轮次时确认送达() = runTest {
        val host = object : RemoteRpcChannel by Host() {
            var response = obj("turn" to obj("id" to "started-turn"))
            val steps = mutableListOf<String>()

            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
                check(method == "codex.app.call")
                val call = params.requiredText("method")
                steps += call
                val args = params.at("params")
                check(args?.text("threadId") == "thread")
                if (call == "thread/resume") return obj("thread" to obj("id" to "thread"))
                check(args?.array("input") == listOf(obj("type" to "text", "text" to "正文")))
                return response
            }
        }
        val carrier = CodexSessionCarrier(host)
        suspend fun submit() = carrier.dispatchPushText("thread", "request", "正文") { host.steps += "提交" }
        assertEquals(RemotePushResult.DELIVERED, submit())
        assertEquals(listOf("thread/resume", "提交", "turn/start"), host.steps)
        for (invalid in listOf(obj(), obj("id" to "turn"), obj("turn" to obj("id" to " ")))) {
            host.response = invalid
            assertEquals(RemotePushResult.UNKNOWN, submit())
        }
    }

    @Test fun 受限后端以全文的UTF16长度判断单块上限且超限不发准备请求() = runTest {
        val host = Host()
        val acp = AcpSessionCarrier(host, "hermes")
        val codex = CodexSessionCarrier(host)
        val atLimit = "文".repeat(262_142) + "😀"
        for (carrier in listOf(acp, codex)) {
            val result = carrier.dispatchPushText("chat", "request", atLimit + "尾") { error("超限不能发出") }
            assertEquals(RemotePushResult.TOO_LARGE, result)
            assertEquals(null, host.submitted)
        }
        val receipt = acp.dispatchPushText("chat", "request", atLimit) { check(host.submitted == null) }
        assertEquals(RemotePushResult.DELIVERED, receipt)
        assertEquals(atLimit, host.submitted?.array("prompt")?.single()?.text("text"))
    }

    private class Host(
        private val replies: () -> List<RemoteRpcEvent> = { listOf(terminal()) },
    ) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "owner", "host", "client", "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.hermes.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>(extraBufferCapacity = 8)
        var submitted: JsonValue? = null

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            check(method == "agent.acp.call" && params.text("method") == "session/prompt")
            submitted = params.at("params")
            replies().forEach { events.emit(it) }
            return obj("accepted" to true, "stopReason" to "in_progress", "turnId" to "turn")
        }

        override suspend fun close() = error("发送不应关闭连接")
    }

    private companion object {
        fun terminal(
            session: String = "chat", stream: String = "session:chat", request: String = "request",
            turn: String = "turn", failed: Boolean = false, replayed: Boolean = false,
        ): RemoteRpcEvent {
            val result = if (failed) mapOf("sessionUpdate" to "prompt_failed", "code" to "ACP_FAILED")
                else mapOf("sessionUpdate" to "prompt_completed", "stopReason" to "end_turn")
            val update = result + mapOf("clientRequestId" to request, "turnId" to turn)
            val frame = obj("method" to "session/update", "params" to obj("sessionId" to session, "update" to update))
            val data = mutableMapOf<String, Any>("streamId" to stream, "frame" to frame)
            if (replayed) data["replayed"] = true
            return RemoteRpcEvent("agent.acp.frame", obj(*data.toList().toTypedArray()))
        }
    }
}
