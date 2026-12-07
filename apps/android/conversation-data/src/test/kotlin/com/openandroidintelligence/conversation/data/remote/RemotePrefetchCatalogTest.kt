package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemotePrefetchCatalogTest {
    @Test fun `ACP 目录根据已宣告的协议能力续读超过百条的工作区`() = runTest {
        val host = CatalogHost(paged = true)
        val catalog = RemotePrefetchCatalog(AcpSessionCarrier(host, "pi"))
        val workspace = catalog.workspaces().single()
        var cursor: String? = null
        val ids = mutableListOf<String>()
        repeat(6) {
            val page = catalog.sessions(workspace, cursor)
            ids += page.items.map { it.id }
            cursor = page.nextCursor
        }
        assertNull(cursor)
        assertEquals((0..119).map { "session-$it" }.filterNot { it == "session-0" }, ids)
        assertEquals(listOf(0L, 20L, 40L, 60L, 80L, 100L), host.offsets)
    }

    @Test fun `旧 ACP 每批只读取一次工作区目录并在本地分页`() = runTest {
        val host = CatalogHost(paged = false)
        val catalog = RemotePrefetchCatalog(AcpSessionCarrier(host, "pi"))
        val workspace = catalog.workspaces().single()
        val first = catalog.sessions(workspace, null)
        val next = catalog.sessions(workspace, first.nextCursor)
        assertEquals("session-1", first.items.first().id)
        assertEquals("session-21", next.items.first().id)
        assertEquals(listOf<Long?>(null), host.offsets)
    }

    private class CatalogHost(paged: Boolean) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.pi.v1") +
            if (paged) setOf("agent.acp.session.tools.v1") else emptySet()
        override val events = emptyFlow<RemoteRpcEvent>()
        val offsets = mutableListOf<Long?>()

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            assertEquals("agent.acp.call", method)
            val args = requireNotNull(params.at("params"))
            assertEquals("pi", args.text("backend"))
            return when (params.text("method")) {
                "dsh/workspaceList" -> JsonValue.JArray(listOf(obj("path" to "/workspace")))
                "dsh/sessionList" -> sessionList(args)
                else -> error("未预期的 ACP 请求 ${params.text("method")}")
            }
        }

        override suspend fun close() = Unit

        private fun sessionList(args: JsonValue): JsonValue {
            assertEquals("/workspace", args.text("path"))
            assertEquals(false, args.flag("prewarm"))
            val offset = args.number("offset").also { offsets.add(it) }
            val start = offset?.toInt() ?: 0
            val limit = requireNotNull(args.number("limit")).toInt()
            val end = (start + limit).coerceAtMost(120)
            val entries = (start until end).map {
                obj("conversationId" to "session-$it", "updatedAt" to 1_800_000_000_000L - it,
                    "cwd" to if (it == 0) "/other-workspace" else "/workspace")
            }
            return if (offset == null) obj("items" to entries) else obj("items" to entries, "hasMore" to (end < 120))
        }
    }
}
