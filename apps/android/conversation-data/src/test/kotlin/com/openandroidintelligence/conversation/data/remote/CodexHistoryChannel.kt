package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals

internal const val CODEX_HISTORY_TEST_THREAD = "fixture-thread"

internal class CodexHistoryChannel(generation: Long = 1L, private val history: suspend (JsonValue) -> JsonValue) : RemoteRpcChannel {
    override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "channel", generation)
    override val capabilities = setOf("codex.appserver.v1")
    override val events = MutableSharedFlow<RemoteRpcEvent>()
    private var request: JsonValue? = null
    private lateinit var streamId: String

    suspend fun emitItem(item: JsonValue, completed: Boolean = true, turnId: String? = null) {
        val method = if (completed) "item/completed" else "item/started"
        val frame = obj("method" to method, "params" to obj("threadId" to CODEX_HISTORY_TEST_THREAD, "item" to item, "turnId" to turnId))
        events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to streamId, "frame" to frame)))
    }

    suspend fun emitTurnStarted(turnId: String) {
        val frame = obj("method" to "turn/started", "params" to obj("threadId" to CODEX_HISTORY_TEST_THREAD, "turn" to obj("id" to turnId)))
        events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to streamId, "frame" to frame)))
    }

    override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
        when (method) {
            "codex.app.stream.open" -> obj().also {
                assertEquals(CODEX_HISTORY_TEST_THREAD, params.text("threadId"))
                streamId = params.requiredText("streamId")
            }
            "codex.app.stream.close", "codex.app.transfer.open", "codex.app.transfer.close" -> obj()
            "codex.app.transfer.chunk" -> {
                request = RemoteWireJson.decode(Base64.getDecoder().decode(params.requiredText("data")))
                obj()
            }
            "codex.app.transfer.commit" -> obj("kind" to "inline", "response" to history(requestArgs()))
            else -> error("未预期的 Codex 请求 $method")
        }

    private fun requestArgs(): JsonValue {
        val envelope = requireNotNull(request)
        request = null
        assertEquals("dsh/sessionHistory", envelope.text("method"))
        return requireNotNull(envelope.at("params")).also { assertEquals(CODEX_HISTORY_TEST_THREAD, it.text("threadId")) }
    }

    override suspend fun close() = Unit
}

internal suspend fun TestScope.withCodexRepository(
    historyReply: (JsonValue) -> JsonValue,
    test: suspend (RemoteConversationRepository) -> Unit,
) = withCodexRepository(CodexHistoryChannel(history = historyReply), test = test)

internal suspend fun TestScope.withCodexRepository(
    channel: CodexHistoryChannel,
    onEvent: (VerifiedConversationEvent) -> Unit = {},
    allocateRevision: (() -> Long)? = null,
    withMediaSource: Boolean = true,
    readCodexArchiveEvidence: suspend (String, Set<String>) -> CodexArchiveEvidence = { _, _ -> CodexArchiveEvidence() },
    test: suspend (RemoteConversationRepository) -> Unit,
) {
    val endpoint = AgentEndpoint(
        EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), "account", "host", BackendId("codex"), "workspace"),
        "工作区",
    )
    val carrier = CodexSessionCarrier(channel)
    val workspace = RemoteWorkspace(endpoint, "/fixture", setOf(CODEX_HISTORY_TEST_THREAD))
    val repository = RemoteConversationRepository(
        carrier, workspace, backgroundScope, { RemoteLocalIds.encode(CODEX_HISTORY_TEST_THREAD) },
        mediaSource = if (withMediaSource) RemoteAuthenticatedMediaSource(carrier, workspace) { true } else null,
        onEvent = { _, event -> onEvent(event) }, allocateProjectionRevision = allocateRevision,
    ).apply { bindCodexArchiveEvidence(readCodexArchiveEvidence) }
    try {
        test(repository)
    } finally {
        repository.close()
    }
}
