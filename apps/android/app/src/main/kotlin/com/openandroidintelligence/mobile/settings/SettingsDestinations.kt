package com.openandroidintelligence.mobile.settings

import android.net.Uri
import androidx.annotation.StringRes
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.SettingsRoutes
import com.openandroidintelligence.mobile.phone.BuiltInDeviceCapability
import com.openandroidintelligence.ui.resources.R as UiR

/** 分发版本共享导航归属，设置摘要仅介绍该版本实际提供的入口。 */
internal enum class SettingsCategory(
    @param:StringRes val labelRes: Int,
    val route: String,
    @param:StringRes val summaryRes: Int,
) {
    APPEARANCE(UiR.string.settings_title_appearance, SettingsRoutes.APPEARANCE, UiR.string.settings_summary_appearance),
    CONNECTION(UiR.string.settings_title_connection, SettingsRoutes.GATEWAY, UiR.string.settings_summary_connection),
    NOTIFICATIONS(UiR.string.settings_title_notifications, SettingsRoutes.REMINDERS, UiR.string.settings_summary_notifications),
    CAPABILITIES(UiR.string.capability_settings_title, SettingsRoutes.PAIRING, UiR.string.phone_settings_summary),
    SECURITY(UiR.string.settings_title_security, SettingsRoutes.SECURITY,
        if (BuildConfig.ALLOW_PHONE_CONTROL) UiR.string.settings_summary_security else UiR.string.settings_audit_entry_desc),
    ADVANCED(UiR.string.settings_title_advanced, SettingsRoutes.ADVANCED, UiR.string.settings_summary_advanced),
}

internal fun builtInCapabilityRoute(pageKey: String): String =
    "settings/device-capability/${Uri.encode(pageKey)}"

internal val notificationReadingRoute: String get() = builtInCapabilityRoute(BuiltInDeviceCapability.NOTIFICATION.routeKey)

internal fun canonicalSettingsRoute(route: String): String = when (route) {
    SettingsRoutes.NOTIFICATIONS -> notificationReadingRoute
    SettingsRoutes.SCREEN_CAPABILITY -> builtInCapabilityRoute(BuiltInDeviceCapability.SCREEN.routeKey)
    else -> route
}

internal fun settingsOwner(route: String): String? = when {
    route == SettingsRoutes.OVERVIEW -> null
    route == SettingsRoutes.CONNECTION_DETAILS -> SettingsRoutes.GATEWAY
    route in setOf(SettingsRoutes.AUDIT_LOG) -> SettingsRoutes.SECURITY
    route in setOf(SettingsRoutes.NOTIFICATIONS, SettingsRoutes.SCREEN_CAPABILITY) || route.startsWith("settings/device-capability/") -> SettingsRoutes.PAIRING
    route in setOf(SettingsRoutes.APP_UPDATES, SettingsRoutes.BUILD_DETAILS, SettingsRoutes.LICENSES, SettingsRoutes.BACKUP, SettingsRoutes.LOGS) ->
        SettingsRoutes.ADVANCED
    SettingsCategory.entries.any { it.route == route } -> SettingsRoutes.OVERVIEW
    else -> null
}
