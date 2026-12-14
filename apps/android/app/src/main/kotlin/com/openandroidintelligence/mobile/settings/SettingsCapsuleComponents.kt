package com.openandroidintelligence.mobile.settings

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.theme.Dimensions

internal const val LARGE_FONT_FIELD_SCALE_THRESHOLD = 1.25f

/**
 * 统一描边输入框：供能力详情页关键词/号码筛选与应用选择器搜索栏共享。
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
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val allowHintWrap = LocalDensity.current.fontScale > LARGE_FONT_FIELD_SCALE_THRESHOLD
    OutlinedTextField(
        value = value,
        onValueChange = { next -> onValueChange(if (allowHintWrap) next.replace("\n", "") else next) },
        enabled = enabled,
        singleLine = !allowHintWrap,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { keyboardController?.hide(); focusManager.clearFocus() }),
        placeholder = {
            Text(
                text = placeholder,
                maxLines = if (allowHintWrap) Int.MAX_VALUE else 1,
                overflow = if (allowHintWrap) TextOverflow.Clip else TextOverflow.Ellipsis,
            )
        },
        leadingIcon = leadingIcon,
        textStyle = MaterialTheme.typography.bodyLarge,
        // 输入内容覆盖占位提示后，读屏仍能识别字段用途。
        modifier = modifier.semantics { contentDescription = placeholder },
    )
}

/** 直接授权入口保留较高强调级别，普通编辑动作使用填充色调按钮。 */
@Composable
internal fun SettingsTonalPillButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    emphasized: Boolean = false,
    maxLines: Int = 1,
) {
    val content: @Composable () -> Unit = {
        Text(
            text = label,
            maxLines = maxLines,
            overflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
        )
    }
    if (emphasized) {
        Button(
            onClick = onClick, enabled = enabled, modifier = modifier,
            shapes = ButtonDefaults.shapes(),
        ) { content() }
    } else {
        FilledTonalButton(
            onClick = onClick, enabled = enabled, modifier = modifier,
            shapes = ButtonDefaults.shapes(),
        ) { content() }
    }
}

/** 选中、按下及禁用反馈都由筛选芯片提供。 */
@Composable
internal fun SettingsFilterPill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        shapes = FilterChipDefaults.shapes(),
        label = { Text(label) },
        modifier = modifier,
    )
}

/** 权限就绪和只读状态使用官方徽章，保持文本标签与读屏节点一致。 */
@Composable
internal fun SettingsStatusPill(text: String, modifier: Modifier = Modifier) {
    Badge(
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(text, modifier = modifier)
    }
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
