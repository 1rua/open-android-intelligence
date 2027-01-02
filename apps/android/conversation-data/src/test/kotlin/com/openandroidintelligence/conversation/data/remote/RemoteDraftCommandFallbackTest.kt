package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteDraftCommandFallbackTest : RemoteRepositoryFixture() {
    @Test fun `旧版 ACP 草稿只发送严格历史协议允许的会话和后端标识`() = runTest {
        val host = AcpHost(emptyList())
        host.history = { obj("events" to emptyList<JsonValue>(), "commands" to listOf(obj("name" to "inspect"))) }
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), host.workspace, backgroundScope, { null })
        try {
            repo.listConversations(scope, PageRequest())
            assertEquals("/inspect", repo.commandCatalog.forInput("work", "zh-CN", null).commands.single().command)
            assertEquals(obj("sessionId" to "own", "backend" to "hermes"), host.historyParams)
            assertEquals(listOf("dsh/sessionList", "dsh/sessionHistory"), host.calls)
        } finally {
            repo.close()
        }
    }

    @Test fun `会话工具和历史分页各自决定草稿可用的历史参数`() = runTest {
        val tools = "agent.acp.session.tools.v1"
        val page = "agent.acp.history.page.v1"
        val base = obj("sessionId" to "own", "backend" to "hermes")
        for ((flags, extra) in listOf(
            setOf(tools) to obj("workspacePath" to "/work"),
            setOf(page) to obj("maxMessages" to 1),
            setOf(tools, page) to obj("workspacePath" to "/work", "maxMessages" to 1),
        )) {
            val host = AcpHost(emptyList(), extraCapabilities = flags)
            val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), host.workspace, backgroundScope, { null })
            try {
                repo.listConversations(scope, PageRequest())
                repo.prewarmDraftModels()
                assertEquals((base.fields + extra.fields).toMap(), (host.historyParams as JsonValue.JObject).fields.toMap())
            } finally {
                repo.close()
            }
        }
    }

    @Test fun `隔离历史保留独立技能和各类命令目录中的同名斜杠命令`() = runTest {
        val skills = listOf(obj("name" to "inspect"))
        for (field in listOf(null, "commands", "availableCommands", "items")) {
            val host = AcpHost(emptyList())
            host.history = {
                val fields = mutableListOf<Pair<String, Any>>("events" to emptyList<JsonValue>(), "skills" to skills)
                if (field != null) fields += field to listOf(obj("name" to "inspect"))
                obj(*fields.toTypedArray())
            }
            val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), host.workspace, backgroundScope, { null })
            try {
                repo.listConversations(scope, PageRequest())
                val catalog = repo.commandCatalog.get("work", "zh-CN", null)
                val expected = if (field == null) listOf("\$inspect") else listOf("/inspect", "\$inspect")
                assertEquals(expected, catalog.commands.map { it.command })
                assertEquals(listOf("dsh/sessionList", "dsh/sessionHistory"), host.calls)
            } finally {
                repo.close()
            }
        }
    }

    @Test fun `ACP 空白草稿从隔离历史取目录且不认领旧会话`() = runTest {
        val host = AcpHost(listOf("dsh/sessionCommands", "dsh/sessionModes", "session/set_mode"))
        host.history = {
            obj("events" to emptyList<JsonValue>(), "commands" to listOf(obj("name" to "inspect")),
                "models" to obj("current" to obj("provider" to "hermes", "model" to "old"),
                    "groups" to listOf(obj("id" to "hermes", "models" to listOf(obj("id" to "chosen"))))),
                "modes" to obj("currentModeId" to "old", "availableModes" to listOf(obj("id" to "review", "name" to "审阅"))))
        }
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), host.workspace, backgroundScope, { null })
        try {
            repo.listConversations(scope, PageRequest())
            assertEquals("/inspect", repo.commandCatalog.get("work", "zh-CN", null).commands.single().command)
            repo.prewarmDraftModels()
            repo.prewarmDraftPermission()
            assertEquals(listOf("chosen"), repo.metadata.draftModels?.models?.map { it.key.modelId })
            assertEquals(listOf("review"), repo.metadata.draftPermission?.options?.map { it.value })
            assertNull(repo.metadata.draftModels?.selected)
            assertNull(repo.metadata.draftPermission?.currentPreset)
            assertEquals(listOf("dsh/sessionList", "dsh/sessionHistory", "initialize"), host.calls)
            // 显式打开真实会话后，新目录覆盖冷草稿借用的旧目录，当前模型仍不外泄。
            host.models = {
                obj("current" to obj("provider" to "hermes", "model" to "fresh"),
                    "groups" to listOf(obj("id" to "hermes", "models" to listOf(obj("id" to "fresh")))))
            }
            repo.modelCatalog(RemoteLocalIds.encode("own"))
            repo.prewarmDraftModels()
            assertEquals(listOf("fresh"), repo.metadata.draftModels?.models?.map { it.key.modelId })
            assertNull(repo.metadata.draftModels?.selected)
            assertEquals("dsh/sessionModels", host.calls.last())
        } finally {
            repo.close()
        }
    }

    @Test fun `无缓存旧版 Codex 草稿不依赖会话首页也能列出基础操作`() = runTest {
        val work = RemoteWorkspace(AgentEndpoint(key("work", "codex"), "work"), "/work")
        val host = object : RemoteRpcChannel by RepositoryTestCarrier(work).channel {
            override val capabilities = setOf("codex.appserver.v1")
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { null })
        try {
            val commands = repo.commandCatalog.forInput("work", "zh-CN", null).commands
            assertEquals(listOf("/permission", "/status", "/fork", "/goal"), commands.map { it.command })
        } finally { repo.close() }
    }

    @Test fun `无缓存 Harness 草稿保留旧宿主仍支持的命令或技能`() = runTest {
        for (code in listOf("METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND")) {
            verifyCatalog("skills/list", code, listOf("/check"))
            verifyCatalog("commands/list", code, listOf("\$inspect"))
        }
    }

    @Test fun `ACP 草稿目录首次为空时命令重试补上新出现的模型并忽略历史当前值`() = runTest {
        val host = AcpHost(emptyList())
        host.history = { obj("events" to emptyList<JsonValue>(), "models" to obj("groups" to emptyList<JsonValue>())) }
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), host.workspace, backgroundScope, { null })
        try {
            repo.listConversations(scope, PageRequest())
            repo.prewarmDraftModels()
            assertEquals(emptyList<String>(), repo.metadata.draftModels?.models.orEmpty().map { it.key.modelId })
            repo.commandCatalog.get("work", "zh-CN", null)
            host.history = {
                obj("events" to emptyList<JsonValue>(), "commands" to listOf(obj("name" to "inspect")),
                    "models" to obj("current" to obj("provider" to "hermes", "model" to "old"),
                        "groups" to listOf(obj("id" to "hermes", "models" to listOf(obj("id" to "fresh"))))))
            }
            repo.commandCatalog.forInput("work", "zh-CN", null)
            assertEquals(listOf("fresh"), repo.metadata.draftModels?.models?.map { it.key.modelId })
            assertNull(repo.metadata.draftModels?.selected)
            assertEquals(listOf("dsh/sessionList", "dsh/sessionHistory", "dsh/sessionHistory"), host.calls)
        } finally {
            repo.close()
        }
    }

    @Test fun `Harness 草稿缓存只有技能时输入斜杠应重新查询并保留技能`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("work", "harness"), "work"), "/work")
        var ready = false
        val host = object : RemoteRpcChannel by RepositoryTestCarrier(workspace).channel {
            override val capabilities = setOf("harness.remote.v3")
            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
                when (val name = params.requiredText("endpoint")) {
                    "commands/list" -> obj("items" to if (ready) listOf(obj("name" to "check")) else emptyList())
                    "skills/list" -> obj("skills" to listOf(obj("name" to "check")))
                    else -> error(name)
                }
        }
        val repo = RemoteConversationRepository(HarnessSessionCarrier(host), workspace, backgroundScope, { null })
        try {
            repo.firstSessionPage.value = RemoteSessionPage(listOf(RemoteSessionRow("own", "", 0, 1)))
            assertEquals(listOf("\$check"), repo.commandCatalog.get("work", "zh-CN", null).commands.map { it.command })
            ready = true
            val updated = repo.commandCatalog.forInput("work", "zh-CN", null)
            assertEquals(listOf("/check", "\$check"), updated.commands.map { it.command })
            assertEquals(updated, repo.commandCatalog.observe("work", null).first())
        } finally {
            repo.close()
        }
    }

    @Test fun `草稿缓存只有技能时输入斜杠重新读取隔离历史并保留技能`() = runTest {
        val host = AcpHost(emptyList())
        host.history = { obj("events" to emptyList<JsonValue>(), "skills" to listOf(obj("name" to "check"))) }
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), host.workspace, backgroundScope, { null })
        try {
            repo.listConversations(scope, PageRequest())
            repeat(2) {
                assertEquals(listOf("\$check"), repo.commandCatalog.get("work", "zh-CN", null).commands.map { it.command })
            }
            host.history = { obj("events" to emptyList<JsonValue>(), "commands" to listOf(obj("name" to "check"))) }
            val updated = repo.commandCatalog.forInput("work", "zh-CN", null)
            assertEquals(listOf("/check", "\$check"), updated.commands.map { it.command })
            assertEquals(updated, repo.commandCatalog.observe("work", null).first())
            assertEquals(listOf("dsh/sessionList", "dsh/sessionHistory", "dsh/sessionHistory"), host.calls)
        } finally {
            repo.close()
        }
    }

    @Test fun `ACP 空白草稿首次目录为空时重新打开命令可读到新目录`() = runTest {
        val host = AcpHost(emptyList())
        val carrier = AcpSessionCarrier(host, "hermes")
        val repo = RemoteConversationRepository(carrier, host.workspace, backgroundScope, { null })
        try {
            repo.listConversations(scope, PageRequest())
            assertEquals(emptyList<String>(), repo.commandCatalog.get("work", "zh-CN", null).commands.map { it.command })
            assertEquals(listOf("dsh/sessionList", "dsh/sessionHistory"), host.calls)
            host.history = { obj("events" to emptyList<JsonValue>(), "commands" to listOf(obj("name" to "inspect"))) }
            assertEquals(listOf("/inspect"), repo.commandCatalog.forInput("work", "zh-CN", null).commands.map { it.command })
            assertEquals(listOf("dsh/sessionList", "dsh/sessionHistory", "dsh/sessionHistory"), host.calls)
        } finally {
            repo.close()
        }
    }

    @Test fun `ACP 隔离历史拒绝超时和目录格式错误均可见且允许重试`() = runTest {
        val host = AcpHost(listOf("dsh/sessionCommands"))
        val carrier = AcpSessionCarrier(host, "hermes")
        val repo = RemoteConversationRepository(carrier, host.workspace, backgroundScope, { null })
        try {
            repo.listConversations(scope, PageRequest())
            suspend fun read() = repo.commandCatalog.get("work", "zh-CN", null).commands.map { it.command }
            for (code in listOf("METHOD_NOT_ALLOWED", "RPC_TIMEOUT")) {
                host.history = { throw RemoteRpcException(code) }
                assertEquals(code, assertFailsWith<RemoteRpcException> { read() }.code)
            }
            host.history = { obj("events" to emptyList<JsonValue>(), "commands" to "invalid") }
            assertEquals("REMOTE_INVALID_COMMAND_CATALOG", assertFailsWith<RemoteSessionException> { read() }.code)
            host.history = { obj("events" to emptyList<JsonValue>(), "commands" to listOf(obj("name" to "inspect"))) }
            assertEquals(listOf("/inspect"), read())
        } finally {
            repo.close()
        }
    }

    private inner class AcpHost(
        val methods: List<String>,
        val workspace: RemoteWorkspace = RemoteWorkspace(AgentEndpoint(key("/work", "hermes"), "work"), "/work"),
        extraCapabilities: Set<String> = emptySet(),
    ) : RemoteRpcChannel by RepositoryTestCarrier(workspace).channel {
        override val capabilities = setOf("agent.acp.v1", "agent.acp.hermes.v1") + extraCapabilities
        val calls = mutableListOf<String>()
        var reply: () -> JsonValue = { throw RemoteRpcException("METHOD_NOT_ALLOWED") }
        var historyParams: JsonValue? = null
        var history: () -> JsonValue = { obj("events" to emptyList<JsonValue>()) }
        var models: () -> JsonValue = { error("空白草稿不能主动查询旧会话模型") }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            val name = params.requiredText("method")
            calls += name
            return when (name) {
                "dsh/sessionList" -> obj("items" to listOf(obj("conversationId" to "own")))
                "initialize" -> obj("capabilities" to obj("methods" to methods))
                "dsh/sessionCommands" -> reply()
                "dsh/sessionHistory" -> history().also { historyParams = params.at("params") }
                "dsh/sessionModels" -> models()
                else -> error(name)
            }
        }
    }

    private suspend fun TestScope.verifyCatalog(missing: String, missingCode: String, expected: List<String>) {
        val workspace = RemoteWorkspace(AgentEndpoint(key("work", "harness"), "work"), "/work")
        var failure = "AUTH_REQUIRED"
        val host = object : RemoteRpcChannel by RepositoryTestCarrier(workspace).channel {
            override val capabilities = setOf("harness.remote.v3", "codex.appserver.v1")

            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
                val name = params.text("endpoint") ?: params.requiredText("method")
                if (name != missing) return if (name == "commands/list") obj("items" to listOf(obj("name" to "check")))
                    else obj("skills" to listOf(obj("name" to "inspect")))
                if (failure == "malformed") return obj("items" to "invalid")
                val outcome = if (failure == "RPC_TIMEOUT") RemoteDeliveryOutcome.UNKNOWN else RemoteDeliveryOutcome.REJECTED
                throw RemoteRpcException(failure, outcome)
            }
        }
        val carrier = HarnessSessionCarrier(host)
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { null })
        try {
            repo.firstSessionPage.value = RemoteSessionPage(listOf(RemoteSessionRow("own", "", 0, 1)))
            suspend fun read() = repo.commandCatalog.get("work", "zh-CN", null).commands.map { it.command }
            for (code in listOf("AUTH_REQUIRED", "RPC_TIMEOUT", "TRANSPORT_CLOSED")) {
                failure = code
                assertEquals(code, assertFailsWith<RemoteRpcException> { read() }.code)
            }
            failure = "malformed"
            assertEquals("REMOTE_INVALID_COMMAND_CATALOG", assertFailsWith<RemoteSessionException> { read() }.code)
            failure = missingCode
            assertEquals(expected, read())
        } finally {
            repo.close()
        }
    }
}
