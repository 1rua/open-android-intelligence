package com.openandroidintelligence.mobile.settings.capabilities

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Sms
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.components.SettingsNavigationItem
import com.openandroidintelligence.conversation.components.SettingsSegmentedList
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.kernel.PairingGrantState
import com.openandroidintelligence.kernel.PairingGrantStateHolder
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun capabilityHost(context: Context, environment: PlatformSettingsEnvironment): ProductionPluginHost? =
    (context.applicationContext as? OpenAndroidIntelligenceApplication)?.pluginHost?.takeIf { environment.pluginRuntimesWired }

/** 保存先发布拒绝状态，再完成审计。只有写入结束后仍存在的错误才是要展示的失败。 */
@Composable
internal fun rememberCommittedGrant(grants: PairingGrantStateHolder): PairingGrantState? {
    return key(grants) {
        val current = grants.state.collectAsState().value
        // 首次打开可能恰好遇到写入中的保护状态，确认前不把它当成已关闭。
        val confirmed = produceState(current?.takeIf { it.localError == null }, current) {
            if (current?.localError == null) {
                value = current
            } else {
                // 在后台等待正在进行的写入释放授权锁，不阻塞绘制，也不改变内核的拒绝决定。
                val failed = withContext(Dispatchers.IO) { grants.withCurrentGrantSnapshot(current) { true } }
                if (failed == true) value = current
            }
        }
        if (current?.localError == null) current else confirmed.value
    }
}

@Composable
internal fun DeviceCapabilitiesScreen(
    environment: PlatformSettingsEnvironment,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    onOpenCapability: (BuiltInDeviceCapability) -> Unit,
    onOpenPlugins: () -> Unit,
) {
    val host = capabilityHost(LocalContext.current, environment)
    val grant = rememberCommittedGrant(environment.pairingGrants)
    val capabilities = remember(host, grant) {
        BuiltInDeviceCapability.entries.associateWith { group ->
            if (host == null) false else grant?.capabilityPolicy(group.policyKey)?.enabled
        }
    }
    SettingsPageScaffold(stringResource(UiR.string.capability_settings_title), presentation, onBack) { padding ->
        SettingsPageColumn(padding) {
            val entries = BuiltInDeviceCapability.entries
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                entries.forEach { group ->
                    CapabilityRow(group, capabilities.getValue(group)) { onOpenCapability(group) }
                }
            }
            SectionLabel(stringResource(UiR.string.capability_more))
            SettingsSegmentedList(1) {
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
private fun CapabilityRow(group: BuiltInDeviceCapability, enabled: Boolean?, onClick: () -> Unit) {
    SegmentedListItem(
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(group.ordinal, BuiltInDeviceCapability.entries.size),
        modifier = Modifier.testTag("capability-entry:${group.routeKey}").semantics { role = Role.Button },
        verticalAlignment = Alignment.CenterVertically,
        leadingContent = { CapabilitySymbol(group) },
        supportingContent = {
            if (enabled == null) {
                Spacer(Modifier.height(with(LocalDensity.current) { MaterialTheme.typography.bodySmall.lineHeight.toDp() }))
            } else {
                Text(
                    stringResource(if (enabled) UiR.string.capability_status_enabled else UiR.string.capability_switch_off),
                    color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        trailingContent = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) },
    ) { Text(stringResource(group.titleRes()), style = MaterialTheme.typography.titleMedium) }
}

/** 与设置首页使用同一套图形和主题色，列表和详情中同一能力始终显示相同的符号。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CapabilitySymbol(group: BuiltInDeviceCapability) {
    val colors = MaterialTheme.colorScheme
    val (icon, shape) = when (group) {
        BuiltInDeviceCapability.SCREEN -> Icons.Default.Smartphone to MaterialShapes.Square
        BuiltInDeviceCapability.SMS -> Icons.Default.Sms to MaterialShapes.Cookie4Sided
        BuiltInDeviceCapability.NOTIFICATION -> Icons.Default.Notifications to MaterialShapes.Circle
        BuiltInDeviceCapability.CALL -> Icons.Default.Call to MaterialShapes.Gem
    }
    val (container, foreground) = when (group) {
        BuiltInDeviceCapability.SMS -> colors.primaryContainer to colors.onPrimaryContainer
        BuiltInDeviceCapability.NOTIFICATION -> colors.tertiaryContainer to colors.onTertiaryContainer
        else -> colors.secondaryContainer to colors.onSecondaryContainer
    }
    Box(
        Modifier.size(Dimensions.LeadingIconContainer + Dimensions.SpaceSmall).background(container, shape.toShape()),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = foreground, modifier = Modifier.size(Dimensions.Icon)) }
}

/** 从返回系统设置或监听服务连接事件刷新读取状态。 */
@Composable
internal fun rememberNotificationListenerConnected(
    binding: NotificationBindingPort = NotificationControlRegistry.bindingPort(),
    refreshKey: Any? = Unit,
): State<Boolean> = remember(binding, refreshKey) { binding.observeListenerConnected() }
    .collectAsState(initial = remember(binding, refreshKey) { binding.isListenerConnected() })
