package com.openandroidintelligence.mobile.settings.capabilities

import androidx.annotation.StringRes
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

internal fun isScreenCapability(entry: VerifiedCapability): Boolean =
    entry.primitives.any { it.startsWith("kernel.screen.") }
