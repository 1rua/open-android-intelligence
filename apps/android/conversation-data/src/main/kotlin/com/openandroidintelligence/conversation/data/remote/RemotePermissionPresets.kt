package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update

private const val WORKSPACE_WRITE_PRESET = "workspace-write"
private const val READ_ONLY_PRESET = "read-only"
private const val FULL_ACCESS_PRESET = "danger-full-access"
private val standardPermissionOptions = listOf(
    PermissionPresetOption(WORKSPACE_WRITE_PRESET, WORKSPACE_WRITE_PRESET),
    PermissionPresetOption(FULL_ACCESS_PRESET, FULL_ACCESS_PRESET),
)

internal fun standardPermissionState(preset: String? = null): SessionPermissionState = SessionPermissionState(
    currentPreset = preset,
    options = standardPermissionOptions,
    supported = true,
)

// 当前策略可以是自定义，写入目录只列出可切换的三个预设。
private val codexPermissionOptions = listOf(PermissionPresetOption(READ_ONLY_PRESET, READ_ONLY_PRESET)) + standardPermissionOptions
private const val CUSTOM_PRESET = "custom"

internal fun codexPermissionState(preset: String?) = SessionPermissionState(
    currentPreset = preset, options = codexPermissionOptions, supported = true,
)

internal fun requireCodexPermissionOption(preset: String) {
    if (codexPermissionOptions.none { it.value == preset }) {
        throw RemoteSessionException("REMOTE_INVALID_PERMISSION_PRESET", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)
    }
}

/** 在已有的原生帧解码入口同步权限，不在下游与发送端之间插入额外缓冲。 */
internal fun permissionFrameDecoder(accept: (JsonValue) -> Unit) = RemoteStreamFrameDecoder { data, _, read, _ ->
    val frame = data.at("frame") ?: data.at("transfer")?.let { read(it) }
        ?: throw RemoteSessionException("REMOTE_INVALID_STREAM_FRAME")
    frame.also(accept)
}

/** 线程响应可直接携带权限字段，设置通知则将这些字段放在 threadSettings 内。 */
internal fun codexPermissionPreset(value: JsonValue): String? {
    val settings = value.at("threadSettings")
    return value.nonBlankText("permissionPreset") ?: settings?.nonBlankText("permissionPreset")
        ?: inferCodexPermissionPreset(value, settings)
}

private fun inferCodexPermissionPreset(value: JsonValue, settings: JsonValue?): String? {
    val sandboxes = listOfNotNull(
        value.at("sandbox"), value.at("sandboxPolicy"), settings?.at("sandbox"), settings?.at("sandboxPolicy"),
    ).filterNot(JsonValue::isAbsentPolicy).map(JsonValue::codexSandboxPreset)
    // 不完整的单字段通知不能替换已知策略，互相矛盾的组合也不能简化成某个预设。
    if (sandboxes.all { it == null }) return null
    val sandbox = sandboxes.distinct().singleOrNull() ?: return CUSTOM_PRESET
    val approvals = listOfNotNull(value.at("approvalPolicy"), settings?.at("approvalPolicy"))
        .filterNot(JsonValue::isAbsentPolicy).map { it.stringValue()?.trim() }.distinct()
    return codexPolicyPair(sandbox, approvals)
}

private fun codexPolicyPair(sandbox: String, approvals: List<String?>): String? {
    if (approvals.size > 1) return CUSTOM_PRESET
    return when (sandbox) {
        READ_ONLY_PRESET -> READ_ONLY_PRESET
        WORKSPACE_WRITE_PRESET -> if (approvals.all { it == "on-request" }) sandbox else CUSTOM_PRESET
        FULL_ACCESS_PRESET -> when {
            approvals.isEmpty() -> null
            approvals.single() == "never" -> FULL_ACCESS_PRESET
            else -> CUSTOM_PRESET
        }
        else -> CUSTOM_PRESET
    }
}

private fun JsonValue.codexSandboxPreset(): String? = when (stringValue()?.trim() ?: nonBlankText("type")) {
    "readOnly", READ_ONLY_PRESET -> READ_ONLY_PRESET
    "workspaceWrite", WORKSPACE_WRITE_PRESET -> WORKSPACE_WRITE_PRESET
    "dangerFullAccess", FULL_ACCESS_PRESET -> FULL_ACCESS_PRESET
    "externalSandbox", "external-sandbox" -> CUSTOM_PRESET
    else -> null
}

private fun JsonValue.isAbsentPolicy(): Boolean = this == JsonValue.JNull || stringValue()?.isBlank() == true

/** 较早发出的历史或恢复请求即使最后返回，也不能覆盖随后确认的预设。 */
internal class RemotePermissionPresetCache {
    private data class Entry(val preset: String, val order: Long)

    private val order = AtomicLong()
    private val entries = ConcurrentHashMap<String, MutableStateFlow<Entry?>>()

    private fun entry(sessionId: String) = entries.computeIfAbsent(sessionId) { MutableStateFlow(null) }

    fun beginRead(): Long = order.incrementAndGet()

    operator fun get(sessionId: String): String? = entries[sessionId]?.value?.preset

    // 历史可能晚于面板首次读取，缓存和观察者使用同一份确认值。
    fun observe(sessionId: String): Flow<String> = entry(sessionId).mapNotNull { it?.preset }.distinctUntilChanged()

    fun recordRead(sessionId: String, preset: String?, readOrder: Long) {
        if (preset == null) return
        entry(sessionId).update { current ->
            if (current == null || readOrder > current.order) Entry(preset, readOrder) else current
        }
    }

    fun recordSelection(sessionId: String, preset: String) = recordRead(sessionId, preset, beginRead())
}

/** 部分宿主直接返回业务错误，不能将其当作缺少确认字段的成功响应。 */
internal fun JsonValue.checkedPermissionReply(id: String): JsonValue {
    val error = at("error")?.takeUnless { it == JsonValue.JNull }
    if (flag("ok") == false || error != null) {
        val failure = remoteConversationFailure(this, "REMOTE_REQUEST_REJECTED")
        throw RemoteSessionException(failure.code ?: "REMOTE_REQUEST_REJECTED", failure, RemoteDeliveryOutcome.REJECTED)
    }
    if (!matchesTimelineNativeSession(this, id)) throw RemoteSessionException("REMOTE_INVALID_SESSION")
    return this
}

/** 复用会话错误解析，避免将整帧、令牌或请求正文拼进权限提示。 */
fun Throwable.permissionFailureDetails(): ConversationFailure? {
    val diagnostic = (this as? RemoteRpcException)?.diagnostic
    return diagnostic?.let { remoteConversationFailure(it.fields, it.wireCode) } ?: conversationFailure()
}
