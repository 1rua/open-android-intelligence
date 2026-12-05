package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.control.remote.ControlOrigin
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import kotlinx.coroutines.CancellationException

/** 四级展示名称随队列和选择保存，名称不参与投递身份。 */
data class RemotePushTargetNames(
    val host: String? = null,
    val agent: String? = null,
    val workspace: String? = null,
    val session: String? = null,
)

/** 同账号下的 Host 与后端共同标识一个 Agent。 */
data class RemotePushAgentKey(val origin: String, val accountId: String, val hostDeviceId: String, val backend: String)

/** 用户明确选择的 Remote 会话；名称和短命 connectionId 均不是持久投递身份。 */
data class RemotePushTarget(
    val origin: String,
    val accountId: String,
    val accountEpoch: Long,
    val clientDeviceId: String,
    val clientKeyFingerprint: String,
    val hostDeviceId: String,
    val hostKeyFingerprint: String,
    val phoneHostDeviceId: String,
    val phoneHostKeyFingerprint: String,
    val backend: String,
    val workspaceId: String,
    val sessionId: String,
    val names: RemotePushTargetNames = RemotePushTargetNames(),
) {
    init {
        ControlOrigin.fromCanonical(origin)
        require(listOf(accountId,clientDeviceId,hostDeviceId,phoneHostDeviceId,backend,workspaceId,sessionId).all {
            it.isNotBlank() && it.length <= 256 && '\u0000' !in it
        }) { "PUSH_REMOTE_TARGET_INVALID" }
        require(accountEpoch >= 0 && clientDeviceId != phoneHostDeviceId) { "PUSH_REMOTE_TARGET_INVALID" }
        require(listOf(clientKeyFingerprint,hostKeyFingerprint,phoneHostKeyFingerprint).all {
            Regex("sha256:[0-9a-f]{64}").matches(it)
        }) { "PUSH_REMOTE_TARGET_KEY_INVALID" }
    }

    val identity: String by lazy(LazyThreadSafetyMode.PUBLICATION) { Json.sha256(encode()) }
    val agentKey: RemotePushAgentKey get() = RemotePushAgentKey(origin, accountId, hostDeviceId, backend)

    fun encode(): JsonValue.JObject = Json.of(mapOf("origin" to origin,"accountId" to accountId,"accountEpoch" to accountEpoch,
        "clientDeviceId" to clientDeviceId,"clientKeyFingerprint" to clientKeyFingerprint,
        "hostDeviceId" to hostDeviceId,"hostKeyFingerprint" to hostKeyFingerprint,
        "phoneHostDeviceId" to phoneHostDeviceId,"phoneHostKeyFingerprint" to phoneHostKeyFingerprint,
        "backend" to backend,"workspaceId" to workspaceId,"sessionId" to sessionId)) as JsonValue.JObject

    fun encodeStored(): JsonValue.JObject = JsonValue.JObject(encode().fields + ("names" to Json.of(mapOf(
        "host" to names.host, "agent" to names.agent, "workspace" to names.workspace, "session" to names.session,
    ))))

    fun endpoint(): PushEndpoint = PushEndpoint(this)
    fun sameIdentity(other: RemotePushTarget): Boolean = this === other || encode() == other.encode()
    override fun equals(other: Any?): Boolean = other is RemotePushTarget && sameIdentity(other)
    override fun hashCode(): Int = identity.hashCode()

    companion object {
        fun decode(value: JsonValue): RemotePushTarget {
            val row=value as? JsonValue.JObject ?: error("PUSH_REMOTE_TARGET_INVALID")
            fun text(key: String)=JsonFields.string(row,key) ?: error("PUSH_REMOTE_TARGET_INVALID")
            return RemotePushTarget(text("origin"),text("accountId"),JsonFields.long(row,"accountEpoch") ?: error("PUSH_REMOTE_TARGET_INVALID"),
                text("clientDeviceId"),text("clientKeyFingerprint"),text("hostDeviceId"),text("hostKeyFingerprint"),
                text("phoneHostDeviceId"),text("phoneHostKeyFingerprint"),text("backend"),text("workspaceId"),text("sessionId"),
                decodeNames(JsonFields.obj(JsonFields.field(row, "names")) ?: error("PUSH_REMOTE_TARGET_INVALID")))
        }

        private fun decodeNames(row: JsonValue.JObject): RemotePushTargetNames {
            fun name(key: String) = JsonFields.string(row, key)
            return RemotePushTargetNames(name("host"), name("agent"), name("workspace"), name("session"))
        }
    }
}

