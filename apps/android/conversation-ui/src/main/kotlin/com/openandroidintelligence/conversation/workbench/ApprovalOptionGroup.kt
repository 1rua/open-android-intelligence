package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalOption
import com.openandroidintelligence.conversation.model.ApprovalOptionStyle
import com.openandroidintelligence.conversation.theme.Dimensions

/** 四个选项放不下一行，固定每行最多两个。 */
private const val MAX_BUTTONS_PER_ROW = 2

/** 按网关给出的顺序排列选项，提交中的按钮在原位显示进度。 */
@Composable
internal fun ApprovalOptionGroup(
    options: List<ApprovalOption>,
    submitting: ApprovalChoice?,
    enabled: Boolean,
    onDecide: (ApprovalChoice) -> Unit,
) {
    if (options.isEmpty()) return
    val rows = options.chunked(MAX_BUTTONS_PER_ROW)
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
        rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                row.forEach { option ->
                    ApprovalButton(
                        option = option,
                        submitting = submitting == option.choice,
                        enabled = enabled,
                        onClick = { onDecide(option.choice) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ApprovalButton(
    option: ApprovalOption,
    submitting: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = option.label?.takeIf { it.isNotBlank() } ?: choiceLabel(option.choice)
    val content: @Composable () -> Unit = {
        if (submitting) {
            CircularProgressIndicator(
                modifier = Modifier.size(Dimensions.SmallIcon),
                strokeWidth = Dimensions.StrokeStitch,
            )
        } else {
            Text(text = label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    val buttonModifier = modifier
        .heightIn(min = Dimensions.MinimumTouchTarget)
        .testTag(ApprovalCardTags.button(option.choice))
    when (option.style) {
        ApprovalOptionStyle.PRIMARY -> Button(
            onClick = onClick,
            enabled = enabled,
            modifier = buttonModifier,
            content = { content() },
        )

        ApprovalOptionStyle.SECONDARY -> FilledTonalButton(
            onClick = onClick,
            enabled = enabled,
            modifier = buttonModifier,
            content = { content() },
        )

        ApprovalOptionStyle.DANGER -> Button(
            onClick = onClick,
            enabled = enabled,
            modifier = buttonModifier,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
            content = { content() },
        )

        ApprovalOptionStyle.NEUTRAL -> OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            modifier = buttonModifier,
            content = { content() },
        )
    }
}
