package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal const val DEFAULT_REMOTE_PERMISSION_PRESET = "workspace-write"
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
        ?: inferCodexPermissionPreset(value) ?: settings?.let(::inferCodexPermissionPreset)
}

private fun inferCodexPermissionPreset(value: JsonValue): String? {
    val approval = value.nonBlankText("approvalPolicy")
    val sandbox = value.at("sandbox")?.sandboxType() ?: value.at("sandboxPolicy")?.sandboxType()
    return when {
        approval == "never" || sandbox == FULL_ACCESS_PRESET || sandbox == "dangerFullAccess" ->
            FULL_ACCESS_PRESET
        approval != null || sandbox != null || value.at("approvalPolicy") is JsonValue.JObject ->
            DEFAULT_REMOTE_PERMISSION_PRESET
        else -> null
    }
}

private fun JsonValue.sandboxType(): String? = stringValue()?.trim()?.takeIf(String::isNotEmpty) ?: nonBlankText("type")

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
