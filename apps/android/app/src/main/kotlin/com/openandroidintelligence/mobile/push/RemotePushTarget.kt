package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.control.remote.ControlOrigin
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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
    /** 准备请求与实际提交分开，准备失败不会误判为正文已发。 */
    suspend fun sendText(requestId: String, text: String, beforeSend: () -> Unit, beginDispatch: () -> Unit): PushOutcome
}

internal class RemotePushNotDispatched(code: String, cause: Throwable? = null) : CancellationException(code) {
    init { if (cause != null) initCause(cause) }
}

/** 每次尝试独立创建，发送认领与本机授权变更共用队列锁。 */
internal class RemotePushAttempt(val authorizationLock: Any) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RemotePushAttempt>

    // 整体超时可能替换原始取消异常，未派发证据只存放在本轮尝试内。
    var confirmedNotSent = false
        private set

    fun confirmNotSent() { confirmedNotSent = true }
}
