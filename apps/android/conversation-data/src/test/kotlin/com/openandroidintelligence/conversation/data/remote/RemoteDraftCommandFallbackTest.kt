package com.openandroidintelligence.conversation.data.remote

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
