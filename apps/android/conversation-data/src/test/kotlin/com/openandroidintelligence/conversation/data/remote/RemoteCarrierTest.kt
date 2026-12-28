package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteCarrierTest {
    private class Channel(extraCapabilities: Set<String> = emptySet()) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("harness.remote.v3", "codex.appserver.v1", "agent.acp.v1", "agent.acp.hermes.v1") + extraCapabilities
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val calls = mutableListOf<Pair<String, JsonValue.JObject>>()
        var result: suspend (String, JsonValue.JObject) -> JsonValue = { _, _ -> obj() }
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method to params
            return result(method, params)
        }
        override suspend fun close() = Unit
    }

    private val conversationScope = ConversationScope("profile", "https://remote.example", "account", "install")
    private val longTitle = "版本  复盘-" + "长".repeat(160) + "-完整后缀"
    private val hostContext = "<environment_context><cwd>/work</cwd></environment_context>\n"

    private suspend fun TestScope.repository(carrier: RemoteSessionCarrier) =
        RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null })

    @Test fun `分片提交已确认收到但读回执被拒绝时送达结果未知`() = runTest {
        val channel = Channel()
        channel.result = { method, request -> when {
            method.endsWith(".commit") -> obj("kind" to "chunked", "transferId" to request.requiredText("transferId"),
                "totalBytes" to 42, "totalChunks" to 1)
            method.endsWith(".read") -> throw com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException("METHOD_NOT_ALLOWED",
                origin = com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin.REMOTE)
            else -> obj()
        } }
        val failure = assertFailsWith<RemoteSessionException> {
            RemoteCarrierWire(channel, "codex.app").call(obj("method" to "turn/start"), transfer = true)
        }
        assertEquals(com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome.UNKNOWN, failure.deliveryOutcome)
        assertEquals("METHOD_NOT_ALLOWED", failure.failure?.code)
    }

    @Test fun `Typert 双包装拒绝保留错误内容及结构化详情`() = runTest {
        val channel = Channel()
        channel.result = { method, _ ->
            assertEquals("harness.remote.call", method)
            obj("ok" to true, "value" to obj("ok" to false, "error" to obj(
                "code" to "provider/rate-limit", "message" to "Provider HTTP 429",
                "details" to obj("retryAfter" to 60), "reason" to "配额已用尽", "rawText" to "原文\n第二行",
            )))
        }
        val failure = assertFailsWith<RemoteSessionException> {
            HarnessSessionCarrier(channel).prompt("S", "R", listOf(obj("type" to "text", "text" to "请求")), null)
        }.failure!!
        assertEquals("provider/rate-limit", failure.code)
        assertEquals("Provider HTTP 429", failure.message)
        assertEquals("配额已用尽", failure.reason)
        assertEquals("{\"retryAfter\":60}", failure.details)
        assertEquals("原文\n第二行", failure.rawText)
    }

    @Test fun `Harness仓储保留会话完整标题与连续空格`() = runTest {
        val channel = Channel()
        channel.result = { method, request -> when (method) {
            "harness.remote.stream.open" -> {
                assertEquals("workspace/follow", request.text("endpoint"))
                val workspace = obj("workspaceId" to "workspace", "path" to "/work", "sessionIds" to listOf("named"))
                val baseline = obj("type" to "baseline", "value" to obj("items" to listOf(workspace)))
                channel.events.emit(RemoteRpcEvent("harness.remote.frame", obj(
                    "streamId" to request.requiredText("streamId"), "hasValue" to true, "value" to baseline,
                )))
                obj()
            }
            "harness.remote.stream.close" -> obj()
            "harness.remote.call" -> {
                assertEquals("session/list", request.text("endpoint"))
                assertNull(request.at("archivedFilter"))
                val session = obj("sessionId" to "named", "title" to hostContext + longTitle)
                obj("ok" to true, "value" to obj("ok" to true, "value" to obj("items" to listOf(session))))
            }
            else -> error("意外的 Harness 请求 $method")
        } }
        val repo = repository(HarnessSessionCarrier(channel))
        val listed = repo.listConversations(conversationScope, PageRequest()).conversations.single()
        assertEquals(longTitle, listed.title)
        assertEquals(longTitle, repo.readConversation(listed.id.value)?.title)
    }

    @Test fun `ACP仓储保留会话完整标题与连续空格`() = runTest {
        val channel = Channel()
        channel.result = { _, request -> when (request.text("method")) {
            "dsh/workspaceList" -> JsonValue.JArray(listOf(obj("path" to "/work")))
            "dsh/sessionList" -> obj("items" to listOf(obj("conversationId" to "named", "title" to hostContext + longTitle)))
            else -> error("意外的 ACP 请求")
        } }
        val repo = repository(AcpSessionCarrier(channel, "hermes"))
        val listed = repo.listConversations(conversationScope, PageRequest()).conversations.single()
        assertEquals(longTitle, listed.title)
        assertEquals(longTitle, repo.readConversation(listed.id.value)?.title)
    }

    @Test fun `Codex仓储保留完整名称且无名称时仍规整预览`() = runTest {
        val channel = Channel()
        channel.result = { _, request -> when (request.text("method")) {
            "project/list" -> obj("data" to listOf(obj("id" to "project", "roots" to listOf(obj("path" to "/work")))))
            "thread/list" -> obj("data" to listOf(
                obj("id" to "named", "name" to hostContext + longTitle, "preview" to "备用预览"),
                obj("id" to "unnamed", "preview" to hostContext + "摘要  开头\n" + "长".repeat(170)),
            ))
            else -> error("意外的 Codex 请求")
        } }
        val repo = repository(CodexSessionCarrier(channel))
        val (named, unnamed) = repo.listConversations(conversationScope, PageRequest()).conversations
        assertEquals("摘要 开头 " + "长".repeat(154), unnamed.title)
        assertEquals(longTitle, named.title)
        assertEquals(longTitle, repo.readConversation(named.id.value)?.title)
    }

    @Test fun `ACP保持后端和原生会话身份且不借用Harness调用`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        channel.result = { _, request -> when (request.text("method")) {
            "dsh/workspaceList" -> JsonValue.JArray(listOf(obj("path" to "/work", "title" to "工作区")))
            "dsh/sessionList" -> obj("items" to listOf(obj("conversationId" to "hermes:真实会话", "title" to "会话")))
            else -> obj("accepted" to true)
        } }
        val workspace = carrier.workspaces().single()
        assertEquals("hermes", workspace.endpoint.key.backendId.value)
        assertEquals("hermes:真实会话", carrier.sessions(workspace, PageRequest()).items.single().id)
        carrier.prompt("hermes:真实会话", "request", listOf(obj("type" to "text", "text" to "消息")))
        assertTrue(channel.calls.all { it.first == "agent.acp.call" })
        assertEquals("hermes", channel.calls.last().second.at("params")?.text("backend"))
    }

    @Test fun `赫尔墨斯空工作区从宿主确认目录并保持端点身份`() = runTest {
        val channel = Channel()
        channel.result = { method, request ->
            assertEquals("agent.acp.call", method)
            when (request.text("method")) {
                "dsh/workspaceList" -> {
                    assertEquals(obj("backend" to "hermes"), request.at("params"))
                    JsonValue.JArray(emptyList())
                }
                "dsh/directoryList" -> {
                    assertEquals(obj("path" to "."), request.at("params"))
                    obj("path" to "/confirmed/workspace", "entries" to emptyList<JsonValue>())
                }
                else -> error("意外的 ACP 请求")
            }
        }
        val workspace = AcpSessionCarrier(channel, "hermes").workspaces().single()
        val endpoint = workspace.endpoint.key
        assertEquals("/confirmed/workspace", workspace.path)
        assertEquals(workspace.path, endpoint.workspaceId)
        assertEquals(channel.scope.origin, endpoint.origin.value)
        assertEquals(channel.scope.accountId, endpoint.accountId)
        assertEquals(channel.scope.hostDeviceId, endpoint.hostId)
        assertEquals("hermes", endpoint.backendId.value)
        assertEquals(listOf("dsh/workspaceList", "dsh/directoryList"), channel.calls.map { it.second.text("method") })
    }

    @Test fun `赫尔墨斯使用固定宿主接受的参数且只派发一次`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        val content = listOf(obj("type" to "text", "text" to "请求"))
        channel.result = { method, request ->
            assertEquals("agent.acp.call", method)
            assertEquals("session/prompt", request.text("method"))
            val meta = obj("openandroidintelligence/clientRequestId" to "request")
            assertEquals(obj("sessionId" to "native", "backend" to "hermes", "prompt" to content, "_meta" to meta), request.at("params"))
            obj("accepted" to true)
        }
        assertEquals(true, carrier.prompt("native", "request", content).flag("accepted"))
        assertEquals(1, channel.calls.size)

        val unknown = RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN, RemoteRpcFailureOrigin.LOCAL_TRANSPORT)
        channel.calls.clear()
        channel.result = { _, _ -> throw unknown }
        assertSame(unknown, assertFailsWith<RemoteRpcException> { carrier.prompt("native", "request", content) })
        assertEquals(1, channel.calls.size)
    }

    @Test fun `现有赫尔墨斯工作区优先且其他ACP空工作区语义不变`() = runTest {
        val channel = Channel()
        channel.result = { _, request ->
            assertEquals("dsh/workspaceList", request.text("method"))
            JsonValue.JArray(if (request.at("params")?.text("backend") == "hermes") {
                listOf(obj("path" to "/existing", "title" to "已有工作区"))
            } else emptyList())
        }
        assertEquals("/existing", AcpSessionCarrier(channel, "hermes").workspaces().single().path)
        assertTrue(AcpSessionCarrier(channel, "pi").workspaces().isEmpty())
        assertEquals(2, channel.calls.size)
    }

    @Test fun `赫尔墨斯目录请求失败时保留宿主错误`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        for (failedMethod in listOf("dsh/workspaceList", "dsh/directoryList")) {
            channel.calls.clear()
            channel.result = { _, request ->
                if (request.text("method") == failedMethod) {
                    throw RemoteRpcException("ACP_WORKSPACE_UNAVAILABLE")
                }
                JsonValue.JArray(emptyList())
            }
            assertEquals("ACP_WORKSPACE_UNAVAILABLE", assertFailsWith<RemoteRpcException> {
                carrier.workspaces()
            }.code)
            assertEquals(failedMethod, channel.calls.last().second.text("method"))
        }
    }

    @Test fun `Harness 按各自的原生会话参数并发申请命令与技能并保序合并`() = runTest {
        val channel = Channel()
        val skillsRequested = CompletableDeferred<Unit>()
        val commandsRequested = CompletableDeferred<Unit>()
        channel.result = { _, request ->
            val args = request.at("payload")?.at("args")
            when (request.text("endpoint")) {
                "skills/list" -> {
                    assertEquals(obj("request" to obj("sessionId" to "session:原生/标识")), args)
                    skillsRequested.complete(Unit)
                    kotlinx.coroutines.withTimeout(5000) { commandsRequested.await() }
                    obj("ok" to true, "value" to obj("skills" to listOf(obj("name" to "/inspect"))))
                }
                "commands/list" -> {
                    assertEquals(obj("agentId" to "session:原生/标识"), args)
                    commandsRequested.complete(Unit)
                    kotlinx.coroutines.withTimeout(5000) { skillsRequested.await() }
                    obj("ok" to true, "value" to obj("ok" to true, "value" to listOf(
                        obj("name" to "inspect", "description" to "检查", "input" to obj("hint" to "<目标>")),
                    )))
                }
                else -> error("未预期的目录请求")
            }
        }
        val catalog = HarnessSessionCarrier(channel).commands("session:原生/标识")
        assertEquals(listOf(com.openandroidintelligence.conversation.ports.AgentCommand("/inspect", "检查", "<目标>"),
            com.openandroidintelligence.conversation.ports.AgentCommand("\$inspect", "")),
            catalog.commands)
    }

    @Test fun `Harness目录业务层缺少方法时返回空目录`() = runTest {
        val channel = Channel()
        channel.result = { method, request ->
            assertEquals("harness.remote.call", method)
            assertTrue(request.text("endpoint") in setOf("commands/list", "skills/list"))
            obj("ok" to true, "value" to obj("ok" to false, "error" to obj("code" to "METHOD_NOT_FOUND")))
        }

        assertEquals(RemoteCommandCatalog.empty, HarnessSessionCarrier(channel).commands("session:原生/标识"))
        assertEquals(setOf("commands/list", "skills/list"), channel.calls.map { it.second.text("endpoint") }.toSet())
    }

    @Test fun `Harness目录保留其他业务错误`() = runTest {
        val channel = Channel()
        val carrier = HarnessSessionCarrier(channel)
        for (code in listOf("AUTH_REQUIRED", "REQUEST_TIMEOUT")) {
            channel.result = { _, _ ->
                obj("ok" to true, "value" to obj("ok" to false, "error" to obj("code" to code)))
            }
            val failure = assertFailsWith<RemoteSessionException> { carrier.commands("session:原生/标识") }
            assertEquals(code, failure.code)
        }
    }

    @Test fun `旧 Harness 单边接口缺失时仍返回另一边的完整目录`() = runTest {
        val channel = Channel()
        val carrier = HarnessSessionCarrier(channel)
        assertTrue(carrier.capabilities.containsAll(listOf(SessionCapability.COMMANDS,
            SessionCapability.SLASH_COMMANDS, SessionCapability.SKILL_COMMANDS)))
        val missing = listOf("METHOD_NOT_FOUND", "METHOD_NOT_ALLOWED", "gateway/invocation-unavailable",
            "gateway/method-unavailable", "gateway/definition-unavailable", "-32601")
        missing.forEach { code ->
            channel.result = { _, params ->
                if (params.text("endpoint") == "skills/list") throw RemoteRpcException(code)
                obj("items" to listOf(obj("name" to "check")))
            }
            assertEquals("/check", carrier.commands("s").commands.single().command)
            channel.result = { _, params ->
                if (params.text("endpoint") == "commands/list") obj("ok" to false, "error" to obj("code" to code))
                else obj("skills" to listOf(obj("name" to "review")))
            }
            assertEquals("\$review", carrier.commands("s").commands.single().command)
        }
    }

    @Test fun `Codex 按线程绑定技能工作目录，未知线程不猜路径`() = runTest {
        val channel = Channel()
        val carrier: RemoteSessionCarrier = CodexSessionCarrier(channel)
        assertTrue(carrier.capabilities.containsAll(listOf(SessionCapability.COMMANDS, SessionCapability.SKILL_COMMANDS)))
        val requests = mutableListOf<JsonValue>()
        channel.result = { method, params ->
            assertEquals("codex.app.call", method)
            val args = requireNotNull(params.at("params"))
            when (params.text("method")) {
                "project/list" -> throw RemoteRpcException("METHOD_NOT_ALLOWED")
                "thread/list" -> if (args.text("cwd") == null) {
                    obj("data" to listOf(obj("id" to "known", "cwd" to "/project")))
                } else obj("data" to listOf(obj("id" to "listed", "cwd" to "/nested")))
                "thread/start" -> obj("thread" to obj("id" to "new"))
                "skills/list" -> {
                    requests += args
                    obj("data" to listOf(obj("skills" to listOf(obj("name" to "review"), obj("name" to "/lint"))),
                        obj("skills" to listOf(obj("name" to "\$REVIEW")))))
                }
                else -> error("未预期的 Codex 请求")
            }
        }
        val workspace = carrier.workspaces().single()
        val listed = carrier.sessions(workspace, PageRequest()).items.single()
        val created = carrier.create(workspace)
        for (thread in listOf("known", listed.id, created.id, "unknown")) {
            assertEquals(listOf("\$review", "\$lint"), carrier.commands(thread)?.commands?.map { it.command })
        }
        assertEquals(listOf(obj("cwds" to listOf("/project")), obj("cwds" to listOf("/nested")),
            obj("cwds" to listOf("/project")), obj()), requests)
    }

    @Test fun `ACP 方法能力与主动读取使用动态后端和原生标识，错误不能影响历史`() = runTest {
        val channel = Channel(setOf("agent.acp.experimental.v1"))
        val carrier: RemoteSessionCarrier = AcpSessionCarrier(channel, "experimental")
        assertTrue(carrier.capabilities.containsAll(listOf(SessionCapability.COMMANDS,
            SessionCapability.SLASH_COMMANDS, SessionCapability.SKILL_COMMANDS, SessionCapability.AGENT_QUESTIONS)))
        channel.result = { method, params ->
            assertEquals("agent.acp.call", method)
            assertEquals(obj("method" to "dsh/sessionCommands", "params" to obj("sessionId" to "session",
                "backend" to "experimental")), params)
            obj("commands" to listOf(obj("name" to "tools")))
        }
        assertEquals("/tools", carrier.commands("session")?.commands?.single()?.command)
        channel.result = { method, _ ->
            if (method.endsWith(".commit")) obj("kind" to "inline",
                "response" to obj("events" to listOf(obj("id" to "event")), "commands" to listOf(obj("name" to " "))))
            else obj()
        }
        assertEquals("event", carrier.history("session", PageRequest()).records.single().text("id"))
    }

    @Test fun `打开流前注册事件并在首帧后关闭同一通道的订阅`() = runTest {
        val channel = Channel()
        channel.result = { method, request ->
            if (method == "codex.app.stream.open") channel.events.emit(RemoteRpcEvent("codex.app.frame",
                obj("streamId" to request.requiredText("streamId"), "frame" to obj("method" to "turn/started"))))
            obj()
        }
        val read = async { CodexSessionCarrier(channel).follow("thread:原始").first { it.text("method") != null } }
        runCurrent()
        assertEquals("turn/started", read.await().text("method"))
        assertEquals(listOf("codex.app.stream.open", "codex.app.stream.close"), channel.calls.map { it.first })
        assertEquals("thread:原始", channel.calls.first().second.text("threadId"))
    }

    @Test fun `历史读取失败不会转换为空历史`() = runTest {
        val channel = Channel()
        channel.result = { _, _ -> throw RemoteSessionException("HOST_BUSY") }
        try {
            AcpSessionCarrier(channel, "hermes").history("same", PageRequest())
            fail("应保留宿主错误")
        } catch (failure: RemoteSessionException) { assertEquals("HOST_BUSY", failure.code) }
    }

    @Test fun `未协商的分片不得读取或关闭宿主资源`() = runTest {
        val channel = Channel()
        assertInvalidFrame(channel, "hasValue" to true, "transfer" to obj("transferId" to "t"))
        assertTrue(channel.calls.none { it.first.contains(".transfer.") })
    }

    @Test fun `已协商分片与空值共存时拒绝且只关闭一次`() = runTest {
        val channel = Channel(setOf("harness.remote.stream.transfer.v1"))
        assertInvalidFrame(channel, "hasValue" to true, "value" to JsonValue.JNull, "transfer" to obj("transferId" to "t"))
        assertEquals(listOf("harness.remote.transfer.close"), channel.calls.map { it.first }.filter { it.contains(".transfer.") })
    }

    @Test fun `直传和分片都要标明存在值`() = runTest {
        assertInvalidFrame(Channel(), "value" to obj("type" to "snapshot"))
        val channel = Channel(setOf("harness.remote.stream.transfer.v1"))
        assertInvalidFrame(channel, "hasValue" to false, "transfer" to obj("transferId" to "t"))
        assertEquals(1, channel.calls.count { it.first == "harness.remote.transfer.close" })
    }

    private suspend fun assertInvalidFrame(channel: Channel, vararg fields: Pair<String, Any?>) {
        channel.result = { method, request ->
            if (method == "harness.remote.stream.open" && request.text("endpoint") == "session/follow") {
                channel.events.emit(RemoteRpcEvent("harness.remote.frame", obj(
                    "streamId" to request.requiredText("streamId"), *fields,
                )))
            }
            obj()
        }
        val failure = assertFailsWith<RemoteSessionException> {
            HarnessSessionCarrier(channel).follow("S").first { it.text("type") != "remote-stream-ready" }
        }
        assertEquals("REMOTE_INVALID_STREAM_FRAME", failure.code)
    }

    @Test fun `Harness 公开订阅解开并交付同流的分片快照`() = runTest {
        val channel = Channel(setOf("harness.remote.stream.transfer.v1"))
        val snapshot = obj("type" to "snapshot", "cursor" to 42)
        var payload = byteArrayOf()
        channel.result = { method, request ->
            when (method) {
                "harness.remote.stream.open" -> {
                    if (request.text("endpoint") == "session/follow") {
                        assertTrue(request.flag("transferFrames") == true)
                        val streamId = request.requiredText("streamId")
                        payload = Json.canonical(obj("streamId" to streamId, "hasValue" to true, "value" to snapshot)).encodeToByteArray()
                        channel.events.emit(RemoteRpcEvent("harness.remote.frame", obj(
                            "streamId" to streamId, "hasValue" to true, "transfer" to obj(
                                "kind" to "chunked", "transferId" to "t", "totalBytes" to payload.size, "totalChunks" to 1,
                            ),
                        )))
                    }
                    obj()
                }
                "harness.remote.transfer.read" -> obj("transferId" to "t", "index" to 0,
                    "data" to Base64.getEncoder().encodeToString(payload))
                else -> obj()
            }
        }
        val frame = HarnessSessionCarrier(channel).follow("S").first { it.text("type") != "remote-stream-ready" }
        assertEquals(Json.canonical(snapshot), Json.canonical(frame))
    }

    @Test fun `transfer校验块顺序与规范Base64并最终关闭`() = runTest {
        val channel = Channel()
        var id = ""
        channel.result = { method, request -> when {
            method.endsWith("transfer.open") -> { id = request.requiredText("transferId"); obj() }
            method.endsWith("transfer.commit") -> obj("kind" to "chunked", "transferId" to id, "totalBytes" to 2, "totalChunks" to 1)
            method.endsWith("transfer.read") -> obj("transferId" to id, "index" to 0, "data" to Base64.getEncoder().encodeToString("{}".toByteArray()))
            else -> obj()
        } }
        val result = RemoteCarrierWire(channel, "agent.acp").call(obj("method" to "dsh/sessionHistory", "params" to obj()), transfer = true)
        assertEquals(obj(), result)
        assertEquals("agent.acp.transfer.close", channel.calls.last().first)
        channel.result = { method, _ -> when {
            method.endsWith("transfer.commit") -> obj("kind" to "chunked", "transferId" to id, "totalBytes" to 2, "totalChunks" to 1)
            method.endsWith("transfer.read") -> obj("transferId" to id, "index" to 1, "data" to "e30=")
            else -> obj()
        } }
        try { RemoteCarrierWire(channel, "agent.acp").readTransfer(obj("kind" to "chunked", "transferId" to id, "totalBytes" to 2, "totalChunks" to 1)); fail("应拒绝错序") }
        catch (failure: RemoteSessionException) { assertEquals("REMOTE_INVALID_TRANSFER", failure.code) }
    }
}
