package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

internal const val ACP_SESSION_MODES = "dsh/sessionModes"
internal const val ACP_SET_MODE = "session/set_mode"

internal data class AcpMethods(
    val loadSession: Boolean,
    val sessionModes: Boolean,
    val setMode: Boolean,
    /** 未提供方法清单时仍可尝试读取旧宿主扩展。 */
    val sessionCommands: Boolean?,
) {
    val canSelect get() = setMode
}

/** 控制帧、历史和主动查询会分开抵达，目录与当前模式分别防止旧回包覆盖。 */
private data class Reported<T>(val value: T? = null, val order: Long = 0) {
    fun merge(incoming: T?, sequence: Long): Reported<T> =
        if (incoming == null || sequence <= order) this else Reported(incoming, sequence)
}

private data class AcpPermissionUpdate(
    val mode: String? = null,
    val options: List<PermissionPresetOption>? = null,
)

private data class AcpSessionPermission(
    val mode: Reported<String> = Reported(),
    val options: Reported<List<PermissionPresetOption>> = Reported(),
) {
    fun merge(update: AcpPermissionUpdate, order: Long) = AcpSessionPermission(
        if (update.options?.isEmpty() == true && order > mode.order) Reported(update.mode, order)
        else mode.merge(update.mode, order),
        options.merge(update.options, order),
    )

    /** 方法清单只说明 Host 接受请求。只有当前会话提供的模式目录可以授权写入。 */
    fun permission(methods: AcpMethods?): SessionPermissionState {
        if (methods?.setMode != true) return SessionPermissionState(currentPreset = mode.value)
        val native = options.value.orEmpty()
        return SessionPermissionState(
            currentPreset = mode.value,
            options = native,
            supported = native.isNotEmpty(),
            optionsReported = options.value != null,
        )
    }

    fun offered(methods: AcpMethods, key: String): PermissionPresetOption? =
        if (methods.setMode) options.value?.singleOrNull { it.value == key } else null
}

private data class AcpPermissionState(
    val methods: AcpMethods? = null,
    val sessions: Map<String, AcpSessionPermission> = emptyMap(),
) {
    fun session(id: String) = sessions[id] ?: AcpSessionPermission()
    fun permission(id: String) = session(id).permission(methods)
}

