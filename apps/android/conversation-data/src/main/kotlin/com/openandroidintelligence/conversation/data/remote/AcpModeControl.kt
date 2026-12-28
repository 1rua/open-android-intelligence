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

internal const val ACP_SELECT_PERMISSION = "dsh/selectPermission"
internal const val ACP_SESSION_MODES = "dsh/sessionModes"
internal const val ACP_SET_MODE = "session/set_mode"

internal data class AcpMethods(
    val loadSession: Boolean,
    val selectPermission: Boolean,
    val sessionModes: Boolean,
    val setMode: Boolean,
    /** 未提供方法清单时仍可尝试读取旧宿主扩展。 */
    val sessionCommands: Boolean?,
) {
    val canSelect get() = selectPermission || setMode
}

/** 控制帧、历史和主动查询会分开抵达，目录与两个当前值分别防止旧回包覆盖。 */
private data class Reported<T>(val value: T? = null, val order: Long = 0) {
    fun merge(incoming: T?, sequence: Long): Reported<T> =
        if (incoming == null || sequence <= order) this else Reported(incoming, sequence)
}

private data class AcpPermissionUpdate(
    val preset: String? = null,
    val mode: String? = null,
    val options: List<PermissionPresetOption>? = null,
)

private data class AcpSessionPermission(
    val preset: Reported<String> = Reported(),
    val mode: Reported<String> = Reported(),
    val options: Reported<List<PermissionPresetOption>> = Reported(),
) {
    fun merge(update: AcpPermissionUpdate, order: Long) = AcpSessionPermission(
        preset.merge(update.preset, order), mode.merge(update.mode, order), options.merge(update.options, order),
    )

    /** 权限预设按协议提供，原生模式按会话加载。保留两个当前值，面板优先展示最后确认的一项。 */
    fun permission(methods: AcpMethods?): SessionPermissionState {
        if (methods == null || !methods.canSelect) return SessionPermissionState()
        val presets = if (methods.selectPermission) standardPermissionState().options else emptyList()
        val native = if (methods.setMode) options.value.orEmpty() else emptyList()
        val currentMode = mode.value?.takeIf { methods.setMode && (!methods.selectPermission || mode.order >= preset.order) }
        val selected = currentMode?.let(::modeKey) ?: preset.value?.takeIf { methods.selectPermission }
        // 当前模式可先于目录到达。补齐展示身份，不将未经目录确认的模式开放为新的写入选项。
        val current = if (currentMode != null && native.none { it.nativeModeId == currentMode }) {
            listOf(PermissionPresetOption(modeKey(currentMode), currentMode, nativeModeId = currentMode, displayOnly = true))
        } else emptyList()
        return SessionPermissionState(selected, native + current + presets, supported = true)
    }

    fun offered(methods: AcpMethods, key: String): PermissionPresetOption? {
        if (methods.setMode) options.value?.singleOrNull { it.value == key }?.let { return it }
        if (!methods.selectPermission) return null
        return standardPermissionState().options.singleOrNull { it.value == key }
    }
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
    private val state = MutableStateFlow(AcpPermissionState())
    val methods get() = state.value.methods

    fun negotiate(methods: AcpMethods) = state.update { it.copy(methods = methods) }

    fun capabilities(base: Set<SessionCapability>): Set<SessionCapability> {
        val negotiated = methods ?: return base
        if (base.isEmpty() || !negotiated.canSelect) return base
        return buildSet {
            addAll(base)
            add(SessionCapability.PERMISSION_PRESETS)
            if (negotiated.setMode) add(SessionCapability.SESSION_MODES)
        }
    }

    fun observe(id: String): Flow<RemoteQuickControlUpdate> = state
        // 尚未收到协商结果时，不把未知状态误报成不支持。
        .filter { it.methods != null }
        .map { RemoteQuickControlUpdate.PermissionUpdated(it.permission(id)) }
        .distinctUntilChanged()

    fun beginRead() = sequence.incrementAndGet()

    fun snapshot(id: String, result: JsonValue, order: Long) {
        val modes = result.at("modes")?.nativeModes() ?: result.configuredModes() ?: AcpPermissionUpdate()
        record(id, modes.copy(preset = result.nonBlankText("permissionPreset")), order)
    }

    fun accept(id: String, frame: JsonValue) {
        if (frame.text("method") != "session/update") return
        val params = frame.at("params") ?: return
        val update = params.at("update") ?: params
        if (!matchesTimelineNativeSession(params, id) || isHiddenAcpTimelineUpdate(params, update)) return
        val change = update.liveModeUpdate() ?: return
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
        if (negotiated.setMode && negotiated.sessionModes && state.value.session(id).options.value.isNullOrEmpty()) readModes(id)
        return state.value.permission(id)
    }

    private suspend fun readModes(id: String): String? {
        val order = beginRead()
        val result = call(ACP_SESSION_MODES, obj("sessionId" to id, "backend" to backend)).checkedPermissionReply(id)
        val modes = (result.at("modes") ?: result).nativeModes()
        record(id, modes, order)
        return modes.mode
    }

    suspend fun select(id: String, preset: String, negotiated: AcpMethods): SessionPermissionState {
        // 原生目录暂时不可用时，已经展示的协议预设仍走自己的写入通路。
        val offered = state.value.session(id).offered(negotiated, preset) != null
        if (!offered && negotiated.setMode && negotiated.sessionModes) readModes(id)
        val current = state.value.session(id)
        val option = current.offered(negotiated, preset)
        if (option == null) {
            throw RemoteSessionException("REMOTE_INVALID_PERMISSION_PRESET", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)
        }
        val modeId = option.nativeModeId
        if (modeId != null) selectMode(id, modeId, negotiated) else selectPreset(id, preset)
        return state.value.permission(id)
    }

    private suspend fun selectPreset(id: String, preset: String) {
        val result = call(ACP_SELECT_PERMISSION, obj("sessionId" to id, "backend" to backend, "preset" to preset)).checkedPermissionReply(id)
        val confirmed = result.nonBlankText("preset") ?: result.nonBlankText("permissionPreset")
            ?: throw RemoteSessionException("REMOTE_PERMISSION_NOT_CONFIRMED")
        record(id, AcpPermissionUpdate(preset = confirmed), beginRead())
    }

    private suspend fun selectMode(id: String, modeId: String, negotiated: AcpMethods) {
        val sent = beginRead()
        val result = call(ACP_SET_MODE, obj("sessionId" to id, "backend" to backend, "modeId" to modeId)).checkedPermissionReply(id)
        val modes = (result.at("modes") ?: result).nativeModes()
        record(id, modes, beginRead())
        if (modes.mode != null) return
        // 标准 ACP 可返回空对象，只有本次写入后的通知或重新读取的当前模式才能确认。
        val pushed = state.value.session(id).mode
        if (pushed.order > sent && pushed.value == modeId) return
        if (negotiated.sessionModes && readModes(id) == modeId) return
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
    val config = array("configOptions")?.firstOrNull {
        it.text("id") == "mode" || it.text("category") == "mode"
    } ?: return null
    val options = config.array("options")?.flatMap { it.array("options") ?: listOf(it) }
    return AcpPermissionUpdate(mode = config.nonBlankText("currentValue"), options = options?.mapNotNull { it.modeOption("value") })
}

private fun modeKey(id: String): String =
    if (id.startsWith("acp-mode:") || standardPermissionState().options.any { it.value == id }) "acp-mode:$id" else id

private fun JsonValue.modeOption(key: String): PermissionPresetOption? {
    val id = nonBlankText(key) ?: return null
    val name = nonBlankText("name") ?: return null
    // 保留标准权限值的含义。与预设同名的模式通过独立选择键传回，RPC 仍发送原始 ID。
    return PermissionPresetOption(modeKey(id), name, text("description"), nativeModeId = id)
}
