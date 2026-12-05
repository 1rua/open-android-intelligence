package com.openandroidintelligence.mobile.settings.capabilities

import android.icu.lang.UCharacter
import android.icu.lang.UProperty
import android.icu.text.Normalizer2
import androidx.annotation.StringRes
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.CALL_LOG_PLUGIN_ID
import com.openandroidintelligence.mobile.plugins.NOTIFICATION_PLUGIN_ID
import com.openandroidintelligence.mobile.plugins.SCREEN_CAPTURE_PLUGIN_ID
import com.openandroidintelligence.mobile.plugins.SCREEN_CONTROL_PLUGIN_ID
import com.openandroidintelligence.mobile.plugins.SCREEN_READER_PLUGIN_ID
import com.openandroidintelligence.mobile.plugins.SMS_PLUGIN_ID
import com.openandroidintelligence.mobile.plugins.VerifiedCapability
import com.openandroidintelligence.ui.resources.R as UiR

@StringRes
internal fun BuiltInDeviceCapability.titleRes(): Int = when (this) {
    BuiltInDeviceCapability.SCREEN -> UiR.string.capability_screen_title
    BuiltInDeviceCapability.SMS -> UiR.string.capability_sms_title
    BuiltInDeviceCapability.NOTIFICATION -> UiR.string.capability_notification_title
    BuiltInDeviceCapability.CALL -> UiR.string.capability_call_title
}

internal fun isBuiltInPlugin(pluginId: String): Boolean =
    BuiltInDeviceCapability.entries.any { group -> group.operations.any { it.pluginId == pluginId } }

internal fun builtInPage(pluginId: String, capability: String): BuiltInDeviceCapability? =
    BuiltInDeviceCapability.entries.firstOrNull { group ->
        group.operations.any { it.pluginId == pluginId && it.id == capability.substringBefore('@') }
    }

/** 能力名只用于展示，同名的第三方声明仍走各自的授权详情。 */
@StringRes
internal fun genericCapabilityTitleRes(capability: String): Int = when (capability.substringBefore('@')) {
    "$SCREEN_READER_PLUGIN_ID.read" -> UiR.string.capability_detail_title_screen_read
    "$SCREEN_CAPTURE_PLUGIN_ID.capture" -> UiR.string.capability_detail_title_screen_capture
    "$SCREEN_CONTROL_PLUGIN_ID.control" -> UiR.string.capability_detail_title_screen_control
    "$SMS_PLUGIN_ID.query" -> UiR.string.capability_permission_sms_read
    "$SMS_PLUGIN_ID.send" -> UiR.string.capability_permission_sms_send
    "$NOTIFICATION_PLUGIN_ID.query" -> UiR.string.capability_detail_title_notifications_read
    "$CALL_LOG_PLUGIN_ID.query" -> UiR.string.capability_permission_call_log
    else -> UiR.string.settings_plugin_grant_dialog_title
}

internal fun genericCapabilityTitles(
    entries: List<VerifiedCapability>,
    resourceLabel: (Int) -> String,
    numberedLabel: (String, Int) -> String,
): Map<String, String> {
    val identifiers = entries.flatMap { listOf(it.id, it.identity.pluginId) }
        .map(::capabilityTitleKey).filter(String::isNotBlank).toSet()
    val options = entries.map { entry -> capabilityTitleOptions(entry, identifiers, resourceLabel) }
    val optionCounts = options.flatten().groupingBy(::capabilityTitleKey).eachCount()
    val titles = options.map { names -> names.firstOrNull { optionCounts[capabilityTitleKey(it)] == 1 } ?: names.first() }
    // 同一插件仍有重名时统一用清单序号，避免生成的名称与声明标题再次冲突。
    val requiresIndex = titles.distinctBy(::capabilityTitleKey).size != titles.size
    return entries.mapIndexed { index, entry ->
        val title = titles[index]
        entry.key to if (requiresIndex) numberedLabel(title, index + 1) else title
    }.toMap()
}

private fun capabilityTitleOptions(
    entry: VerifiedCapability,
    identifiers: Set<String>,
    resourceLabel: (Int) -> String,
): List<String> {
    val titleRes = genericCapabilityTitleRes(entry.id)
    if (titleRes != UiR.string.settings_plugin_grant_dialog_title) return listOf(resourceLabel(titleRes))
    val schema = JsonFields.obj(entry.schema)
    // 只取已验签 Schema 顶层的展示文案，不用参数声明推测能力动作。
    return listOf("title", "description").mapNotNull { key ->
        JsonFields.string(schema, key)?.let { capabilityDisplayLabel(it, identifiers) }
    }.distinctBy(::capabilityTitleKey).ifEmpty { listOf(resourceLabel(titleRes)) }
}

private fun capabilityDisplayLabel(text: String, identifiers: Set<String>): String? {
    // 不接受显式重排标题的控制符，避免两个不同的授权名称在界面中读起来相同。
    val containsControl = text.codePoints().anyMatch { point ->
        Character.isISOControl(point) || UCharacter.hasBinaryProperty(point, UProperty.BIDI_CONTROL)
    }
    if (containsControl) return null
    val key = capabilityTitleKey(text)
    if (!visibleTitleGlyph.containsMatchIn(key) || identifierInTitle.containsMatchIn(key)) return null
    if (identifiers.any(key::contains)) return null
    return text.trim()
}

// 比较时忽略默认不可见字符。实际显示保留表情连接符和本地文字形态。
private fun capabilityTitleKey(text: String): String = Normalizer2.getNFKCCasefoldInstance().normalize(text).trim()

private val visibleTitleGlyph = Regex("""[\p{L}\p{N}\p{P}\p{S}&&[^\u2800]]""")
// 按插件标识的有效首段查找，仍允许 ID 紧贴本地文字，并保留以数字开头的文件名。
private val identifierInTitle = Regex(
    """(?<![a-z0-9_-])[a-z][a-z0-9]*+\.[a-z]|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}""",
)

internal fun isScreenCapability(entry: VerifiedCapability): Boolean =
    entry.primitives.any { it.startsWith("kernel.screen.") }
