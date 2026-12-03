package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.remote.BackgroundJobLogState
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.resources.R as UiR

/** 后台任务实时日志输出容器，展示截断/丢失提示、日志错误与可滚动正文。 */
@Composable
internal fun BackgroundJobLogOutputBox(
    jobId: String,
    logState: BackgroundJobLogState?,
    suppressedError: String? = null,
) {
    val stateColors = LocalAppStateColors.current
    val loading = logState == null || logState.loading
    val content = logState?.content.orEmpty()
    val error = logState?.error?.takeIf { it.isNotBlank() && it != suppressedError }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SessionQuickControlTags.jobLogPanel(jobId)),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (logState?.truncatedBefore == true) {
            InlineNoticeStrip(
                text = stringResource(UiR.string.conv_quick_control_job_log_truncated),
                containerColor = stateColors.warningContainer,
                contentColor = stateColors.onWarningContainer,
            )
        }
        if (logState?.lossy == true) {
            InlineNoticeStrip(
                text = stringResource(UiR.string.conv_quick_control_job_log_lossy),
                containerColor = stateColors.warningContainer,
                contentColor = stateColors.onWarningContainer,
            )
        }
        if (error != null) {
            InlineNoticeStrip(
                text = error,
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
        BackgroundJobLogViewport(loading = loading, content = content)
    }
}

@Composable
private fun BackgroundJobLogViewport(
    loading: Boolean,
    content: String,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AppRadius.Compact),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        when {
            loading && content.isBlank() -> Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(Dimensions.SpaceCompact),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    text = stringResource(UiR.string.conv_quick_control_job_log_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            content.isBlank() -> Text(
                text = stringResource(UiR.string.conv_quick_control_job_log_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(Dimensions.SpaceCompact),
            )
            else -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 200.dp)
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState())
                    .padding(Dimensions.SpaceCompact),
            ) {
                Text(
                    text = content,
                    style = AppTextStyles.Mono,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
