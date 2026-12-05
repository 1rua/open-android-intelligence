package com.openandroidintelligence.mobile.settings.capabilities

import android.content.Context
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Assignment
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.components.SettingsNavigationItem
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.components.SettingsTone
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.PlatformSettingsEnvironment
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.ProductionPluginHost
import com.openandroidintelligence.mobile.settings.SectionLabel
import com.openandroidintelligence.mobile.settings.SettingsPageColumn
import com.openandroidintelligence.mobile.settings.SettingsPageScaffold
import com.openandroidintelligence.notification.control.NotificationBindingPort
import com.openandroidintelligence.notification.control.NotificationControlRegistry
import com.openandroidintelligence.ui.resources.R as UiR

internal fun capabilityHost(context: Context, environment: PlatformSettingsEnvironment): ProductionPluginHost? =
    (context.applicationContext as? OpenAndroidIntelligenceApplication)?.pluginHost?.takeIf { environment.pluginRuntimesWired }

@Composable
internal fun DeviceCapabilitiesScreen(
    environment: PlatformSettingsEnvironment,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    onOpenCapability: (BuiltInDeviceCapability) -> Unit,
    onOpenPlugins: () -> Unit,
) {
    val host = capabilityHost(LocalContext.current, environment)
    val grant = environment.pairingGrants.state.collectAsState().value
    val capabilities = remember(host, grant) {
        BuiltInDeviceCapability.entries.associateWith { host?.deviceCapabilityPolicy(it)?.enabled == true }
    }
    SettingsPageScaffold(stringResource(UiR.string.capability_settings_title), presentation, onBack) { padding ->
        SettingsPageColumn(padding) {
            SettingsSectionCard {
                BuiltInDeviceCapability.entries.forEachIndexed { index, group ->
                    if (index > 0) HorizontalDivider(Modifier.padding(vertical = Dimensions.SpaceSmall))
                    CapabilityRow(group, capabilities.getValue(group)) { onOpenCapability(group) }
                }
            }
            SectionLabel(stringResource(UiR.string.capability_more))
            SettingsSectionCard {
                SettingsNavigationItem(
                    headline = stringResource(UiR.string.capability_plugins),
                    supporting = stringResource(UiR.string.capability_manage_plugins),
                    icon = Icons.Default.Extension,
                    onClick = onOpenPlugins,
                    modifier = Modifier.testTag("capability-entry:plugins"),
                )
            }
        }
    }
}

@Composable
private fun CapabilityRow(group: BuiltInDeviceCapability, enabled: Boolean, onClick: () -> Unit) {
    SettingsNavigationItem(
        headline = stringResource(group.titleRes()),
        supporting = stringResource(if (enabled) UiR.string.capability_status_enabled else UiR.string.capability_switch_off),
        icon = when (group) {
            BuiltInDeviceCapability.SCREEN -> Icons.Default.Visibility
            BuiltInDeviceCapability.SMS -> Icons.Default.Sms
            BuiltInDeviceCapability.NOTIFICATION -> Icons.Default.Assignment
            BuiltInDeviceCapability.CALL -> Icons.Default.Call
        },
        tone = if (enabled) SettingsTone.PRIMARY else SettingsTone.NEUTRAL,
        onClick = onClick,
        modifier = Modifier.testTag("capability-entry:${group.routeKey}"),
    )
}

/** 从返回系统设置或监听服务连接事件刷新读取状态。 */
@Composable
internal fun rememberNotificationListenerConnected(
    binding: NotificationBindingPort = NotificationControlRegistry.bindingPort(),
    refreshKey: Any? = Unit,
): State<Boolean> = remember(binding, refreshKey) { binding.observeListenerConnected() }
    .collectAsState(initial = remember(binding, refreshKey) { binding.isListenerConnected() })
