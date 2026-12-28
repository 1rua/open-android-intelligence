package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.AcpSessionCarrier
import com.openandroidintelligence.conversation.data.remote.CodexSessionCarrier
import com.openandroidintelligence.conversation.data.remote.HarnessSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemoteSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.readPriorStreams
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow

/** 用固定 Host 的 RPC 外形驱动真实协议载体，所有消息均为合成数据。 */
internal class TimelineContractRpc(val backend: String, val archived: Boolean, private val older: Boolean = false,
    private val plain: Boolean = false,
) : RemoteRpcChannel {
    val folded = backend == "antigravity" || backend == "pi"
    val session = "history"
    val localId = RemoteLocalIds.encode(session)
    override val scope = RemoteRpcConnectionScope("https://timeline.example", "account", "host", "client", "c", 1)
    override val events = MutableSharedFlow<RemoteRpcEvent>()
    override val capabilities = setOf("harness.remote.v3", "codex.appserver.v1", "agent.acp.v1", "agent.acp.$backend.v1")
    private val transfers = ConcurrentHashMap<String, JsonValue.JObject>()
    private val stream = CompletableDeferred<String>()
    val sent = CompletableDeferred<Unit>()
    val receipt = CompletableDeferred<JsonValue>()
    var requestId: String? = null
    val carrier: RemoteSessionCarrier = when (backend) {
        "harness" -> HarnessSessionCarrier(this)
        "codex" -> CodexSessionCarrier(this)
        else -> AcpSessionCarrier(this, backend)
    }

    fun repository(lifetime: CoroutineScope, mirror: EncryptedConversationMirror): RemoteConversationRepository {
        val endpoint = AgentEndpoint(
            EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(scope.origin), "account", "host", BackendId(backend), "space"),
            "工作区",
        )
        return RemoteConversationRepository(
            carrier, RemoteWorkspace(endpoint, "/fixture", setOf(session)), lifetime, { localId },
            allocateProjectionRevision = mirror.openRemoteProjectionSource(),
            readPriorStreams = mirror::readPriorStreams,
            onEvent = { _, event -> mirror.commitNativeEvents(listOf(event)) },
        ).apply { bindCodexArchiveEvidence(mirror::readCodexArchiveEvidence) }
    }

    override suspend fun close() { transfers.clear() }

    override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
        val transfer = JsonFields.string(params, "transferId").orEmpty()
        return when {
            method.endsWith(".stream.open") -> open(params)
            method.endsWith(".transfer.chunk") -> {
                val bytes = Base64.getDecoder().decode(JsonFields.string(params, "data"))
                transfers[transfer] = Json.parse(bytes.decodeToString()) as JsonValue.JObject
                obj()
            }
            method.endsWith(".transfer.commit") ->
                obj("kind" to "inline", "response" to call(transfers.getValue(transfer)))
            method.endsWith(".call") -> call(params)
            method.endsWith(".close") || method.endsWith(".transfer.open") -> obj()
            else -> error("未预期的请求 $method")
        }
    }

    private fun open(params: JsonValue.JObject): JsonValue {
        val endpoint = JsonFields.string(params, "endpoint")
        if (endpoint == null || endpoint == "session/follow") stream.complete(checkNotNull(JsonFields.string(params, "streamId")))
        return obj("ok" to true)
    }

    private suspend fun call(params: JsonValue.JObject): JsonValue {
        val endpoint = JsonFields.string(params, "endpoint")
        val name = endpoint ?: JsonFields.string(params, "method")
        val result = when (name) {
            "session/page", "dsh/sessionHistory" -> history()
            "session/new" -> obj("sessionId" to session)
            "initialize" -> obj("capabilities" to obj("loadSession" to true))
            "session/load", "thread/resume" -> obj()
            "session/prompt", "turn/start" -> prompt(params)
            else -> error("未预期的会话请求 $name")
        }
        return if (endpoint == null) result else obj("ok" to true, "value" to result)
    }

    private suspend fun prompt(params: JsonValue.JObject): JsonValue {
        val payload = JsonFields.obj(JsonFields.field(params, "payload"))
        val args = payload?.let { JsonFields.obj(JsonFields.field(it, "args")) }
        val request = args?.let { JsonFields.obj(JsonFields.field(it, "request")) }
        requestId = request?.let { JsonFields.string(it, "requestId") }
            ?: JsonFields.obj(JsonFields.field(params, "params"))?.let { JsonFields.obj(JsonFields.field(it, "_meta")) }
                ?.let { JsonFields.string(it, "openandroidintelligence/clientRequestId") }
        sent.complete(Unit)
        return receipt.await()
    }

    suspend fun emitTurn() {
        when (backend) {
            "codex" -> codexTurn()
            "harness" -> {
                receipt.complete(obj("accepted" to true))
                for (record in records().drop(if (older) 4 else 0)) emit("harness.remote.frame", "value", record)
            }
            else -> acpTurn()
        }
    }

    private suspend fun emit(event: String, field: String, frame: JsonValue) {
        val data = if (field == "value") obj("streamId" to stream.await(), "hasValue" to true, "value" to frame)
            else obj("streamId" to stream.await(), field to frame)
        events.emit(RemoteRpcEvent(event, data))
    }

    private suspend fun acpUpdate(kind: String, vararg pairs: Pair<String, Any?>) {
        val body = obj("sessionUpdate" to kind, *pairs)
        val params = obj("sessionId" to session, "update" to body)
        emit("agent.acp.frame", "frame", obj("method" to "session/update", "params" to params))
    }

    /** 在收到轮次终态前截断，验证没有机会靠结束回执补写边界的情况。 */
    suspend fun emitInterruptedDecision() {
        acpUpdate("agent_message_chunk", "content" to text("progress"))
        val params = obj("sessionId" to session, "requestHandle" to "pending", "question" to "Continue?")
        emit("agent.acp.frame", "frame", obj("method" to "cursor/ask_question", "params" to params))
        acpUpdate("tool_call", "toolCallId" to "after", "title" to "read", "status" to "in_progress")
    }

    private suspend fun acpTurn() {
        if (folded) acpUpdate("session_info_update", "title" to "Agent Architecture And Bug Fixes")
        acpUpdate("user_message_chunk", "messageId" to "u", "content" to text("question", "user"))
        acpUpdate("agent_thought_chunk", "content" to text(" "))
        if (!plain) {
            acpUpdate("agent_thought_chunk", "content" to text("inspect"))
            for (id in listOf("one", "two")) {
                if (id == "two") acpUpdate("agent_message_chunk", "content" to text("progress"))
                acpUpdate("tool_call", "toolCallId" to id, "title" to "read", "status" to "in_progress")
                acpUpdate("tool_call_update", "toolCallId" to id, "status" to "completed")
            }
        }
        acpUpdate("agent_message_chunk", "content" to text("answer"))
        acpUpdate("prompt_completed", "stopReason" to "end_turn")
        receipt.complete(obj("stopReason" to "end_turn"))
    }

    private suspend fun codexTurn() {
        suspend fun notice(method: String, vararg fields: Pair<String, Any?>) {
            val params = obj("turnId" to "native", "threadId" to session, *fields)
            emit("codex.app.frame", "frame", obj("method" to method, "params" to params))
        }
        notice("turn/started", "turn" to obj("id" to "native"))
        notice("item/started", "item" to obj("id" to "u", "type" to "userMessage", "content" to listOf(obj("type" to "text", "text" to "question"))))
        receipt.complete(obj("turn" to obj("id" to "native", "status" to "inProgress", "items" to emptyList<String>())))
        notice("item/completed", "item" to obj("type" to "reasoning", "id" to "empty", "summary" to listOf("")))
        if (!plain) {
            notice("item/completed", "item" to obj("type" to "reasoning", "id" to "r", "summary" to listOf("inspect")))
            for (id in listOf("one", "two")) {
                if (id == "two") notice("item/completed", "item" to obj("type" to "agentMessage", "id" to "p",
                    "text" to "progress", "phase" to "commentary"))
                notice("item/completed", "item" to obj("type" to "commandExecution", "id" to id,
                    "command" to "read", "status" to "completed", "exitCode" to 0))
            }
        }
        notice("item/agentMessage/delta", "itemId" to "a", "delta" to "ans")
        notice("item/completed", "item" to obj("type" to "agentMessage", "id" to "a",
            "text" to "answer", "phase" to "final_answer"))
        notice("turn/completed", "turn" to obj("id" to "native", "status" to "completed"))
    }

    private fun history(): JsonValue {
        val records = if (archived) records() else if (older) records().take(4) else emptyList()
        if (backend != "harness" && backend != "codex") return obj("events" to records, "running" to false)
        return obj("header" to obj("version" to 3, "id" to "codex:$session", "createdAt" to 1000),
            "cursor" to records.lastIndex.coerceAtLeast(0), "hasMore" to false, "records" to records,
            "nextTurn" to 1)
    }

    // 原生折叠归档没有墙钟、请求编号和原生轮次号。
    private fun turn(number: Int, native: String, end: Boolean = false): JsonValue {
        val fields = mutableMapOf<String, Any>("turn" to number)
        if (!folded) fields["nativeTurnId"] = native
        if (end) fields["reason"] = obj("kind" to "completed")
        return Json.of(fields)
    }

    private val eventTime get() = if (folded) 0 else 1000
    private val userSource get() = if (folded) obj("kind" to "user") else obj("kind" to "user", "rpcId" to requestId)

    private fun records(): List<JsonValue> = buildList {
        fun record(kind: String, data: JsonValue) {
            add(obj("type" to "event", "event" to obj("type" to kind, "seq" to size, "time" to eventTime,
                "surfaceOp" to "append", "data" to data)))
        }
        fun identity(id: String) = when (backend) {
            "harness", "codex" -> id
            else -> "$backend-history:$session:$size"
        }
        fun assistant(id: String, block: JsonValue) {
            val message = obj("id" to identity(id), "role" to "assistant", "content" to listOf(block),
                "phase" to "final_answer".takeIf { id == "a" },
                "source" to obj("kind" to "model", "provider" to backend))
            record("assistant/message", obj("turn" to 1, "step" to 1, "message" to message))
        }
        if (older) {
            record("turn/start", turn(0, "prior"))
            record("user/message", obj("id" to identity("first"), "role" to "user",
                "source" to obj("kind" to "user"), "content" to listOf(text("old", "user"))))
            record("assistant/message", obj("turn" to 0, "step" to 1, "message" to obj(
                "id" to identity("before"), "role" to "assistant", "content" to listOf(text("before")),
                "source" to obj("kind" to "model", "provider" to backend))))
            record("turn/end", turn(0, "prior", end = true))
        }
        record("turn/start", turn(1, "native"))
        record("user/message", obj("id" to identity("u"), "role" to "user", "source" to userSource,
            "content" to listOf(text("question", "user"))))
        if (!plain) {
            assistant("r", obj("type" to "reasoning", "text" to "inspect"))
            for (id in listOf("one", "two")) {
                if (id == "two") assistant("p", text("progress"))
                record("tool/call", obj("turn" to 1, "step" to 1, "name" to "read", "callId" to id, "arguments" to "{}"))
                record("tool/result", obj("turn" to 1, "step" to 1, "callId" to id, "output" to "$id-result"))
            }
        }
        assistant("a", text("answer"))
        record("turn/end", turn(1, "native", end = true))
    }

    private fun text(value: String, source: String = "model") =
        obj("type" to "text", "text" to value, "source" to obj("kind" to source))

    private fun obj(vararg pairs: Pair<String, Any?>) = Json.of(linkedMapOf(*pairs)) as JsonValue.JObject
}
