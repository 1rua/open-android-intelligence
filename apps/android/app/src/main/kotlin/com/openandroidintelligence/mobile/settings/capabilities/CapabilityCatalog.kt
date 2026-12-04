package com.openandroidintelligence.mobile.settings.capabilities

import androidx.annotation.StringRes
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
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

internal fun isScreenCapability(entry: VerifiedCapability): Boolean =
    entry.primitives.any { it.startsWith("kernel.screen.") }
