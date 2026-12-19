package com.openandroidintelligence.mobile.settings.capabilities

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
import androidx.compose.material.icons.filled.BatterySaver
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Sms
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.openandroidintelligence.mobile.BuildConfig
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.PlatformSettingsEnvironment
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.onboarding.backgroundAccessEntry
import com.openandroidintelligence.mobile.onboarding.resolvePermissionStatus
import com.openandroidintelligence.mobile.onboarding.screens.PermissionCard
import com.openandroidintelligence.mobile.phone.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.phone.standby.requestPhoneBackgroundAccess
import com.openandroidintelligence.mobile.settings.SettingsPageColumn
import com.openandroidintelligence.mobile.settings.SettingsPageScaffold
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
internal fun DeviceCapabilitiesScreen(
    environment: PlatformSettingsEnvironment,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
    onOpenCapability: (BuiltInDeviceCapability) -> Unit,
) {
    val preferences by environment.phoneSettings.state.collectAsState()
    val capabilities = BuiltInDeviceCapability.entries.associateWith { group ->
        BuildConfig.ALLOW_PHONE_CONTROL && preferences.capabilityPolicy(group.policyKey).enabled
    }
    SettingsPageScaffold(stringResource(UiR.string.capability_settings_title), presentation, onBack) { padding ->
        SettingsPageColumn(padding) {
            val entries = BuiltInDeviceCapability.entries
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                entries.forEach { group ->
                    CapabilityRow(group, capabilities.getValue(group)) { onOpenCapability(group) }
                }
            }
            if (BuildConfig.ALLOW_PHONE_CONTROL) BackgroundAccessCard()
        }
    }
}

/** 每次从系统设置回到当前页面都重新读取，兼顾手动授予和撤销。 */
@Composable
private fun BackgroundAccessCard() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var status by remember(context) { mutableStateOf(resolvePermissionStatus(context, backgroundAccessEntry)) }
    DisposableEffect(context, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) status = resolvePermissionStatus(context, backgroundAccessEntry)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    PermissionCard(
        backgroundAccessEntry, status, ListItemDefaults.segmentedShapes(0, 1),
        onRequest = { requestPhoneBackgroundAccess(context) },
        containerColor = MaterialTheme.colorScheme.surface,
        leadingContent = { BackgroundAccessSymbol() },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BackgroundAccessSymbol() {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.size(Dimensions.LeadingIconContainer + Dimensions.SpaceSmall)
            .background(colors.secondaryContainer, MaterialShapes.Circle.toShape()),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Default.BatterySaver, null, tint = colors.onSecondaryContainer, modifier = Modifier.size(Dimensions.Icon))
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
