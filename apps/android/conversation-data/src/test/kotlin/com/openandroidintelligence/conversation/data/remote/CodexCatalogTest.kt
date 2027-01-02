package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class CodexCatalogTest : RemoteRepositoryFixture() {
    private val work = RemoteWorkspace(AgentEndpoint(key("work", "codex"), "work"), "/work")
    private val nativeKey = RemoteLocalIds.encode("native")
    private class Host(vararg features: String) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("codex.appserver.v1", *features)
        override val events = emptyFlow<RemoteRpcEvent>()
        val requests = mutableListOf<Pair<String, JsonValue?>>()
        var replies: (String) -> JsonValue = { error("不应发出调用") }
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            assertEquals("codex.app.call", method)
            val action = params.requiredText("method")
            requests += action to params.at("params")
            return replies(action)
        }
        override suspend fun close() = Unit
    }

    @Test fun `Codex 用当前线程读取电脑已启用的技能`() = runTest {
        val host = Host("codex.commands.v1")
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { nativeKey })
        try {
            host.replies = { obj("names" to listOf("tdd", "review"), "truncated" to false) }
            val catalog = repo.commandCatalog.get("work", "zh-CN", nativeKey)
            assertEquals(listOf("\$tdd", "\$review"), catalog.commands.filter { it.trigger == CommandTrigger.SKILL }.map { it.command })
            assertEquals(listOf("dsh/skills"), host.requests.map { it.first })
            assertEquals(obj("threadId" to "native"), host.requests.single().second)
        } finally { repo.close() }
    }

    @Test fun `连接只展示已支持命令，未知命令允许按正文发送`() = runTest {
        val host = Host("codex.commands.v1", "workspace.git.read.v1")
        host.replies = { obj("names" to emptyList<String>(), "truncated" to false) }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { nativeKey })
        try {
            val items = repo.commandCatalog.forInput("work", "zh-CN", nativeKey)
            assertEquals(listOf("/permission", "/status", "/fork", "/goal", "/diff", "/compact", "/review", "/skills"),
                items.commands.map { it.command })
            assertTrue(repo.commandCatalog.handlesCommand("/goal pause"))
            assertFalse(repo.commandCatalog.handlesCommand("/goals"))
            assertFalse(repo.commandCatalog.handlesCommand("\$review"))
        } finally { repo.close() }
    }

    @Test fun `新草稿只借同目录会话读技能，替换快照时不留已停用项`() = runTest {
        val host = Host("codex.commands.v1")
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { null })
        var enabled = listOf("tdd")
        host.replies = { method ->
            when (method) {
                "thread/list" -> obj("data" to listOf(
                    obj("id" to "same", "cwd" to "/work", "createdAt" to 1, "updatedAt" to 2),
                    obj("id" to "other", "cwd" to "/work/other", "createdAt" to 1, "updatedAt" to 3)))
                "dsh/skills" -> obj("names" to enabled, "truncated" to false)
                else -> error("补全不应改变会话")
            }
        }
        try {
            repo.listConversations(scope, PageRequest())
            // 页面订阅和首次查询同时启动时，同一参考会话只须读取一次。
            val watch = backgroundScope.launch { repo.commandCatalog.observe("work", null).collect {} }
            testScheduler.runCurrent()
            val first = repo.commandCatalog.get("work", "zh-CN", null)
            testScheduler.runCurrent()
            watch.cancel()
            assertEquals(1, host.requests.count { it.first == "dsh/skills" })
            assertEquals(obj("threadId" to "same"), host.requests.last().second)
            assertTrue(first.commands.any { it.command == "\$tdd" })
            enabled = emptyList()
            val refreshed = repo.commandCatalog.get("work", "zh-CN", null)
            assertEquals(SkillAvailability.EMPTY, refreshed.skillAvailability)
            assertFalse(refreshed.commands.any { it.trigger == CommandTrigger.SKILL })
        } finally { repo.close() }
    }

    @Test fun `技能失败保留可用斜杠命令，重试能读到截断的目录`() = runTest {
        val host = Host("codex.commands.v1")
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { nativeKey })
        try {
            host.replies = { throw RemoteRpcException("AUTH_REQUIRED") }
            val failed = repo.commandCatalog.get("work", "zh-CN", nativeKey)
            assertEquals(SkillAvailability.FAILED, failed.skillAvailability)
            assertEquals("AUTH_REQUIRED", failed.skillFailure)
            assertTrue(failed.commands.any { it.command == "/status" })
            host.replies = { obj("names" to listOf("tdd"), "truncated" to true) }
            val loaded = repo.commandCatalog.get("work", "zh-CN", nativeKey)
            assertTrue(loaded.skillsTruncated)
            assertNull(loaded.skillFailure)
        } finally { repo.close() }
    }

    @Test fun `草稿读取会话列表失败须保留错误，重试可以直接读到技能`() = runTest {
        val host = Host("codex.commands.v1")
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { null })
        try {
            host.replies = { throw RemoteRpcException("AUTH_REQUIRED") }
            val catalog = repo.commandCatalog.get("work", "zh-CN", null)
            assertEquals(SkillAvailability.FAILED, catalog.skillAvailability)
            assertEquals("AUTH_REQUIRED", catalog.skillFailure)
            assertTrue(catalog.commands.any { it.command == "/status" })
            host.replies = { method ->
                when (method) {
                    "thread/list" -> obj("data" to listOf(obj("id" to "one", "cwd" to "/work", "createdAt" to 1, "updatedAt" to 2)))
                    "dsh/skills" -> obj("names" to listOf("tdd"), "truncated" to false)
                    else -> error("草稿只能读取会话和技能")
                }
            }
            val retry = repo.commandCatalog.get("work", "zh-CN", null)
            assertTrue(retry.commands.any { it.command == "\$tdd" })
            assertEquals(listOf("thread/list", "thread/list", "dsh/skills"), host.requests.map { it.first })
        } finally { repo.close() }
    }

    @Test fun `草稿先打开时首页晚到自动刷新技能，不等待用户再次输入`() = runTest {
        val host = Host("codex.commands.v1")
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { null })
        var waiting = true
        host.replies = { method ->
            when (method) {
                "thread/list" -> if (waiting) obj("data" to emptyList<JsonValue>()) else obj("data" to listOf(obj("id" to "one", "cwd" to "/work", "createdAt" to 1, "updatedAt" to 2)))
                "dsh/skills" -> obj("names" to listOf("tdd"), "truncated" to false)
                else -> error("只读目录不应调用其他方法")
            }
        }
        try {
            val catalog = repo.commandCatalog.get("work", "zh-CN", null)
            assertTrue(catalog.commands.any { it.command == "/skills" })
            waiting = false
            val observed = async { kotlinx.coroutines.withTimeoutOrNull(3000) {
                repo.commandCatalog.observe("work", null).first { it.commands.any { item -> item.command == "\$tdd" } }
            } }
            repo.listConversations(scope, PageRequest())
            assertNotNull(observed.await())
        } finally { repo.close() }
    }

    @Test fun `宿主明确拒绝技能方法后仅撤下该项且不再探测`() = runTest {
        val host = Host("codex.commands.v1")
        host.replies = { throw RemoteRpcException("METHOD_NOT_ALLOWED", RemoteDeliveryOutcome.REJECTED) }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { nativeKey })
        try {
            val catalog = repo.commandCatalog.get("work", "zh-CN", nativeKey)
            assertEquals(SkillAvailability.UNSUPPORTED, catalog.skillAvailability)
            assertFalse(catalog.commands.any { it.command == "/skills" })
            assertTrue(catalog.commands.any { it.command == "/review" })
            assertEquals("COMMAND_UNSUPPORTED", repo.commandCatalog.commandError("/skills"))
            assertEquals("COMMAND_INVALID_ARGUMENT", repo.commandCatalog.commandError("/review extra"))
            repo.commandCatalog.get("work", "zh-CN", nativeKey)
            assertEquals(1, host.requests.size)
        } finally { repo.close() }
    }
}
