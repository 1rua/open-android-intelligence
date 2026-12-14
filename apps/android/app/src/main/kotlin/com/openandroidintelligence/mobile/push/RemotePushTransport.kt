package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext

/** 仅向已选会话直发一条完整消息，目录不可用时保留原目标。 */
class RemotePushTransport(
    private val templates: PushMessageTemplates,
    private val withSession: suspend (RemotePushTarget, suspend (RemotePushSession) -> PushOutcome) -> PushOutcome?,
    private val identityCurrent: (RemotePushTarget) -> Boolean,
) : PushTransport {
    override suspend fun verifyEndpoint(endpoint: PushEndpoint): EndpointVerification =
        if (identityCurrent(endpoint.remoteTarget)) EndpointVerification.VALID else EndpointVerification.UNAVAILABLE

    override suspend fun send(
        delivery: PushDelivery,
        stillAuthorized: () -> Boolean,
        beginDispatch: () -> Unit,
    ): PushOutcome {
        val target = delivery.endpoint.remoteTarget
        val attempt = currentCoroutineContext()[RemotePushAttempt]
        if (!stillAuthorized() || !identityCurrent(target)) return PushOutcome.NOT_SENT
        var dispatchStarted = false
        val outcome = withSession(target) { session ->
            fun beforeSend() {
                if (!stillAuthorized() || !session.target.sameIdentity(target) || !session.isCurrent() || !identityCurrent(target)) {
                    throw RemotePushNotDispatched("PUSH_AUTHORIZATION_CHANGED")
                }
            }
            beforeSend()
            session.sendText(delivery.requestId, delivery.event.messageText(templates), ::beforeSend) {
                beforeSend()
                beginDispatch()
                dispatchStarted = true
                checkAfterPersistence(attempt, ::beforeSend)
            }
        }
        return outcome ?: if (dispatchStarted) PushOutcome.OUTCOME_UNKNOWN else PushOutcome.NOT_SENT
    }

    // 加密提交期间随时可能撤权，写帧前再次核对。
    private fun checkAfterPersistence(attempt: RemotePushAttempt?, beforeSend: () -> Unit) {
        try {
            beforeSend()
        } catch (revoked: RemotePushNotDispatched) {
            attempt?.confirmNotSent()
            throw revoked
        }
    }
}

private val eventTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx", Locale.ROOT)

/** 采集时按手机此时所在时区计算事件发生时的偏移，随原文加密保存。 */
internal fun pushEventTime(sourceAt: Long): String = eventTime.format(Instant.ofEpochMilli(sourceAt).atZone(ZoneId.systemDefault()))

/** 仅拼接用户选择的可读内容，保留原文中的空格和换行。 */
private fun PushEvent.messageText(templates: PushMessageTemplates): String {
    val payload = JsonFields.obj(Json.parse(payloadJson)) ?: throw PushStateUnavailable()
    val row = JsonFields.obj(JsonFields.field(payload, "record")) ?: throw PushStateUnavailable()
    fun text(name: String) = JsonFields.string(row, name).orEmpty()
    val time = text("localTime")
    val body = text("body")
    return when (kind) {
        PushKind.NOTIFICATION -> {
            val source = text("appLabel").ifBlank { text("packageName") }
            val title = text("title")
            if (title.isBlank()) templates.notification.format(Locale.ROOT, source, time, body)
            else templates.titledNotification.format(Locale.ROOT, source, title, time, body)
        }
        PushKind.SMS -> templates.sms.format(Locale.ROOT, text("senderAddress"), time, body)
    }
}

/** 由应用在初始化时载入固定的中文推送格式。 */
class PushMessageTemplates(val notification: String, val titledNotification: String, val sms: String)
