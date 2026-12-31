package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlin.test.assertFails
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteCarrierProtocolTest {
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

    private val text = listOf(obj("type" to "text", "text" to "说明"))
    private val image = listOf(obj("type" to "image", "mimeType" to "image/png", "data" to "AA=="))

    @Test fun `ACP 仅在 Host 确认同一会话和标题后完成重命名`() = runTest {
        val channel = Channel(setOf("agent.acp.session.tools.v1"))
        val carrier = AcpSessionCarrier(channel, "hermes")
        channel.result = { method, args ->
            assertEquals("agent.acp.call", method)
            assertEquals("dsh/sessionRename", args.text("method"))
            assertEquals(obj("backend" to "hermes", "sessionId" to "native", "title" to "新标题"), args.at("params"))
            obj("sessionId" to "native", "title" to "新标题")
        }
        assertTrue(SessionCapability.RENAME in carrier.capabilities)
        carrier.rename("native", "新标题")
        channel.result = { _, _ -> obj("sessionId" to "另一会话", "title" to "新标题") }
        assertEquals("REMOTE_RENAME_NOT_CONFIRMED", assertFailsWith<RemoteSessionException> {
            carrier.rename("native", "新标题")
        }.code)
    }

    @Test fun `Harness 归档不停止任务且按宿主确认的归档清单重新打开会话`() = runTest {
        val channel = Channel(setOf("remote.session.list.archive-filter.v1"))
        val carrier = HarnessSessionCarrier(channel)
        var archivedIds = emptyList<String>()
        channel.result = { method, request ->
            when (method) {
                "harness.remote.stream.open" -> {
                    assertEquals("workspace/follow", request.text("endpoint"))
                    val workspace = obj("workspaceId" to "work", "path" to "/work", "sessionIds" to listOf("native"))
                    val value = obj("items" to listOf(workspace), "archivedSessionIds" to archivedIds)
                    channel.events.emit(RemoteRpcEvent("harness.remote.frame", obj(
                        "streamId" to request.requiredText("streamId"), "hasValue" to true,
                        "value" to obj("type" to "baseline", "value" to value),
                    )))
                    obj()
                }
                "harness.remote.stream.close" -> obj()
                "harness.remote.call" -> {
                    val args = request.at("payload")?.at("args")?.at("request")
                    val value = when (request.text("endpoint")) {
                        "workspace/archiveSession" -> {
                            assertEquals(obj("sessionId" to "native", "stopActivity" to false), args)
                            archivedIds = listOf("native")
                            obj("archivedSessionIds" to archivedIds)
                        }
                        "workspace/unarchiveSession" -> {
                            assertEquals(obj("sessionId" to "native"), args)
                            archivedIds = emptyList()
                            obj("archivedSessionIds" to archivedIds)
                        }
                        "session/list" -> harnessDirectoryPage(request.text("archivedFilter"), "native" in archivedIds)
                        else -> error("意外的宿主请求")
                    }
                    obj("ok" to true, "value" to obj("ok" to true, "value" to value))
                }
                else -> error("意外的远程方法")
            }
        }
        assertTrue(setOf(SessionCapability.ARCHIVE, SessionCapability.UNARCHIVE).all { it in carrier.capabilities })
        carrier.archive("native", true)
        val reopened = HarnessSessionCarrier(channel)
        val workspace = reopened.workspaces().single()
        assertTrue(reopened.sessions(workspace, PageRequest()).items.single().archived)
        reopened.archive("native", false)
        assertEquals(false, reopened.sessions(workspace, PageRequest()).items.single().archived)
        assertEquals(listOf("active", "archived", "active", "archived"), channel.calls.mapNotNull { (_, request) ->
            request.takeIf { it.text("endpoint") == "session/list" }?.requiredText("archivedFilter")
        })
    }

    @Test fun `Harness 预取按工作区清单区分归档并在同一批只读一次各目录`() = runTest {
        val channel = Channel(setOf("remote.session.list.archive-filter.v1"))
        val workspaces = listOf(
            obj("workspaceId" to "first", "path" to "/first", "sessionIds" to listOf("native", "child")),
            obj("workspaceId" to "second", "path" to "/second", "sessionIds" to listOf("active-0")),
        )
        val filters = mutableListOf<String?>()
        channel.result = { method, request ->
            when (method) {
                "harness.remote.stream.open" -> {
                    assertEquals("workspace/follow", request.text("endpoint"))
                    val baseline = obj("items" to workspaces, "archivedSessionIds" to listOf("native"))
                    channel.events.emit(RemoteRpcEvent("harness.remote.frame", obj(
                        "streamId" to request.requiredText("streamId"), "hasValue" to true,
                        "value" to obj("type" to "baseline", "value" to baseline),
                    )))
                    obj()
                }
                "harness.remote.stream.close" -> obj()
                "harness.remote.call" -> {
                    assertEquals("session/list", request.text("endpoint"))
                    val filter = request.text("archivedFilter")
                    filters += filter
                    val page = harnessDirectoryPage(filter, archived = true)
                    obj("ok" to true, "value" to obj("ok" to true, "value" to page))
                }
                else -> error("意外的远程方法")
            }
        }
        val catalog = RemotePrefetchCatalog(HarnessSessionCarrier(channel))
        val (first, second) = catalog.workspaces()
        val archived = catalog.sessions(first, null).items
        assertEquals(listOf("native" to true), archived.map { it.id to it.archived })
        val active = catalog.sessions(second, null).items
        assertEquals(listOf("active-0" to false), active.map { it.id to it.archived })
        assertEquals(listOf("active", "archived"), filters)
    }

    @Test fun `Harness 缺少清单的响应不能确认取消归档`() = runTest {
        val channel = Channel(setOf("remote.session.list.archive-filter.v1"))
        channel.result = { _, _ -> obj("ok" to true, "value" to obj("ok" to true, "value" to obj())) }
        assertFailsWith<RemoteSessionException> { HarnessSessionCarrier(channel).archive("native", false) }
    }

    private fun harnessDirectoryPage(filter: String?, archived: Boolean): JsonValue {
        val readsArchived = filter == "archived"
        val items = when {
            readsArchived == archived -> listOf(obj("sessionId" to "native", "title" to "会话"))
            // 混合读取先保留活跃根会话，达到宿主预算后归档会话被裁掉。
            !readsArchived -> List(2_048) { obj("sessionId" to "active-$it") }
            else -> emptyList()
        }
        return obj("items" to items)
    }

    @Test fun `Codex 从原生归档目录重新打开只含归档会话的工作区`() = runTest {
        val channel = Channel()
        var archived = false
        channel.result = { method, request ->
            assertEquals("codex.app.call", method)
            val args = checkNotNull(request.at("params"))
            when (request.text("method")) {
                "project/list" -> obj("data" to emptyList<JsonValue>())
                "thread/list" -> {
                    val requestedArchive = args.flag("archived") ?: false
                    val rows = if (requestedArchive != archived) emptyList() else listOf(
                        obj("id" to "native", "name" to "原生会话", "cwd" to "/work"),
                    )
                    obj("data" to rows)
                }
                "thread/archive" -> {
                    assertEquals(obj("threadId" to "native"), args)
                    archived = true
                    obj()
                }
                "thread/unarchive" -> {
                    assertEquals(obj("threadId" to "native"), args)
                    archived = false
                    obj("thread" to obj("id" to "native", "cwd" to "/work"))
                }
                else -> error("意外的宿主请求")
            }
        }
        val carrier = CodexSessionCarrier(channel)
        val workspace = carrier.workspaces().single()
        assertEquals("native", carrier.sessions(workspace, PageRequest()).items.single().id)
        carrier.archive("native", true)
        val reopened = CodexSessionCarrier(channel)
        val reopenedWorkspace = reopened.workspaces().single()
        val active = reopened.sessions(reopenedWorkspace, PageRequest())
        assertTrue(active.items.isEmpty())
        val archive = reopened.sessions(reopenedWorkspace, PageRequest(cursor = checkNotNull(active.nextCursor)))
        assertEquals("native", archive.items.single().id)
        assertTrue(archive.items.single().archived)
        reopened.archive("native", false)
        assertEquals(false, reopened.sessions(reopenedWorkspace, PageRequest()).items.single().archived)
    }

    @Test fun `Codex 接受原生空归档回执并拒绝失败对象`() = runTest {
        val channel = Channel()
        val carrier = CodexSessionCarrier(channel)
        channel.result = { _, _ -> obj() }
        carrier.archive("native", true)

        val error = obj("code" to "CODEX_THREAD_BUSY", "message" to "任务仍在执行")
        for (response in listOf(obj("ok" to false), obj("error" to error))) {
            channel.result = { _, _ -> response }
            assertFailsWith<RemoteSessionException> { carrier.archive("native", true) }
        }
        channel.result = { _, _ -> obj("thread" to obj("id" to "native"), "error" to error) }
        assertFailsWith<RemoteSessionException> { carrier.archive("native", false) }
    }

    @Test fun `Codex 明确拒绝改名时即使原名相同也保留原因且不再读回`() = runTest {
        val channel = Channel()
        val carrier = CodexSessionCarrier(channel)
        val error = obj("code" to "CODEX_THREAD_BUSY", "message" to "任务仍在执行")
        for ((reply, code) in listOf(obj("error" to error) to "CODEX_THREAD_BUSY",
            obj("ok" to false) to "REMOTE_RENAME_NOT_CONFIRMED")) {
            channel.result = { _, request ->
                if (request.text("method") == "thread/name/set") reply
                else obj("thread" to obj("id" to "native", "name" to "原标题"))
            }
            val failure = assertFailsWith<RemoteSessionException> { carrier.rename("native", "原标题") }
            assertEquals(code, failure.code)
            assertEquals(RemoteDeliveryOutcome.REJECTED, failure.deliveryOutcome)
        }
        assertEquals(listOf("thread/name/set", "thread/name/set"), channel.calls.map { it.second.text("method") })
    }

    @Test fun `Codex 改名仅在原生线程读回匹配时成功且不会重复写入`() = runTest {
        val channel = Channel()
        val carrier = CodexSessionCarrier(channel)
        var savedTitle = "新标题"
        channel.result = { method, request ->
            assertEquals("codex.app.call", method)
            when (request.text("method")) {
                "thread/name/set" -> {
                    assertEquals(obj("threadId" to "native", "name" to "新标题"), request.at("params"))
                    obj()
                }
                "thread/read" -> {
                    assertEquals(obj("threadId" to "native"), request.at("params"))
                    obj("thread" to obj("id" to "native", "name" to savedTitle))
                }
                else -> error("意外的宿主请求")
            }
        }
        carrier.rename("native", "新标题")
        savedTitle = "原标题"
        assertEquals("REMOTE_RENAME_NOT_CONFIRMED", assertFailsWith<RemoteSessionException> {
            carrier.rename("native", "新标题")
        }.code)
        assertEquals(2, channel.calls.count { it.second.text("method") == "thread/name/set" })
    }

    @Test fun `ACP 在派发前拒绝非法请求标识和超长正文`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        for (id in listOf("", " ", "a".repeat(129), "a\rb", "a\nb", "a\u0000")) {
            val failure = assertFailsWith<RemoteSessionException> { carrier.prompt("native", id, text) }
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
        }
        val tooLong = obj("type" to "text", "text" to "字".repeat(262_145))
        val failure = assertFailsWith<RemoteSessionException> { carrier.prompt("native", "id", listOf(tooLong)) }
        assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
        assertTrue(channel.calls.isEmpty())
    }

    @Test fun `ACP 接受加载结果显式空身份并保留原会话校验`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        channel.result = { _, params -> when (params.text("method")) {
            "initialize" -> obj("capabilities" to obj("loadSession" to true))
            "session/load" -> obj("sessionId" to JsonValue.JNull)
            else -> error("意外请求")
        } }
        carrier.promptPreparation("existing")
        carrier.promptPreparation("existing")
        assertEquals(listOf("initialize", "session/load"), channel.calls.map { it.second.text("method") })
        channel.result = { _, _ -> obj("sessionId" to "different") }
        assertEquals("ACP_INVALID_SESSION", assertFailsWith<RemoteSessionException> {
            carrier.promptPreparation("other")
        }.code)
    }

    @Test fun `ACP 订阅结束与在途加载交错时同一会话不能并发加载`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        val release = CompletableDeferred<Unit>()
        var loads = 0
        channel.result = { _, params -> when (params.text("method")) {
            "initialize" -> obj("capabilities" to obj("loadSession" to true))
            "session/load" -> obj().also { loads++; release.await() }
            else -> obj()
        } }
        val first = async { carrier.promptPreparation("native") }
        runCurrent()
        assertEquals(1, loads)
        carrier.follow("native").first()
        val next = async { carrier.promptPreparation("native") }
        runCurrent()
        assertEquals(1, loads)
        release.complete(Unit)
        first.await()
        next.await()
        assertEquals(2, loads)
    }

    @Test fun `ACP 分片准备失败明确未发送且保留宿主错误`() = runTest {
        for (stage in listOf("open", "chunk")) {
            val channel = Channel()
            val carrier = AcpSessionCarrier(channel, "hermes")
            channel.result = { method, _ ->
                if (method.endsWith(".$stage")) throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN)
                obj()
            }
            val failure = assertFails { carrier.prompt("native", "id", image) }
            val status = (failure as? RemoteSessionException)?.deliveryOutcome ?: (failure as RemoteRpcException).deliveryOutcome
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, status)
            assertEquals("RPC_TIMEOUT", failure.conversationFailure()?.code)
            assertEquals("agent.acp.transfer.close", channel.calls.last().first)
            assertTrue(channel.calls.none { it.first.endsWith(".commit") })
        }
    }

    @Test fun `所有 ACP 后端的宿主提交找不到分片时提示词尚未发送`() = runTest {
        for (backend in listOf("hermes", "antigravity", "kimi", "opencode")) {
            val channel = Channel()
            channel.result = { method, _ ->
                if (method.endsWith(".commit")) throw RemoteRpcException("TRANSFER_NOT_FOUND", origin = RemoteRpcFailureOrigin.REMOTE)
                obj()
            }
            val failure = assertFailsWith<RemoteRpcException> { AcpSessionCarrier(channel, backend).prompt("native", "id", image) }
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
            assertEquals("TRANSFER_NOT_FOUND", failure.code)
        }
    }

    @Test fun `清理分片的网络异常不覆盖尚未提交的失败或已经收到的回执`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        var failOpen = true
        channel.result = { method, _ ->
            when {
                failOpen && method.endsWith(".open") -> throw IOException("open")
                method.endsWith(".close") -> throw IOException("close")
                method.endsWith(".commit") -> obj("kind" to "inline", "response" to obj("accepted" to true))
                else -> obj()
            }
        }
        val failure = assertFailsWith<RemoteSessionException> { carrier.prompt("native", "first", image) }
        assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
        assertEquals("open", failure.cause?.message)
        failOpen = false
        assertEquals(true, carrier.prompt("native", "second", image).flag("accepted"))
    }

    @Test fun `Codex 切回空线程时复用原生身份且按宿主限制读取首屏`() = runTest {
        val requests = mutableListOf<JsonValue>()
        val carrier = CodexSessionCarrier(CodexHistoryChannel { params ->
            requests += params
            obj("cursor" to -1, "records" to emptyList<JsonValue>(), "hasMore" to false)
        })
        repeat(2) {
            carrier.follow(CODEX_HISTORY_TEST_THREAD).first()
            val limit = if (it == 0) 500 else 0
            val page = carrier.history(CODEX_HISTORY_TEST_THREAD, PageRequest(limit = limit))
            assertTrue(page.historyAvailable && page.records.isEmpty())
        }
        assertEquals(listOf(200L, 1L), requests.map { it.number("maxMessages") })
    }

    @Test fun `Codex 读取历史及开流前校验线程标识`() = runTest {
        val channel = Channel()
        val carrier = CodexSessionCarrier(channel)
        for (blank in listOf("", "   ")) {
            assertFailsWith<RemoteSessionException> { carrier.history(blank, PageRequest()) }
            assertFailsWith<RemoteSessionException> { carrier.follow(blank).first() }
        }
        assertTrue(channel.calls.isEmpty())
    }
}
