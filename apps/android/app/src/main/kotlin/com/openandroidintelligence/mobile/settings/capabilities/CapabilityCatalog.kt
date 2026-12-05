package com.openandroidintelligence.mobile.settings.capabilities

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
    val identifiers = entries.flatMap { listOf(it.id, it.identity.pluginId) }.filter(String::isNotBlank).toSet()
    val options = entries.map { entry -> capabilityTitleOptions(entry, identifiers, resourceLabel) }
    val optionCounts = options.flatten().groupingBy(String::lowercase).eachCount()
    val titles = options.map { names -> names.firstOrNull { optionCounts[it.lowercase()] == 1 } ?: names.first() }
    val titleCounts = titles.groupingBy(String::lowercase).eachCount()
    return entries.mapIndexed { index, entry ->
        val title = titles[index]
        // 文案仍重复时，序号与插件清单的能力顺序一致。
        entry.key to if (titleCounts[title.lowercase()] == 1) title else numberedLabel(title, index + 1)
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
        JsonFields.string(schema, key)?.trim()?.takeIf { isDisplayLabel(it, identifiers) }
    }.distinctBy(String::lowercase).ifEmpty { listOf(resourceLabel(titleRes)) }
}

private fun isDisplayLabel(text: String, identifiers: Set<String>): Boolean =
    text.isNotEmpty() && text.none(Char::isISOControl) && !identifierInTitle.containsMatchIn(text) &&
        identifiers.none { text.contains(it, ignoreCase = true) }

private val identifierInTitle = Regex(
    """(?i)\b(?:(?:[a-z][a-z0-9-]*\.){2,}[a-z][a-z0-9_-]*|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})\b""",
)

internal fun isScreenCapability(entry: VerifiedCapability): Boolean =
    entry.primitives.any { it.startsWith("kernel.screen.") }
