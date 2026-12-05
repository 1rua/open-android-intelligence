package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationHistoryFailureException
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpFoldedHistoryInteropTest {
    @Test fun `从目录打开原生 Antigravity 历史恢复用户和助手正文`() = runTest {
        val page = openHistory("antigravity", fixture("antigravity-native-history.json"))
        assertTranscriptAndTool(page)
    }

    @Test fun `旧 Antigravity 会话标识依然能打开原生归档`() = runTest {
        val page = openHistory("antigravity", fixture("antigravity-native-history.json"), "acp:$ACP_FIXTURE_SESSION")
        assertTranscriptAndTool(page)
    }

    @Test fun `从目录打开 Pi 历史时接受 Host 截断重排后的事件序号`() = runTest {
        val page = openHistory("pi", fixture("pi-truncated-history.json"))
        assertTranscriptAndTool(page)
    }

    @Test fun `Pi 截断后的消息和工具仍排在本地缓存的旧轮次之后`() = runTest {
        val fixture = fixture("pi-truncated-history.json")
        val cached = openHistory("pi", fixture, responseKey = "previousHistory")
        val current = openHistory("pi", fixture)
        val messages = (cached.messages + current.messages).sortedBy { it.orderSequence }
        assertEquals(listOf("此前的请求。", "此前的回复。", "检查样例文件。", "样例有一行。"),
            messages.flatMap { it.parts.filterIsInstance<MessagePart.Text>() }.map { it.value })
        val tool = current.messages.flatMap { it.executionSteps }.single { it.toolName == "read" }
        assertEquals(10L, tool.orderSequence)
    }

    @Test fun `Pi 同页消息的截断幅度不一致时报告格式错误`() = runTest {
        val wire = Json.canonical(fixture("pi-truncated-history.json"))
            .replace("pi-history:$ACP_FIXTURE_SESSION:14", "pi-history:$ACP_FIXTURE_SESSION:15")
        val failure = assertFailsWith<ConversationHistoryFailureException> {
            openHistory("pi", RemoteWireJson.parse(wire))
        }
        assertEquals("REMOTE_INVALID_RESPONSE", failure.failure.code)
    }

    @Test fun `原生 Antigravity 只继承当前后端和当前会话的正文来源`() = runTest {
        val wire = Json.canonical(fixture("antigravity-native-history.json"))
        val foreignProvider = wire.replace("\"provider\":\"antigravity\"", "\"provider\":\"pi\"")
        val foreignSession = wire.replace("antigravity-history:$ACP_FIXTURE_SESSION:", "antigravity-history:other:")
        val session = "acp:$ACP_FIXTURE_SESSION"
        val provider = openHistory("antigravity", RemoteWireJson.parse(foreignProvider), session)
        val other = openHistory("antigravity", RemoteWireJson.parse(foreignSession), session)
        assertEquals(listOf("user" to "检查样例文件。"), provider.transcript())
        assertTrue(provider.messages.none { it.reasoning.isNotEmpty() })
        assertTrue(other.transcript().isEmpty())
    }

    private fun assertTranscriptAndTool(page: TimelinePage) {
        assertEquals(listOf("user" to "检查样例文件。", "assistant" to "样例有一行。"), page.transcript())
        assertEquals(listOf("先读取样例。"), page.messages.flatMap { it.reasoning }.map { it.text })
        val tool = page.messages.flatMap { it.executionSteps }.single { it.toolName == "read" }
        assertEquals("样例文件包含一行。", tool.output)
    }

    private fun TimelinePage.transcript() = messages.flatMap { message ->
        message.parts.filterIsInstance<MessagePart.Text>().map { message.sender to it.value }
    }

    private suspend fun TestScope.openHistory(
        backend: String,
        fixture: JsonValue,
        storedSessionId: String? = null,
        responseKey: String = "history",
    ): TimelinePage {
        val channel = AcpHistoryTestChannel(fixture.requiredObject(responseKey), backend = backend,
            requestedSession = storedSessionId ?: ACP_FIXTURE_SESSION, catalog = fixture.requiredObject("catalog"))
        val carrier = AcpSessionCarrier(channel, backend)
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null })
        try {
            val scope = ConversationScope("profile", "https://remote.example", "account", "install")
            val conversation = repository.listConversations(scope, PageRequest()).conversations.single()
            val id = storedSessionId?.let(RemoteLocalIds::encode) ?: conversation.id.value
            val page = repository.timeline(id, PageRequest())
            assertEquals(1, channel.historyReads)
            return page
        } finally {
            repository.close()
        }
    }

    private fun fixture(name: String): JsonValue =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("remote-acp-wire/$name"))
            .bufferedReader().use { RemoteWireJson.parse(it.readText()) }

    private fun JsonValue.requiredObject(key: String): JsonValue.JObject = requireNotNull(at(key) as? JsonValue.JObject)
}
