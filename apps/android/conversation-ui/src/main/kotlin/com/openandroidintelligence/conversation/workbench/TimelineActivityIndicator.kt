package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.design.components.AppLoadingIndicator
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** 尚无可定位文字时展示官方加载进度，有正文后由真实文字布局提供光标。 */
@Composable
fun StreamingCursor(modifier: Modifier = Modifier) {
    AppLoadingIndicator(modifier.size(Dimensions.SmallIcon))
}

@Composable
fun ThinkingIndicator(
    modifier: Modifier = Modifier,
    text: String = stringResource(UiR.string.conv_timeline_thinking_indicator),
) {
    Box(modifier.fillMaxWidth()) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(
                topStart = AppRadius.Bubble,
                topEnd = AppRadius.Bubble,
                bottomStart = AppRadius.ExtraSmall,
                bottomEnd = AppRadius.Bubble,
            ),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceCompact),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TypingDots()
            }
        }
    }
}

/** 保留调用方主动减少动态的能力，同时遵守应用和系统动效设置。 */
@Composable
fun TypingDots(modifier: Modifier = Modifier, reduced: Boolean = false) {
    val policy = LocalMotionPolicy.current
    val effective = if (reduced && !policy.isReduced) policy.copy(reduceMotion = true) else policy
    CompositionLocalProvider(LocalMotionPolicy provides effective) {
        AppLoadingIndicator(modifier.size(Dimensions.SmallIcon))
    }
}
