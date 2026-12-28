package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteDraftCommandFallbackTest : RemoteRepositoryFixture() {
    @Test fun `无缓存 Codex 草稿在旧宿主缺少技能扩展时返回空目录`() = runTest {
        for (code in listOf("METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND")) {
            verifyCatalog("codex", "skills/list", code, emptyList())
        }
    }

    @Test fun `无缓存 Harness 草稿保留旧宿主仍支持的命令或技能`() = runTest {
        for (code in listOf("METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND")) {
            verifyCatalog("harness", "skills/list", code, listOf("/check"))
            verifyCatalog("harness", "commands/list", code, listOf("\$inspect"))
        }
    }

    @Test fun `ACP 明确未声明命令方法时空白草稿无需调用旧宿主`() = runTest {
        val host = AcpHost(emptyList())
        val carrier = AcpSessionCarrier(host, "hermes")
        val repo = RemoteConversationRepository(carrier, host.workspace, backgroundScope, { null })
        try {
            repo.listConversations(scope, PageRequest())
            assertEquals(emptyList<String>(), repo.commandCatalog.get("work", "zh-CN", null).commands.map { it.command })
            assertEquals(listOf("dsh/sessionList", "initialize"), host.calls)
        } finally {
            repo.close()
        }
    }

    @Test fun `ACP 已声明命令接口时拒绝超时和格式错误均可见且允许重试`() = runTest {
        val host = AcpHost(listOf("dsh/sessionCommands"))
        val carrier = AcpSessionCarrier(host, "hermes")
        val repo = RemoteConversationRepository(carrier, host.workspace, backgroundScope, { null })
        try {
            repo.listConversations(scope, PageRequest())
            carrier.readQuickControlSnapshot("own")
            suspend fun read() = repo.commandCatalog.get("work", "zh-CN", null).commands.map { it.command }
            for (code in listOf("METHOD_NOT_ALLOWED", "RPC_TIMEOUT")) {
                host.reply = { throw RemoteRpcException(code) }
                assertEquals(code, assertFailsWith<RemoteRpcException> { read() }.code)
            }
            host.reply = { obj("commands" to "invalid") }
            assertEquals("REMOTE_INVALID_COMMAND_CATALOG", assertFailsWith<RemoteSessionException> { read() }.code)
            host.reply = { obj("commands" to listOf(obj("name" to "inspect"))) }
            assertEquals(listOf("/inspect"), read())
        } finally {
            repo.close()
        }
    }

    private inner class AcpHost(
        val methods: List<String>,
        val workspace: RemoteWorkspace = RemoteWorkspace(AgentEndpoint(key("work", "hermes"), "work"), "/work"),
    ) : RemoteRpcChannel by RepositoryTestCarrier(workspace).channel {
        override val capabilities = setOf("agent.acp.v1", "agent.acp.hermes.v1")
        val calls = mutableListOf<String>()
        var reply: () -> JsonValue = { throw RemoteRpcException("METHOD_NOT_ALLOWED") }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            val name = params.requiredText("method")
            calls += name
            return when (name) {
                "dsh/sessionList" -> obj("items" to listOf(obj("conversationId" to "own")))
                "initialize" -> obj("capabilities" to obj("methods" to methods))
                "dsh/sessionCommands" -> reply()
                else -> error(name)
            }
        }
    }

    private suspend fun TestScope.verifyCatalog(backend: String, missing: String, missingCode: String, expected: List<String>) {
        val workspace = RemoteWorkspace(AgentEndpoint(key("work", backend), "work"), "/work")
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
        val carrier = if (backend == "codex") CodexSessionCarrier(host) else HarnessSessionCarrier(host)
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
