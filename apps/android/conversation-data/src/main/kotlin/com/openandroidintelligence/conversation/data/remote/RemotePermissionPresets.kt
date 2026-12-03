package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal const val DEFAULT_REMOTE_PERMISSION_PRESET = "workspace-write"
private const val READ_ONLY_PRESET = "read-only"
private const val FULL_ACCESS_PRESET = "danger-full-access"
private val standardPermissionOptions = listOf(
    PermissionPresetOption(DEFAULT_REMOTE_PERMISSION_PRESET, DEFAULT_REMOTE_PERMISSION_PRESET),
    PermissionPresetOption(FULL_ACCESS_PRESET, FULL_ACCESS_PRESET),
)

internal fun standardPermissionState(preset: String? = null): SessionPermissionState = SessionPermissionState(
    currentPreset = preset ?: DEFAULT_REMOTE_PERMISSION_PRESET,
    options = standardPermissionOptions,
    supported = true,
)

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
    // 同时收到多个设置时，已知的、更严格的沙箱优先；有冲突时不能推断完全权限。
    if (READ_ONLY_PRESET in sandboxes) return READ_ONLY_PRESET
    if (DEFAULT_REMOTE_PERMISSION_PRESET in sandboxes) return DEFAULT_REMOTE_PERMISSION_PRESET
    if (sandboxes.isEmpty() || sandboxes.any { it != FULL_ACCESS_PRESET }) return null

    val approvals = listOfNotNull(value.at("approvalPolicy"), settings?.at("approvalPolicy"))
        .filterNot(JsonValue::isAbsentPolicy)
    return FULL_ACCESS_PRESET.takeIf { approvals.isNotEmpty() && approvals.all { it.stringValue()?.trim() == "never" } }
}

private fun JsonValue.codexSandboxPreset(): String? = when (stringValue()?.trim() ?: nonBlankText("type")) {
    "readOnly", READ_ONLY_PRESET -> READ_ONLY_PRESET
    "workspaceWrite", DEFAULT_REMOTE_PERMISSION_PRESET -> DEFAULT_REMOTE_PERMISSION_PRESET
    "dangerFullAccess", FULL_ACCESS_PRESET -> FULL_ACCESS_PRESET
    else -> null
}

private fun JsonValue.isAbsentPolicy(): Boolean = this == JsonValue.JNull || stringValue()?.isBlank() == true

/** 较早发出的历史或恢复请求即使最后返回，也不能覆盖随后确认的预设。 */
internal class RemotePermissionPresetCache {
    private data class Entry(val preset: String, val order: Long)

    private val order = AtomicLong()
    private val entries = ConcurrentHashMap<String, Entry>()

    fun beginRead(): Long = order.incrementAndGet()

    operator fun get(sessionId: String): String? = entries[sessionId]?.preset

    fun recordRead(sessionId: String, preset: String?, readOrder: Long) {
        if (preset == null) return
        entries.compute(sessionId) { _, current ->
            if (current == null || readOrder > current.order) Entry(preset, readOrder) else current
        }
    }

    fun recordSelection(sessionId: String, preset: String) {
        entries.compute(sessionId) { _, _ -> Entry(preset, order.incrementAndGet()) }
    }
}
