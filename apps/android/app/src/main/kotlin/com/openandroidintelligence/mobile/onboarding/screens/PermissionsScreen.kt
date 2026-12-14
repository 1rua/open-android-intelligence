package com.openandroidintelligence.mobile.onboarding.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Assistant
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.SegmentedListItem
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import com.openandroidintelligence.design.components.PrimaryAction
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.onboarding.components.OnboardingStepHeader
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.mobile.onboarding.PermissionEntry
import com.openandroidintelligence.mobile.onboarding.PermissionGroup
import com.openandroidintelligence.mobile.onboarding.PermissionStatus
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 系统权限引导页。
 *
 * 设计约束（来自需求）：
 * 1. **按组呈现**：基础功能 / 可选增强 / 设备能力，每组的承诺强度不同；
 * 2. **动态可见**：调用方传入的 [entries] 已经是「当前设备真正需要」的子集，
 *    本页不做二次过滤——不存在的权限不会出现在列表里；
 * 3. **不诱导、不重复弹窗**：只在用户点按钮时回调 [onRequestPermission]，
 *    进入页面不自动申请；已被永久拒绝的权限改为引导去系统设置；
 * 4. **透明**：底部常驻一块说明，讲清「系统权限 ≠ Agent 授权」。
 *
 * 状态语义：
 * - 运行时权限显示「已授权 / 未授权 / 需去设置」；
 * - 特殊系统访问权限（通知使用权）显示「未开启 / 已在系统设置开启」，
 *   从不说「已授权」——系统并没有给应用一个可查询的授权位。
 */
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
    val grouped = PermissionGroup.entries
        .map { group -> group to entries.filter { it.group == group } }
        .filter { it.second.isNotEmpty() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("onboarding-permissions"),
    ) {
        OnboardingStepHeader(
            categoryTitle = "SYSTEM ACCESS",
            stepIndex = 3,
            totalSteps = 5,
            onBack = onBack,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .widthIn(max = Dimensions.FormWidth)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = Dimensions.ScreenHorizontal),
        ) {
            // ===== 标题 =====
            Text(
                text = "PERMISSIONS",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(Dimensions.SpaceSmall))
            Text(
                text = stringResource(UiR.string.perm_screen_title),
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(Dimensions.SpaceCompact))
            Text(
                text = stringResource(UiR.string.perm_intro_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // ===== 分组 =====
            // 理论上至少有三项基础权限恒定存在；若上游传入空集（异常状态），
            // 这里给一句明确说明而不是留一片空白，符合项目「空状态必须如实呈现」的约定。
            if (grouped.isEmpty()) {
                Spacer(modifier = Modifier.height(Dimensions.SpaceLarge))
                Text(
                    text = stringResource(UiR.string.perm_screen_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            grouped.forEach { (group, groupEntries) ->
                Spacer(modifier = Modifier.height(Dimensions.SpaceLarge))
                PermissionGroupHeader(group)
                Spacer(modifier = Modifier.height(Dimensions.SpaceSmall))
                groupEntries.forEachIndexed { index, entry ->
                    PermissionCard(
                        entry = entry,
                        shapes = ListItemDefaults.segmentedShapes(index, groupEntries.size),
                        status = statuses[entry.id] ?: PermissionStatus.UNKNOWN,
                        onRequest = { onRequestPermission(entry.id) },
                        onOpenSettings = { onOpenSystemSettings(entry.id) },
                    )
                    if (index < groupEntries.lastIndex) Spacer(Modifier.height(ListItemDefaults.SegmentedGap))
                }
            }

            // ===== 常驻说明：权限 ≠ 授权 =====
            Spacer(modifier = Modifier.height(Dimensions.SpaceMedium))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .padding(Dimensions.SpaceCompact),
            ) {
                Box(
                    modifier = Modifier
                        .width(2.dp)
                        .heightIn(min = 44.dp)
                        .background(MaterialTheme.colorScheme.tertiary),
                )
                Spacer(modifier = Modifier.width(Dimensions.SpaceCompact))
                Column {
                    Text(
                        text = stringResource(UiR.string.perm_notice_title),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                    Spacer(modifier = Modifier.height(Dimensions.SpaceTiny))
                    Text(
                        text = stringResource(UiR.string.perm_notice_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.height(Dimensions.SpaceLarge))
        }

        // ===== 底部操作 =====
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(
                    horizontal = Dimensions.ScreenHorizontal,
                    vertical = Dimensions.SpaceMedium,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            PrimaryAction(
                onClick = onNext,
                modifier = Modifier
                    .widthIn(max = Dimensions.FormWidth)
                    .fillMaxWidth()
                    .heightIn(min = Dimensions.MinimumTouchTarget + Dimensions.SpaceSmall)
                    .testTag("onboarding-permissions-next"),
            ) {
                Text(text = stringResource(UiR.string.perm_action_next), style = MaterialTheme.typography.labelLarge)
                Spacer(modifier = Modifier.width(Dimensions.SpaceSmall))
                Text(text = "→", style = MaterialTheme.typography.labelLarge)
            }
            TextButton(
                onClick = onSkipOptional,
                modifier = Modifier.testTag("onboarding-permissions-skip"),
            ) {
                Text(
                    text = stringResource(UiR.string.perm_action_skip_optional),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 分组标题：左侧中文组名，右侧英文性质提示，底部一条更强的分隔线。 */
@Composable
private fun PermissionGroupHeader(group: PermissionGroup) {
    val (title, hint) = when (group) {
        PermissionGroup.REQUIRED -> stringResource(UiR.string.perm_group_required) to "REQUIRED"
        PermissionGroup.OPTIONAL -> stringResource(UiR.string.perm_group_optional) to stringResource(UiR.string.perm_group_hint_optional)
        PermissionGroup.DEVICE_CAPABILITY -> stringResource(UiR.string.perm_group_device_capability) to stringResource(UiR.string.perm_group_hint_plugin)
    }
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = hint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.height(Dimensions.SpaceSmall))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(Dimensions.StrokeHairline)
                .background(MaterialTheme.colorScheme.outline),
        )
    }
}

/** 每张卡片保留独立状态与授权动作，权限只由显式点击申请。 */
@Composable
private fun PermissionCard(
    entry: PermissionEntry,
    shapes: ListItemShapes,
    status: PermissionStatus,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val granted = status == PermissionStatus.GRANTED
    val detail = permissionDetail(entry, status, onRequest, onOpenSettings)
    val colors = LocalAppStateColors.current
    val accent = when (status) {
        PermissionStatus.GRANTED -> colors.success
        PermissionStatus.BLOCKED -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    SegmentedListItem(
        modifier = Modifier.fillMaxWidth().testTag("permission-card-${entry.id}"),
        shapes = shapes,
        leadingContent = {
            Icon(entry.icon(), contentDescription = null, tint = accent)
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                Text(stringResource(entry.purposeRes), style = MaterialTheme.typography.bodySmall)
                PermissionActionRow(detail, granted, accent)
            }
        },
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        ) {
            Text(stringResource(entry.displayNameRes))
            GroupBadge(entry)
        }
    }
}

private data class PermissionDetail(
    val status: String,
    val actionText: String,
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
    val settings = stringResource(UiR.string.perm_action_settings)
    return when {
        status == PermissionStatus.UNSUPPORTED -> PermissionDetail(
            stringResource(if (role) UiR.string.perm_status_role_unsupported else UiR.string.perm_status_device_unsupported),
            stringResource(UiR.string.perm_action_unsupported),
        )
        status == PermissionStatus.GRANTED -> grantedDetail(role)
        role -> PermissionDetail(
            stringResource(if (status == PermissionStatus.UNKNOWN) UiR.string.common_status_unknown else UiR.string.perm_status_role_not_set),
            settings, onRequest,
        )
        entry.id == "screen_capture" -> PermissionDetail(
            stringResource(UiR.string.perm_status_screen_accessibility_off), settings, onOpenSettings,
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
private fun grantedDetail(role: Boolean) = PermissionDetail(
    stringResource(if (role) UiR.string.perm_status_role_granted else UiR.string.perm_status_granted),
    stringResource(if (role) UiR.string.perm_action_role_set else UiR.string.perm_action_enabled),
)

@Composable
private fun PermissionActionRow(
    detail: PermissionDetail,
    granted: Boolean,
    accent: androidx.compose.ui.graphics.Color,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Text(
            text = detail.status,
            style = MaterialTheme.typography.labelSmall,
            color = accent,
            modifier = Modifier.weight(1f),
        )
        if (detail.action != null) {
            OutlinedButton(
                onClick = detail.action,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.heightIn(min = Dimensions.MinimumTouchTarget),
            ) {
                Text(detail.actionText)
            }
        } else {
            Text(
                text = detail.actionText,
                style = MaterialTheme.typography.labelMedium,
                color = if (granted) accent else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 组徽标：色彩克制（只有「必需」用强调色），文字始终存在。 */
@Composable
private fun GroupBadge(entry: PermissionEntry) {
    val (label, color) = when {
        entry.group == PermissionGroup.REQUIRED ->
            stringResource(UiR.string.perm_badge_required) to MaterialTheme.colorScheme.tertiary
        entry.isSpecialSystemAccess ->
            stringResource(UiR.string.perm_badge_system_settings) to MaterialTheme.colorScheme.onSurfaceVariant
        entry.group == PermissionGroup.OPTIONAL ->
            stringResource(UiR.string.perm_badge_optional) to MaterialTheme.colorScheme.onSurfaceVariant
        else ->
            stringResource(UiR.string.perm_badge_on_demand) to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = Modifier
            .clip(MaterialTheme.shapes.extraSmall)
            .border(Dimensions.StrokeHairline, color, MaterialTheme.shapes.extraSmall)
            .padding(horizontal = 6.dp, vertical = 1.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
        )
    }
}

/**
 * 权限 id → 图标。
 *
 * 只做映射，不负责语义：图标是辅助识别，读屏使用卡片内真实文字。
 */
private fun PermissionEntry.icon(): ImageVector = when (id) {
    "notifications", "notification_access" -> Icons.Default.Notifications
    "microphone" -> Icons.Default.Mic
    "screen_capture" -> Icons.Default.ScreenShare
    "sms" -> Icons.Default.Sms
    "call_log" -> Icons.Default.Phone
    "assistant_role" -> Icons.Default.Assistant
    else -> Icons.Default.Notifications
}
