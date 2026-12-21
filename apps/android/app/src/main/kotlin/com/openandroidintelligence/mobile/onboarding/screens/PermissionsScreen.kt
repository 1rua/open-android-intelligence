package com.openandroidintelligence.mobile.onboarding.screens

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ScreenShare
import androidx.compose.material.icons.outlined.Assistant
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.SimCard
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.components.SettingsSegmentedList
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.mobile.ConversationBubbleSettingsItem
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.LiveUpdatesSettingsItem
import com.openandroidintelligence.mobile.onboarding.BACKGROUND_ACCESS
import com.openandroidintelligence.mobile.onboarding.PermissionEntry
import com.openandroidintelligence.mobile.onboarding.PermissionGroup
import com.openandroidintelligence.mobile.onboarding.PermissionStatus
import com.openandroidintelligence.mobile.onboarding.components.OnboardingStepHeader
import com.openandroidintelligence.ui.resources.R as UiR

/** 只有用户点选某一项才申请相应访问权限，跳过与下一步始终可用。 */
@Composable
fun PermissionsScreen(
    entries: List<PermissionEntry>,
    statuses: Map<String, PermissionStatus>,
    onRequestPermission: (String) -> Unit,
    onOpenSystemSettings: (String) -> Unit,
    onNext: () -> Unit,
    onSkipOptional: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().testTag("onboarding-permissions"), horizontalAlignment = Alignment.CenterHorizontally) {
        OnboardingStepHeader(stringResource(UiR.string.onboarding_access_step), 3, 5, onBack)
        Column(
            Modifier.weight(1f).widthIn(max = Dimensions.FormWidth).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(Dimensions.ScreenHorizontal),
        ) {
            StepIntroduction(
                stringResource(UiR.string.onboarding_permissions_title),
                stringResource(UiR.string.onboarding_permissions_intro),
            )
            PermissionGroups(entries, statuses, onRequestPermission, onOpenSystemSettings)
            if (entries.any { it.id == "notifications" }) NotificationOptions()
            if (BuildConfig.ALLOW_PHONE_CONTROL) {
                PermissionHeading(stringResource(UiR.string.perm_notice_title))
                Text(
                    stringResource(UiR.string.perm_notice_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        OnboardingNextAction(stringResource(UiR.string.perm_action_next), "onboarding-permissions-next", onNext) {
            TextButton(
                onClick = onSkipOptional,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.heightIn(min = Dimensions.MinimumTouchTarget).testTag("onboarding-permissions-skip"),
            ) {
                Text(stringResource(UiR.string.perm_action_skip_optional))
            }
        }
    }
}

@Composable
private fun PermissionGroups(
    entries: List<PermissionEntry>,
    statuses: Map<String, PermissionStatus>,
    onRequest: (String) -> Unit,
    onOpenSettings: (String) -> Unit,
) {
    if (entries.isEmpty()) {
        PermissionHeading(stringResource(UiR.string.perm_screen_empty))
        return
    }
    entries.groupBy { entry ->
        when {
            entry.group == PermissionGroup.DEVICE_CAPABILITY -> UiR.string.onboarding_permissions_device
            entry.isSpecialSystemAccess -> UiR.string.onboarding_permissions_tools
            else -> UiR.string.onboarding_permissions_apps
        }
    }.forEach { (title, items) ->
        PermissionHeading(stringResource(title))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            items.forEachIndexed { index, entry ->
                val status = statuses[entry.id] ?: PermissionStatus.UNKNOWN
                PermissionCard(
                    entry, status, ListItemDefaults.segmentedShapes(index, items.size),
                    onRequest = { onRequest(entry.id) }, onOpenSettings = { onOpenSettings(entry.id) },
                )
            }
        }
    }
}

@Composable
private fun NotificationOptions() {
    PermissionHeading(stringResource(UiR.string.onboarding_notifications_more))
    SettingsSegmentedList(if (Build.VERSION.SDK_INT >= 36) 2 else 1) { index ->
        if (index == 0) ConversationBubbleSettingsItem() else LiveUpdatesSettingsItem()
    }
}

@Composable
private fun PermissionHeading(title: String) {
    Text(
        title,
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(top = Dimensions.SpaceLarge, bottom = Dimensions.SpaceSmall).semantics { heading() },
    )
}

@Composable
internal fun PermissionCard(
    entry: PermissionEntry,
    status: PermissionStatus,
    shapes: ListItemShapes,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit = onRequest,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    leadingContent: @Composable () -> Unit = { Icon(entry.icon(), null, tint = MaterialTheme.colorScheme.primary) },
) {
    val detail = if (entry.id == BACKGROUND_ACCESS) backgroundAccessDetail(status, onOpenSettings)
        else permissionDetail(entry, status, onRequest, onOpenSettings)
    val accent = when (status) {
        PermissionStatus.GRANTED -> LocalAppStateColors.current.success
        PermissionStatus.BLOCKED -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    SegmentedListItem(
        modifier = Modifier.fillMaxWidth().testTag("permission-card-${entry.id}"),
        shapes = shapes,
        colors = ListItemDefaults.segmentedColors(containerColor = containerColor),
        leadingContent = leadingContent,
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                Text(stringResource(entry.purposeRes), style = MaterialTheme.typography.bodyMedium)
                PermissionActionRow(detail, accent)
            }
        },
    ) {
        Text(stringResource(entry.displayNameRes), style = MaterialTheme.typography.titleMedium)
    }
}

private data class PermissionDetail(
    val status: String,
    val actionText: String? = null,
    val action: (() -> Unit)? = null,
)

@Composable
private fun permissionDetail(
    entry: PermissionEntry,
    status: PermissionStatus,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit,
): PermissionDetail {
    val role = entry.systemRole != null
    if (status == PermissionStatus.UNSUPPORTED) {
        return PermissionDetail(
            stringResource(if (role) UiR.string.perm_status_role_unsupported else UiR.string.perm_status_device_unsupported),
        )
    }
    if (status == PermissionStatus.GRANTED) return grantedDetail(entry)
    val settings = stringResource(UiR.string.perm_action_settings)
    return when {
        role -> PermissionDetail(
            stringResource(if (status == PermissionStatus.UNKNOWN) UiR.string.common_status_unknown else UiR.string.perm_status_role_not_set),
            settings, onRequest,
        )
        entry.id == "screen_capture" -> PermissionDetail(
            stringResource(UiR.string.onboarding_accessibility_disabled), settings, onOpenSettings,
        )
        entry.id == "notification_access" -> PermissionDetail(
            stringResource(UiR.string.onboarding_listener_off), settings, onOpenSettings,
        )
        status == PermissionStatus.BLOCKED -> PermissionDetail(
            stringResource(UiR.string.perm_status_blocked), settings, onOpenSettings,
        )
        else -> PermissionDetail(
            stringResource(UiR.string.perm_status_not_granted), stringResource(UiR.string.perm_action_enable), onRequest,
        )
    }
}

@Composable
private fun backgroundAccessDetail(status: PermissionStatus, action: () -> Unit): PermissionDetail {
    val label = when (status) {
        PermissionStatus.GRANTED -> UiR.string.perm_status_granted
        PermissionStatus.UNKNOWN -> UiR.string.common_status_unknown
        else -> UiR.string.perm_status_not_granted
    }
    val button = if (status == PermissionStatus.GRANTED) UiR.string.perm_action_settings else UiR.string.perm_action_enable
    return PermissionDetail(stringResource(label), stringResource(button), action)
}

@Composable
private fun grantedDetail(entry: PermissionEntry): PermissionDetail {
    val label = when (entry.id) {
        "screen_capture" -> UiR.string.onboarding_accessibility_enabled
        "notification_access" -> UiR.string.onboarding_listener_on
        "assistant_role" -> UiR.string.perm_status_role_granted
        else -> UiR.string.perm_status_granted
    }
    return PermissionDetail(stringResource(label), if (entry.systemRole != null) stringResource(UiR.string.perm_action_role_set) else null)
}

@Composable
private fun PermissionActionRow(detail: PermissionDetail, accent: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = detail.status,
            style = MaterialTheme.typography.labelMedium,
            color = accent,
            modifier = Modifier.weight(1f),
        )
        if (detail.action != null) {
            FilledTonalButton(
                onClick = detail.action,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.heightIn(min = Dimensions.MinimumTouchTarget),
            ) { Text(requireNotNull(detail.actionText)) }
        } else if (detail.actionText != null) {
            Text(detail.actionText, style = MaterialTheme.typography.labelMedium, color = accent)
        }
    }
}

private fun PermissionEntry.icon(): ImageVector = when (id) {
    BACKGROUND_ACCESS -> Icons.Outlined.BatterySaver
    "microphone" -> Icons.Outlined.Mic
    "camera" -> Icons.Outlined.PhotoCamera
    "screen_capture" -> Icons.AutoMirrored.Outlined.ScreenShare
    "sms", "sms-send" -> Icons.Outlined.Sms
    "sms-subscription" -> Icons.Outlined.SimCard
    "call_log" -> Icons.Outlined.Phone
    "assistant_role" -> Icons.Outlined.Assistant
    else -> Icons.Outlined.Notifications
}
