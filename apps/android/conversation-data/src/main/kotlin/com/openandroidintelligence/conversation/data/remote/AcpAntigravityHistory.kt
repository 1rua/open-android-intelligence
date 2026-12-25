package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.ConcurrentHashMap

/** 仅已受理的提示或已读到的历史能证明会话非空，证据按认证端点隔离。 */
internal class AcpAntigravityHistory {
    class Registry {
        private data class Owner(val origin: String, val accountId: String, val hostId: String, val clientId: String)

        private val histories = ConcurrentHashMap<Owner, AcpAntigravityHistory>()

        fun forConnection(scope: RemoteRpcConnectionScope): AcpAntigravityHistory {
            val owner = Owner(scope.origin, scope.accountId, scope.hostDeviceId, scope.clientDeviceId)
            return histories.computeIfAbsent(owner) { AcpAntigravityHistory() }
        }
    }

    private val populated = ConcurrentHashMap.newKeySet<String>()

    fun recordAcceptedPrompt(sessionId: String) {
        populated.add(historyKey(sessionId))
    }

    fun page(sessionId: String, records: List<JsonValue>): RemoteHistoryPage {
        val key = historyKey(sessionId)
        if (records.isNotEmpty()) populated.add(key)
        // 按响应抵达时的证据判断，防止迟到空页覆盖其他读取或提示词回执。
        val available = records.isNotEmpty() || key !in populated
        if (!available) {
            GatewayLog.w("RemoteAcpHistory", "backend=antigravity stage=history.read eventCount=0 code=REMOTE_HISTORY_NOT_RETURNED")
        }
        return RemoteHistoryPage(
            records.withAntigravityHistorySources(sessionId),
            activityKnown = false,
            origin = RemoteHistoryOrigin.ACP_SESSION_HISTORY,
            historyAvailable = available,
        )
    }

    // Host 把带与不带 acp: 的请求路由到同一份转录，证据以这份转录的身份记录。
    private fun historyKey(sessionId: String): String = sessionId.removePrefix("acp:")
}

private val userHistorySource = obj("kind" to "user")
private val assistantHistorySource = obj("kind" to "model", "provider" to "antigravity")

/** 旧转录用步骤号，原生 ACP 用归档消息计数，两者均与事件序号独立。 */
private fun List<JsonValue>.withAntigravityHistorySources(sessionId: String): List<JsonValue> {
    val order = AcpFoldedHistoryOrder("antigravity", sessionId)
    return order.restore(map { it.withAntigravityHistorySources(sessionId, order) })
}

private fun JsonValue.withAntigravityHistorySources(sessionId: String, order: AcpFoldedHistoryOrder): JsonValue {
    val envelope = this as? JsonValue.JObject ?: return this
    val event = envelope.at("event") as? JsonValue.JObject ?: return this
    val sequence = event.number("seq") ?: return this
    if (!isAcpArchivedTimelineEvent(envelope, event, event, sequence, historical = true,
            historyOrigin = RemoteHistoryOrigin.ACP_SESSION_HISTORY)) return this
    val data = event.at("data") as? JsonValue.JObject ?: return this
    val context = listOf(envelope, event, data)
    val updated = event.withHistorySource(data, sessionId, order, sequence, context)
    return if (updated === data) this else envelope.replacingArchiveField("event", event.replacingArchiveField("data", updated))
}

private fun JsonValue.withHistorySource(
    data: JsonValue.JObject, sessionId: String, order: AcpFoldedHistoryOrder, sequence: Long, context: List<JsonValue>,
): JsonValue.JObject = when (text("type")) {
    "user/message" -> data.withAntigravityUserHistorySource(order, sequence, context)
    "assistant/message" -> data.withAntigravityAssistantHistorySource(sessionId, order, sequence, context)
    "tool/result" -> {
        // 原生结果消息和提问共用同一计数器，旧转录没有该编号。
        historyMessageSequence(order)?.let { (counter, seq) -> order.observe(counter, seq) }
        data
    }
    else -> data
}

private fun JsonValue.JObject.withAntigravityUserHistorySource(
    order: AcpFoldedHistoryOrder,
    sequence: Long,
    context: List<JsonValue>,
): JsonValue.JObject {
    val counter = text("id")?.let(order::messageCounter)
    if (at("message") != null || text("role") != "user" || (counter == null && !hasAntigravityStepId("user:")) ||
        RemoteBodyVisibility.sourceKind(this) != "user" || !context.all(::allowsHistoryUserBody)) return this
    if (counter != null) order.observe(counter, sequence)
    return withPlainArchivedBodies(userHistorySource)
}

private fun JsonValue.JObject.withAntigravityAssistantHistorySource(
    sessionId: String,
    order: AcpFoldedHistoryOrder,
    sequence: Long,
    context: List<JsonValue>,
): JsonValue.JObject {
    val message = at("message") as? JsonValue.JObject ?: return this
    if (message.text("role") != "assistant" || !(context + message).all(::allowsHistoryAssistantBody)) return this
    // 原生归档确认模型来源和原生 ID，旧转录则使用请求 ID 与步骤号。
    val counter = message.text("id")?.let(order::messageCounter)
    if (counter != null && message.hasAntigravityModelSource()) {
        order.observe(counter, sequence)
    } else if (!message.hasAntigravityStepId("$sessionId:")) return this
    val updated = message.withPlainArchivedBodies(assistantHistorySource, allowReasoning = true)
    return if (updated === message) this else replacingArchiveField("message", updated)
}

private fun JsonValue.hasAntigravityModelSource(): Boolean {
    val source = at("source") ?: return false
    return source.text("kind") == "model" && source.text("provider") == "antigravity"
}

private fun allowsHistoryUserBody(value: JsonValue): Boolean =
    RemoteBodyVisibility.allowsUserBlock(value, inheritsHumanSource = true)

private fun allowsHistoryAssistantBody(value: JsonValue): Boolean {
    val provider = value.at("source")?.at("provider")
    return RemoteBodyVisibility.allowsAssistantBody(value) &&
        (provider == null || provider == assistantHistorySource.at("provider"))
}

private fun JsonValue.hasAntigravityStepId(prefix: String): Boolean {
    val id = text("id") ?: return false
    if (!id.startsWith(prefix)) return false
    val step = id.substring(prefix.length)
    return step.isNotEmpty() && step.all { it in '0'..'9' }
}