/** 只消费当前载体的已验证会话流，不额外打开连接或订阅。 */
internal class AcpModeControl(
    private val backend: String,
    private val call: suspend (String, JsonValue.JObject) -> JsonValue,
) {
    private val sequence = AtomicLong()
    // Pi 顶层 modes 表示思考强度，只有原生配置项可以声明权限。
    private val usesConfiguredModesOnly = backend == "pi"
    private val state = MutableStateFlow(AcpPermissionState())
    val methods get() = state.value.methods

    fun negotiate(methods: AcpMethods) = state.update { it.copy(methods = methods) }

    /** 同一认证身份和会话的回执作为初值，不占用新连接的读取顺序，也不绕过方法协商。 */
    fun restoreDraft(id: String, prior: SessionPermissionState) = state.update { current ->
        val fresh = current.session(id)
        val options = prior.options.takeIf { prior.optionsReported }?.filter { it.nativeModeId != null }
        val restored = AcpSessionPermission(
            if (fresh.mode.order > 0) fresh.mode else Reported(prior.currentPreset),
            if (fresh.options.order > 0) fresh.options else Reported(options),
        )
        current.copy(sessions = current.sessions + (id to restored))
    }

    fun capabilities(base: Set<SessionCapability>): Set<SessionCapability> {
        val negotiated = methods ?: return base
        if (base.isEmpty() || !negotiated.canSelect) return base
        return base + setOf(SessionCapability.PERMISSION_PRESETS, SessionCapability.SESSION_MODES)
    }

    fun observe(id: String): Flow<RemoteQuickControlUpdate> = state
        // 尚未收到协商结果时，不把未知状态误报成不支持。
        .filter { it.methods != null }
        .map { RemoteQuickControlUpdate.PermissionUpdated(it.permission(id)) }
        .distinctUntilChanged()

    fun beginRead() = sequence.incrementAndGet()

    fun snapshot(id: String, result: JsonValue, order: Long) {
        val nativeModes = result.at("modes")?.takeUnless { usesConfiguredModesOnly }?.nativeModes()
        val configured = result.configuredModes()
        val modes = configured?.takeUnless { result.array("configOptions").isNullOrEmpty() && nativeModes != null }
            ?: nativeModes ?: AcpPermissionUpdate()
        record(id, modes, order)
    }

    /** 空白草稿只借用可选目录，旧会话当前模式不能用于草稿。 */
    fun draftPermission(modes: JsonValue, methods: AcpMethods): SessionPermissionState =
        if (usesConfiguredModesOnly) SessionPermissionState()
        else AcpSessionPermission(options = Reported(modes.nativeModes().options)).permission(methods)

    fun accept(id: String, frame: JsonValue) {
        if (frame.text("method") != "session/update") return
        val params = frame.at("params") ?: return
        val update = params.at("update") ?: params
        if (!matchesTimelineNativeSession(params, id) || isHiddenAcpTimelineUpdate(params, update)) return
        val change = if (usesConfiguredModesOnly) update.configuredModes() else update.liveModeUpdate()
        if (change == null) return
        record(id, change, beginRead())
    }

    private fun record(id: String, update: AcpPermissionUpdate, order: Long) {
        if (update == AcpPermissionUpdate()) return
        state.update { previous ->
            val session = previous.session(id).merge(update, order)
            previous.copy(sessions = previous.sessions + (id to session))
        }
    }

    suspend fun read(id: String): SessionPermissionState {
        // 历史目录或实时推送已经给出选项时，重读快照无需再次唤起后端。
        val negotiated = methods ?: return SessionPermissionState()
        if (requiresModeRead(id, negotiated)) readModes(id)
        return state.value.permission(id)
    }

    private fun requiresModeRead(id: String, negotiated: AcpMethods) =
        !usesConfiguredModesOnly && negotiated.setMode && negotiated.sessionModes && state.value.session(id).options.order == 0L

    private suspend fun readModes(id: String): String? {
        val order = beginRead()
        val result = call(ACP_SESSION_MODES, obj("sessionId" to id, "backend" to backend)).checkedPermissionReply(id)
        val modes = (result.at("modes") ?: result).nativeModes()
        record(id, modes, order)
        return modes.mode
    }

    suspend fun select(id: String, preset: String, negotiated: AcpMethods): SessionPermissionState {
        if (requiresModeRead(id, negotiated)) readModes(id)
        val current = state.value.session(id)
        val option = current.offered(negotiated, preset)
        if (option == null) {
            throw RemoteSessionException("REMOTE_INVALID_PERMISSION_PRESET", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)
        }
        selectMode(id, requireNotNull(option.nativeModeId), negotiated)
        return state.value.permission(id)
    }

    private suspend fun selectMode(id: String, modeId: String, negotiated: AcpMethods) {
        val sent = beginRead()
        val result = call(ACP_SET_MODE, obj("sessionId" to id, "backend" to backend, "modeId" to modeId)).checkedPermissionReply(id)
        val modes = (result.at("modes") ?: result).nativeModes()
        record(id, modes, beginRead())
        if (modes.mode == modeId) return
        if (modes.mode != null) throw RemoteSessionException("REMOTE_PERMISSION_NOT_CONFIRMED")
        // 标准 ACP 可返回空对象，只有本次写入后的通知或重新读取的当前模式才能确认。
        val pushed = state.value.session(id).mode
        if (pushed.order > sent && pushed.value == modeId) return
        if (!usesConfiguredModesOnly && negotiated.sessionModes && readModes(id) == modeId) return
        throw RemoteSessionException("REMOTE_PERMISSION_NOT_CONFIRMED")
    }
}

private fun JsonValue.liveModeUpdate(): AcpPermissionUpdate? = when (text("sessionUpdate") ?: text("type")) {
    "current_mode_update" -> nativeModes()
    "config_option_update" -> configuredModes()
    else -> null
}

private fun JsonValue.nativeModes() = AcpPermissionUpdate(
    mode = nonBlankText("currentModeId"),
    options = array("availableModes")?.mapNotNull { it.modeOption("id") },
)

private fun JsonValue.configuredModes(): AcpPermissionUpdate? {
    val entries = array("configOptions") ?: return null
    val config = entries.firstOrNull {
        it.text("id") != "thought_level" && it.text("category") != "thought" &&
            (it.text("id") == "mode" || it.text("category") == "mode")
    } ?: return if (entries.isEmpty()) AcpPermissionUpdate(options = emptyList()) else null
    val options = config.array("options")?.flatMap { it.array("options") ?: listOf(it) }
    return AcpPermissionUpdate(mode = config.nonBlankText("currentValue"), options = options?.mapNotNull { it.modeOption("value") })
}

private fun JsonValue.modeOption(key: String): PermissionPresetOption? {
    val id = nonBlankText(key) ?: return null
    val name = nonBlankText("name") ?: return null
    return PermissionPresetOption(id, name, text("description"), nativeModeId = id)
}
