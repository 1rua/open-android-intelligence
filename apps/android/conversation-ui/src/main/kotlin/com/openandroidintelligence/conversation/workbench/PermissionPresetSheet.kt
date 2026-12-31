package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.GppMaybe
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.resources.R as UiR

/** 权限模式管理底部弹层。 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun PermissionPresetBottomSheet(
    permission: SessionPermissionState,
    callbacks: SessionQuickControlCallbacks,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = AppRadius.Card, topEnd = AppRadius.Card),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        // 权限弹窗拥有独立窗口，需要在根节点上为系统测试重新启用资源标识。
        modifier = modifier.testTag(SessionQuickControlTags.PERMISSION_SHEET).semantics { testTagsAsResourceId = true },
    ) {
        PermissionPresetSheetContent(
            permission = permission,
            callbacks = callbacks,
            onDismiss = onDismiss,
        )
    }
}

/** 权限预设列表与切换反馈内容区。 */
@Composable
fun PermissionPresetSheetContent(
    permission: SessionPermissionState,
    callbacks: SessionQuickControlCallbacks,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = Dimensions.SpaceMedium),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        QuickControlSheetHeader(
            title = stringResource(UiR.string.conv_quick_control_permission_sheet_title),
            subtitle = null,
            onDismiss = onDismiss,
        )
        PermissionPresetListBody(
            permission = permission,
            options = permission.options.ifEmpty {
                // 宿主只报告当前状态时，该值作为只读详情展示。
                listOfNotNull(permission.currentPreset?.let { PermissionPresetOption(it, it, displayOnly = true) })
            },
            onSelectPreset = callbacks.onSelectPermissionPreset,
        )
    }
}

@Composable
private fun PermissionPresetListBody(
    permission: SessionPermissionState,
    options: List<PermissionPresetOption>,
    onSelectPreset: (String) -> Unit,
) {
    val normalizedCurrent = permission.currentPreset?.trim()?.takeIf { it.isNotEmpty() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = SheetBodyMaxHeight)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Dimensions.SpaceMedium),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        if (permission.busy) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(SessionQuickControlTags.PERMISSION_BUSY),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    text = stringResource(UiR.string.conv_quick_control_permission_switching),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        permission.error?.takeIf { it.isNotBlank() }?.let { permissionError ->
            InlineNoticeStrip(
                text = permissionError,
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                isWarning = true,
                modifier = Modifier.testTag(SessionQuickControlTags.PERMISSION_ERROR),
            )
        }
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            options.forEach { option ->
                // 比较目录与回执的标识，点击时仍回传宿主原值。
                val isSelected = normalizedCurrent != null && option.value.trim() == normalizedCurrent
                PermissionPresetOptionCard(
                    option = option,
                    selected = isSelected,
                    busy = permission.busy,
                    onClick = { if (!permission.busy && !isSelected && !option.displayOnly) onSelectPreset(option.value) },
                )
            }
        }
    }
}

@Composable
private fun PermissionPresetOptionCard(
    option: PermissionPresetOption,
    selected: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
) {
    val isNativeMode = !option.nativeModeId.isNullOrBlank()
    val isHighRisk = !isNativeMode && isHighRiskPermissionPreset(option.value)
    val palette = permissionOptionPalette(selected = selected, isHighRisk = isHighRisk)
    val leadingIcon = when {
        isHighRisk -> Icons.Outlined.GppMaybe
        !isNativeMode && option.value.trim().lowercase() == PRESET_READ_ONLY -> Icons.Outlined.VerifiedUser
        else -> Icons.Outlined.Shield
    }

    Surface(
        selected = selected,
        onClick = onClick,
        enabled = !busy && !option.displayOnly,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { role = Role.RadioButton }
            .testTag(SessionQuickControlTags.permissionOption(option.value)),
        shape = MaterialTheme.shapes.medium,
        color = palette.container,
        contentColor = palette.content,
        border = BorderStroke(Dimensions.StrokeHairline, palette.border),
    ) {
        PermissionPresetOptionRow(
            option = option,
            selected = selected,
            leadingIcon = leadingIcon,
            palette = palette,
        )
    }
}

@Composable
private fun permissionOptionPalette(
    selected: Boolean,
    isHighRisk: Boolean,
): QuickSheetCardPalette {
    val stateColors = LocalAppStateColors.current
    return when {
        selected && isHighRisk -> QuickSheetCardPalette(
            container = stateColors.warningContainer,
            content = stateColors.onWarningContainer,
            icon = stateColors.warning,
            border = stateColors.warning,
        )
        selected -> QuickSheetCardPalette(
            container = MaterialTheme.colorScheme.primaryContainer,
            content = MaterialTheme.colorScheme.onPrimaryContainer,
            icon = MaterialTheme.colorScheme.primary,
            border = MaterialTheme.colorScheme.primary,
        )
        else -> QuickSheetCardPalette(
            container = MaterialTheme.colorScheme.surfaceContainerHigh,
            content = MaterialTheme.colorScheme.onSurface,
            icon = if (isHighRisk) stateColors.warning else MaterialTheme.colorScheme.onSurfaceVariant,
            border = MaterialTheme.colorScheme.outlineVariant,
        )
    }
}

@Composable
private fun PermissionPresetOptionRow(
    option: PermissionPresetOption,
    selected: Boolean,
    leadingIcon: androidx.compose.ui.graphics.vector.ImageVector,
    palette: QuickSheetCardPalette,
) {
    val title = permissionPresetDisplayName(option)
    val description = option.description
    val selectedCd = stringResource(UiR.string.conv_quick_control_permission_selected_cd)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(Dimensions.SpaceMedium),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        Icon(imageVector = leadingIcon, contentDescription = null, tint = palette.icon, modifier = Modifier.size(20.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = palette.content,
            )
            if (!description.isNullOrBlank()) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selected) palette.content.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Icon(
            imageVector = if (selected) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
            contentDescription = if (selected) selectedCd else null,
            tint = if (selected) palette.icon else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}
