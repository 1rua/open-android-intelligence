package com.openandroidintelligence.conversation.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.openandroidintelligence.conversation.theme.Dimensions

/** 仅标题控制折叠，正文的文本选择、链接和复制操作保持独立。 */
@Composable
fun DisclosureCard(
    expanded: Boolean,
    onExpandedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    border: BorderStroke = CardDefaults.outlinedCardBorder(),
    toggleClickLabel: String? = null,
    toggleStateDescription: String? = null,
    header: @Composable ColumnScope.() -> Unit,
    expandedContent: @Composable ColumnScope.() -> Unit,
) {
    val colors = CardDefaults.outlinedCardColors(containerColor = containerColor, contentColor = contentColor)
    val interactive = onExpandedChange != null
    val headerColor = if (interactive && !enabled) colors.disabledContentColor else contentColor
    OutlinedCard(modifier = modifier, colors = colors, border = border) {
        val toggle = if (onExpandedChange != null) {
            Modifier.clickable(enabled, toggleClickLabel, Role.Button) {
                onExpandedChange(!expanded)
            }.semantics { toggleStateDescription?.let { stateDescription = it } }
        } else Modifier
        CompositionLocalProvider(LocalContentColor provides headerColor) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(min = Dimensions.MinimumTouchTarget).then(toggle),
                verticalArrangement = Arrangement.Center,
                content = header,
            )
        }
        ExpandableRegion(expanded, content = expandedContent)
    }
}