/** 已验证精确工作区归属的目标会话。 */
interface RemotePushSession {
    val target: RemotePushTarget
    fun isCurrent(): Boolean
    /** 只传非秘密引用。beforeSend 仅在提交引用之前调用。 */
    suspend fun notifyReference(requestId: String, reference: RemotePushReference, beforeSend: () -> Unit)
}

internal class RemotePushNotDispatched(code: String, cause: Throwable? = null) : CancellationException(code) {
    init { if (cause != null) initCause(cause) }
}

internal enum class RemotePushDispatchState(val storedValue: String) {
    PREPARED("prepared"),
    DISPATCHED("dispatched"),
    ACCEPTED("accepted"),
    OUTCOME_UNKNOWN("outcome_unknown"),
    NOT_SENT("not_sent");

    // 尚未跨过持久栅栏，或有可信的未发送证据时，可以沿用原投递编号。
    val canDispatch: Boolean get() = this == PREPARED || this == NOT_SENT
}

/** 收件回执保存精确投递状态和取件主体。 */
internal data class RemotePushReceiptRecord(
    val deliveryId: String,
    val endpoint: PushEndpoint,
    val eventId: String,
    val payloadDigest: String,
    val expiresAt: Long,
    val consumed: Boolean = false,
    val readerKey: String? = null,
    val dispatchState: RemotePushDispatchState = RemotePushDispatchState.PREPARED,
    val kind: PushKind,
) {
    val canDispatch: Boolean get() = !consumed && dispatchState.canDispatch
}
internal fun RemotePushReceiptRecord.isConsumedFor(delivery: PushDelivery): Boolean =
    consumed && endpoint == delivery.endpoint && eventId == delivery.event.eventId && kind == delivery.event.kind

internal fun PushDelivery.newRemotePushReceipt(): RemotePushReceiptRecord = RemotePushReceiptRecord(
    deliveryId = "delivery_" + UUID.randomUUID().toString().replace("-", ""),
    endpoint = endpoint,
    eventId = event.eventId,
    payloadDigest = Json.sha256(Json.parse(event.payloadJson)),
    expiresAt = event.expiresAtEpochMs,
    kind = event.kind,
)

/** 普通会话允许持久化的非秘密通知；读取权仅由手机当前可信主体与本机授权授予。 */
data class RemotePushReference(val phoneHostId: String,val deliveryId: String,val eventId: String,val payloadDigest: String,val expiresAtEpochMs: Long) {
    fun encode(): JsonValue = Json.of(mapOf("type" to "oai.android.delivery","version" to 2,
        "phoneHostId" to phoneHostId,"deliveryId" to deliveryId,"eventId" to eventId,"payloadDigest" to payloadDigest,
        "expiresAtEpochMs" to expiresAtEpochMs,"readTool" to "android_read_delivery","ackTool" to "android_ack_delivery"))
}

/** 仅本机批准写入；键为包含Host/pin/backend/workspace/session的完整端点。 */
internal data class RemotePushRecipientBinding(
    val principalKey: String,
    val configurationDigest: String,
    val active: Boolean = true,
)

/** 确认详情来自本机持久目标和认证通道，远端参数不能覆盖其中任一身份字段。 */
internal data class RemotePushRecipientApproval(
    val deliveryId: String,
    val eventId: String,
    val payloadDigest: String,
    val endpoint: PushEndpoint,
    val reader: com.openandroidintelligence.control.remote.RemoteControlPrincipal,
    val configurationDigest: String,
    val readAuthorizationRevision: Long,
) {
    fun localParameters(): String {
        val target = endpoint.remoteTarget
        return Json.canonical(Json.of(mapOf(
            "readerKeyFingerprint" to reader.controllerKeyFingerprint,
            "targetHostKeyFingerprint" to target.hostKeyFingerprint,
            "targetHostName" to pushTargetName(target.names.host, target.hostDeviceId),
            "targetAgentName" to pushTargetName(target.names.agent),
            "workspaceName" to pushTargetName(target.names.workspace, target.workspaceId),
            "sessionName" to pushTargetName(target.names.session, target.sessionId),
        )))
    }
}
