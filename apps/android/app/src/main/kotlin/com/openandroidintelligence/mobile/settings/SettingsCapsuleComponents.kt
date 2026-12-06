package com.openandroidintelligence.mobile.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions

private val FilterPillShape = RoundedCornerShape(AppRadius.Compact)
private val CompactPillPadding = PaddingValues(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall)
private val CompactPillMinHeight = 40.dp
private val LargeFontFieldShape = RoundedCornerShape(AppRadius.Card)
internal const val LARGE_FONT_FIELD_SCALE_THRESHOLD = 1.25f

/**
 * 统一全圆角胶囊输入框：供能力详情页关键词/号码筛选与应用选择器搜索栏共享。
 */
@Composable
internal fun SettingsPillTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val allowHintWrap = LocalDensity.current.fontScale > LARGE_FONT_FIELD_SCALE_THRESHOLD
    OutlinedTextField(
        value = value,
        onValueChange = { next -> onValueChange(if (allowHintWrap) next.replace("\n", "") else next) },
        enabled = enabled,
        singleLine = !allowHintWrap,
        shape = if (allowHintWrap) LargeFontFieldShape else CircleShape,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { keyboardController?.hide(); focusManager.clearFocus() }),
        placeholder = {
            Text(
                text = placeholder,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = if (allowHintWrap) Int.MAX_VALUE else 1,
                overflow = if (allowHintWrap) TextOverflow.Clip else TextOverflow.Ellipsis,
            )
        },
        leadingIcon = leadingIcon,
        textStyle = MaterialTheme.typography.bodyMedium,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = colors.primary,
            unfocusedBorderColor = colors.outline,
            disabledBorderColor = colors.outlineVariant,
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
            focusedPlaceholderColor = colors.onSurfaceVariant,
            unfocusedPlaceholderColor = colors.onSurfaceVariant,
            focusedLeadingIconColor = colors.onSurfaceVariant,
            unfocusedLeadingIconColor = colors.onSurfaceVariant,
        ),
        // 胶囊输入不绘制外浮边框 label，通过持久 contentDescription 确保输入有值时屏幕阅读器仍可识别用途。
        modifier = modifier.semantics { contentDescription = placeholder },
    )
}

/**
 * 统一圆角胶囊 Tonal 按钮：供「添加」、未就绪授权引导及应用选择器批量操作复用。
 */
@Composable
internal fun SettingsTonalPillButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    emphasized: Boolean = false,
    maxLines: Int = 1,
) {
    val colors = MaterialTheme.colorScheme
    val buttonColors = if (emphasized) {
        ButtonDefaults.filledTonalButtonColors(
            containerColor = colors.primaryContainer,
            contentColor = colors.onPrimaryContainer,
        )
    } else {
        ButtonDefaults.filledTonalButtonColors(
            containerColor = colors.surfaceContainerHigh,
            contentColor = colors.onSurface,
        )
    }
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        colors = buttonColors,
        contentPadding = CompactPillPadding,
        modifier = modifier.defaultMinSize(minHeight = CompactPillMinHeight),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            maxLines = maxLines,
            overflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
        )
    }
}

/**
 * 统一筛选胶囊：选中态使用柔和 `secondaryContainer` 填充，未选中态使用 `outline` 描边。
 */
@Composable
internal fun SettingsFilterPill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        shape = FilterPillShape,
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        border = FilterChipDefaults.filterChipBorder(
            enabled = enabled,
            selected = selected,
            borderColor = colors.outline,
            selectedBorderColor = Color.Transparent,
            disabledBorderColor = colors.outlineVariant,
        ),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = Color.Transparent,
            labelColor = colors.onSurface,
            selectedContainerColor = colors.secondaryContainer,
            selectedLabelColor = colors.onSecondaryContainer,
        ),
        modifier = modifier,
    )
}

/**
 * 统一低调圆角状态标签：用于已就绪权限等无需强调的只读状态。
 */
@Composable
internal fun SettingsStatusPill(
    text: String,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    borderColor: Color? = null,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = contentColor,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .background(color = containerColor, shape = CircleShape)
            .then(
                if (borderColor != null) {
                    Modifier.border(Dimensions.StrokeHairline, borderColor, CircleShape)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceTiny),
    )
}

/**
 * 统一卡片内轻分割线：遵循 MD3 `outlineVariant` 角色。
 */
@Composable
internal fun SettingsCardDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = Dimensions.StrokeHairline,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}
