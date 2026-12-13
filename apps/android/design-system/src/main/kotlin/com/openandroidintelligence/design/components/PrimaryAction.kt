package com.openandroidintelligence.design.components

import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.openandroidintelligence.conversation.theme.Dimensions

/** 页面主操作，形状和交互反馈都由 Material 按钮负责。 */
@Composable
fun PrimaryAction(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = Dimensions.MinimumTouchTarget),
        enabled = enabled,
        shapes = ButtonDefaults.shapes(),
        content = content,
    )
}
