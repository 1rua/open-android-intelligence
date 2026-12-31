package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class AcpCommandPreparationTest : RemoteRepositoryFixture() {
    @Test fun `仅声明加载能力时输入斜杠重新读取当前会话命令且不接管后台会话`() = runTest {
        val host = CommandHost(obj("loadSession" to true))
        val active = RemoteLocalIds.encode("selected")
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), host.workspace, backgroundScope, { active })
        try {
            repo.listConversations(scope, PageRequest())
            repo.commandCatalog.get("work", "zh-CN", active)
            repo.commandCatalog.forInput("work", "zh-CN", RemoteLocalIds.encode("other"))
            assertEquals(emptyList<String>(), host.loaded)
            val commands = repo.commandCatalog.forInput("work", "zh-CN", active)
            assertEquals(listOf("/inspect"), commands.commands.map { it.command })
            assertEquals(listOf("selected"), host.loaded)
        } finally {
            repo.close()
        }
    }

    @Test fun `仅返回技能时只加载前台会话补齐斜杠且订阅保留同名技能`() = runTest {
        val host = CommandHost(obj("methods" to listOf("session/load", "dsh/sessionCommands")))
        host.initial = obj("skills" to listOf(obj("name" to "inspect")))
        val active = RemoteLocalIds.encode("selected")
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), host.workspace, backgroundScope, { active })
        try {
            repo.listConversations(scope, PageRequest())
            val other = repo.commandCatalog.forInput("work", "zh-CN", RemoteLocalIds.encode("other"))
            assertEquals(listOf("\$inspect"), other.commands.map { it.command })
            assertEquals(emptyList<String>(), host.loaded)
            val updated = repo.commandCatalog.forInput("work", "zh-CN", active)
            assertEquals(listOf("/inspect", "\$inspect"), updated.commands.map { it.command })
            assertEquals(listOf("selected"), host.loaded)
            assertEquals(updated, repo.commandCatalog.observe("work", active).first())
            // 明确返回独立技能空目录时不保留先前的技能。
            host.afterLoad = obj("commands" to listOf(obj("name" to "review")), "skills" to emptyList<JsonValue>())
            assertEquals(listOf("/review"), repo.commandCatalog.get("work", "zh-CN", active).commands.map { it.command })
        } finally {
            repo.close()
        }
    }

    @Test fun `方法清单不含命令时不为斜杠额外加载会话`() = runTest {
        val host = CommandHost(obj("methods" to listOf("session/load")))
        val active = RemoteLocalIds.encode("selected")
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), host.workspace, backgroundScope, { active })
        try {
            assertEquals(emptyList<String>(), repo.commandCatalog.forInput("work", "zh-CN", active).commands.map { it.command })
            assertEquals(emptyList<String>(), host.loaded)
        } finally {
            repo.close()
        }
    }

    private inner class CommandHost(
        val declared: JsonValue,
        val workspace: RemoteWorkspace = RemoteWorkspace(AgentEndpoint(key("work"), "work"), "/work"),
    ) : RemoteRpcChannel by RepositoryTestCarrier(workspace).channel {
        override val capabilities = setOf("agent.acp.v1", "agent.acp.hermes.v1")
        val loaded = mutableListOf<String>()
        var initial = obj("commands" to emptyList<JsonValue>())
        var afterLoad = obj("commands" to listOf(obj("name" to "inspect")))
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            val id = params.at("params")?.text("sessionId")
            return when (val name = params.requiredText("method")) {
                "dsh/sessionList" -> obj("items" to listOf("selected", "other").map { obj("conversationId" to it) })
                "initialize" -> obj("capabilities" to declared)
                "session/load" -> obj("sessionId" to id).also { loaded += requireNotNull(id) }
                "dsh/sessionCommands" -> if (id in loaded) afterLoad else initial
                else -> error(name)
            }
        }
    }
}
