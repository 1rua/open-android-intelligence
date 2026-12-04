package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** 保存本机收到的会话创建回执，区分新会话和未返回历史的会话。 */
internal class AcpAntigravityHistory {
    class CreationReceipt {
        val promptsInFlight = AtomicInteger()
    }

    class Registry {
        private data class Owner(val origin: String, val accountId: String, val hostId: String, val clientId: String)

        private val histories = ConcurrentHashMap<Owner, AcpAntigravityHistory>()

        fun forConnection(scope: RemoteRpcConnectionScope): AcpAntigravityHistory {
            val owner = Owner(scope.origin, scope.accountId, scope.hostDeviceId, scope.clientDeviceId)
            return histories.computeIfAbsent(owner) { AcpAntigravityHistory() }
        }
    }

    private val creations = ConcurrentHashMap<String, CreationReceipt>()

    fun recordCreation(sessionId: String) {
        creations[historyKey(sessionId)] = CreationReceipt()
    }

    fun creationReceipt(sessionId: String): CreationReceipt? = creations[historyKey(sessionId)]

    private fun consumeCreation(sessionId: String, receipt: CreationReceipt?) {
        if (receipt != null) creations.remove(historyKey(sessionId), receipt)
    }

    /** 发出提示词时暂停确认空历史，只有明确未发出或未受理才恢复回执。 */
    suspend fun trackPromptDispatch(
        sessionId: String,
        beforeDispatch: (suspend () -> Unit)?,
        send: suspend ((suspend () -> Unit)?) -> JsonValue,
    ): JsonValue {
        val receipt = creationReceipt(sessionId) ?: return send(beforeDispatch)
        var dispatched = false
        var keepReceipt = false
        try {
            val result = send {
                beforeDispatch?.invoke()
                receipt.promptsInFlight.incrementAndGet()
                dispatched = true
            }
            keepReceipt = result.flag("accepted") == false
            return result
        } catch (failure: RemoteRpcException) {
            keepReceipt = failure.deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT || failure.isPromptRejectedBeforeAcceptance()
            throw failure
        } catch (failure: RemoteSessionException) {
            keepReceipt = failure.deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT
            throw failure
        } finally {
            if (dispatched) {
                if (!keepReceipt) consumeCreation(sessionId, receipt)
                receipt.promptsInFlight.decrementAndGet()
            }
        }
    }

    fun page(sessionId: String, receipt: CreationReceipt?, records: List<JsonValue>): RemoteHistoryPage {
        if (records.isNotEmpty()) consumeCreation(sessionId, receipt)
        // 空包返回时核对在途提示词和回执，防止迟到响应覆盖更新的状态。
        val available = records.isNotEmpty() ||
            (receipt != null && receipt.promptsInFlight.get() == 0 && creationReceipt(sessionId) === receipt)
        return RemoteHistoryPage(
            records.withAntigravityHistorySources(sessionId),
            activityKnown = false,
            origin = RemoteHistoryOrigin.ACP_SESSION_HISTORY,
            historyAvailable = available,
        )
    }

    // Host 把带与不带 acp: 的请求路由到同一份转录，回执以这份转录的身份记录。
    private fun historyKey(sessionId: String): String = sessionId.removePrefix("acp:")
}

// 固定 Host eef232d2 在派发前返回这些校验或路由错误。CURSOR_UNAVAILABLE 也可能出现在派发后的检查中。
private val promptRejectedBeforeAcceptance = setOf(
    "INVALID_MESSAGE", "METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND", "FEATURE_NOT_SUPPORTED",
)

private fun RemoteRpcException.isPromptRejectedBeforeAcceptance(): Boolean =
    deliveryOutcome == RemoteDeliveryOutcome.REJECTED && origin == RemoteRpcFailureOrigin.REMOTE &&
        code in promptRejectedBeforeAcceptance

private val userHistorySource = obj("kind" to "user")
private val assistantHistorySource = obj("kind" to "model", "provider" to "antigravity")

/** Antigravity 的历史转录用步骤号标识消息，和排定事件顺序的 seq 独立。 */
private fun List<JsonValue>.withAntigravityHistorySources(sessionId: String): List<JsonValue> =
    map { it.withAntigravityHistorySources(sessionId) }

private fun JsonValue.withAntigravityHistorySources(sessionId: String): JsonValue {
    val envelope = this as? JsonValue.JObject ?: return this
    val event = envelope.at("event") as? JsonValue.JObject ?: return this
    if (!isAcpArchivedTimelineEvent(envelope, event, event, event.number("seq"), historical = true,
            historyOrigin = RemoteHistoryOrigin.ACP_SESSION_HISTORY)) return this
    val data = event.at("data") as? JsonValue.JObject ?: return this
    val context = listOf(envelope, event, data)
    val updated = when (event.text("type")) {
        "user/message" -> data.withAntigravityUserHistorySource(context)
        "assistant/message" -> data.withAntigravityAssistantHistorySource(sessionId, context)
        else -> return this
    }
    return if (updated === data) this else envelope.replacingArchiveField("event", event.replacingArchiveField("data", updated))
}

private fun JsonValue.JObject.withAntigravityUserHistorySource(context: List<JsonValue>): JsonValue.JObject {
    if (at("message") != null || text("role") != "user" || !hasAntigravityStepId("user:") ||
        RemoteBodyVisibility.sourceKind(this) != "user" || !context.all(::allowsHistoryUserBody)) return this
    return withPlainArchivedBodies(userHistorySource)
}

private fun JsonValue.JObject.withAntigravityAssistantHistorySource(
    sessionId: String,
    context: List<JsonValue>,
): JsonValue.JObject {
    val message = at("message") as? JsonValue.JObject ?: return this
    // Host 把请求中的会话 ID 原样写进助手消息，包含客户端传入的 acp: 前缀。
    if (message.text("role") != "assistant" || !message.hasAntigravityStepId("$sessionId:") ||
        !(context + message).all(::allowsHistoryAssistantBody)) return this
    val updated = message.withPlainArchivedBodies(assistantHistorySource, allowReasoning = true)
    return if (updated === message) this else replacingArchiveField("message", updated)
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
