package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

internal const val PRESET_READ_ONLY = "read-only"
internal const val PRESET_WORKSPACE_WRITE = "workspace-write"
internal const val PRESET_DANGER_FULL_ACCESS = "danger-full-access"
internal const val PRESET_AUTO = "auto"
internal const val PRESET_CUSTOM = "custom"

/** 判断权限预设值是否属于高风险完全访问模式。 */
internal fun isHighRiskPermissionPreset(preset: String?): Boolean =
    preset?.trim()?.lowercase() == PRESET_DANGER_FULL_ACCESS

/** 解析权限快捷胶囊展示名称。 */
@Composable
internal fun permissionPresetPillLabel(permission: SessionPermissionState): String {
    val value = permission.currentPreset?.trim()
    if (value.isNullOrEmpty()) {
        return stringResource(UiR.string.conv_quick_control_permission_default_label)
    }
    // 匹配后端目录时忽略首尾空白，避免原生模式名称丢失。
    val matchedOption = permission.options.firstOrNull { it.value.trim() == value }
    return permissionPresetDisplayName(
        value = value,
        fallbackName = matchedOption?.name,
        nativeModeId = matchedOption?.nativeModeId,
    )
}

/** 携带 nativeModeId 的原生模式优先展示宿主名称，仅标准权限预设映射为本地化预设文案。 */
@Composable
internal fun permissionPresetDisplayName(
    value: String,
    fallbackName: String? = null,
    nativeModeId: String? = null,
): String {
    val modeId = nativeModeId?.trim()?.takeIf { it.isNotEmpty() }
    if (modeId != null) {
        return fallbackName?.takeIf { it.isNotBlank() } ?: modeId
    }
    return when (value.trim().lowercase()) {
        PRESET_READ_ONLY -> stringResource(UiR.string.conv_quick_control_permission_preset_readonly)
        PRESET_WORKSPACE_WRITE -> stringResource(UiR.string.conv_quick_control_permission_preset_workspace)
        PRESET_DANGER_FULL_ACCESS -> stringResource(UiR.string.conv_quick_control_permission_preset_full)
        PRESET_AUTO -> stringResource(UiR.string.conv_quick_control_permission_preset_auto)
        PRESET_CUSTOM -> stringResource(UiR.string.conv_quick_control_permission_preset_custom)
        else -> fallbackName?.takeIf { it.isNotBlank() } ?: value.trim()
    }
}

/** 获取权限选项的说明文案：优先使用后端说明，原生模式缺省时不套用标准预设描述。 */
@Composable
internal fun permissionPresetDescription(option: PermissionPresetOption): String? {
    option.description?.takeIf { it.isNotBlank() }?.let { return it }
    if (!option.nativeModeId.isNullOrBlank()) return null
    return when (option.value.trim().lowercase()) {
        PRESET_READ_ONLY -> stringResource(UiR.string.conv_quick_control_permission_preset_readonly_desc)
        PRESET_WORKSPACE_WRITE -> stringResource(UiR.string.conv_quick_control_permission_preset_workspace_desc)
        PRESET_DANGER_FULL_ACCESS -> stringResource(UiR.string.conv_quick_control_permission_preset_full_desc)
        PRESET_AUTO -> stringResource(UiR.string.conv_quick_control_permission_preset_auto_desc)
        PRESET_CUSTOM -> stringResource(UiR.string.conv_quick_control_permission_preset_custom_desc)
        else -> null
    }
}

internal data class QuickSheetCardPalette(
    val container: Color,
    val content: Color,
    val icon: Color,
    val border: Color,
)

@Composable
internal fun QuickControlSheetHeader(
    title: String,
    subtitle: String?,
    onDismiss: () -> Unit,
    badgeText: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!badgeText.isNullOrBlank()) {
                    StatusMicroBadge(
                        label = badgeText,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(UiR.string.conv_quick_control_close),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun SheetSectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = Dimensions.SpaceTiny),
    )
}

@Composable
internal fun StatusMicroBadge(
    label: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(AppRadius.ExtraSmall),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
internal fun InlineNoticeStrip(
    text: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    isWarning: Boolean = false,
    onDismiss: (() -> Unit)? = null,
    dismissContentDescription: String? = null,
    dismissTestTag: String? = null,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = onDismiss == null) {},
        shape = RoundedCornerShape(AppRadius.Compact),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = Dimensions.SpaceCompact,
                    end = if (onDismiss == null) Dimensions.SpaceCompact else Dimensions.SpaceTiny,
                    top = Dimensions.SpaceSmall,
                    bottom = Dimensions.SpaceSmall,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = if (isWarning) Icons.Outlined.WarningAmber else Icons.Outlined.Info,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
                modifier = Modifier.weight(1f),
            )
            if (onDismiss != null) {
                InlineNoticeDismissButton(
                    onDismiss = onDismiss,
                    contentDescription = dismissContentDescription ?: stringResource(UiR.string.conv_quick_control_close),
                    tint = contentColor,
                    testTag = dismissTestTag,
                )
            }
        }
    }
}

@Composable
private fun InlineNoticeDismissButton(
    onDismiss: () -> Unit,
    contentDescription: String,
    tint: Color,
    testTag: String?,
) {
    IconButton(
        onClick = onDismiss,
        modifier = Modifier
            .size(32.dp)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
    ) {
        Icon(
            imageVector = Icons.Default.Close,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(16.dp),
        )
    }
}

internal val SheetBodyMaxHeight = 460.dp
