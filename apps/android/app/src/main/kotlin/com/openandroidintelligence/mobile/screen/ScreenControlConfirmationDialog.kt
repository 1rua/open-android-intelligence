package com.openandroidintelligence.mobile.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay

/** 展示可信请求上下文并提交用户选择；许可签发、范围校验和超时由执行层处理。 */
@Composable
fun ScreenControlConfirmationDialog(
    requestId: String,
    pluginId: String,
    capability: String,
    parameters: String,
    agentName: String,
    purpose: String,
    operation: String,
    expiresAtMillis: Long,
    onApprove: (durationMinutes: Int) -> Unit,
    onDeny: () -> Unit,
) {
    val now by produceState(System.currentTimeMillis(), requestId, expiresAtMillis) {
        value = System.currentTimeMillis()
        while (value < expiresAtMillis) {
            delay(minOf(1_000L, expiresAtMillis - value))
            value = System.currentTimeMillis()
        }
    }
    AlertDialog(
        onDismissRequest = onDeny,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(UiR.string.perm_confirm_dialog_title)) },
        text = {
            key(requestId) {
                RequestBody(choices = { ApprovalChoices(expiresAtMillis, now >= expiresAtMillis, onApprove) }) {
                    RequestIdentity(agentName, purpose)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    RequestDetails(capability, operation, parameters)
                    RequestExpiry(expiresAtMillis - now)
                    TechnicalDetails(pluginId, capability, parameters)
                }
            }
        },
        // 拒绝始终位于对话框固定操作区，短窗口无需先翻过所有授权时长。
        confirmButton = {
            TextButton(
                onClick = onDeny,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().heightIn(min = Dimensions.MinimumTouchTarget)
                    .testTag("screen-confirmation-deny"),
            ) {
                Text(stringResource(UiR.string.perm_action_deny), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

private val approvalDurations = listOf(0, 5, 30, 60)

/** 能容纳时保留固定时长区。短窗口和大字号下与声明一起滚动，避免挤掉请求信息。 */
@Composable
private fun RequestBody(choices: @Composable () -> Unit, declarations: @Composable () -> Unit) {
    val type = MaterialTheme.typography
    val bodyLine = with(LocalDensity.current) { type.bodyMedium.lineHeight.toDp() }
    val label = with(LocalDensity.current) { type.labelLarge.lineHeight.toDp() }
    val choiceHeight = maxOf(Dimensions.MinimumTouchTarget, label + Dimensions.SpaceMedium)
    val choicesHeight = (choiceHeight + Dimensions.SpaceTiny) * approvalDurations.size
    val spacing = Arrangement.spacedBy(Dimensions.SpaceSmall)
    BoxWithConstraints {
        val scroll = Modifier.verticalScroll(rememberScrollState())
        if (maxHeight >= choicesHeight + bodyLine + Dimensions.SpaceMedium) {
            Column(verticalArrangement = spacing) {
                Column(Modifier.weight(1f, fill = false).then(scroll), verticalArrangement = spacing) {
                    declarations()
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                choices()
            }
        } else {
            Column(scroll, verticalArrangement = spacing) {
                declarations()
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                choices()
            }
        }
    }
}

@Composable
private fun RequestIdentity(agentName: String, purpose: String) {
    Text(
        stringResource(
            UiR.string.perm_confirm_agent_format,
            agentName.ifBlank { stringResource(UiR.string.perm_auth_not_provided) },
        ),
        modifier = Modifier.testTag("device-confirmation-agent"),
    )
    Text(
        stringResource(
            UiR.string.perm_confirm_purpose_format,
            purpose.ifBlank { stringResource(UiR.string.perm_auth_unspecified) },
        ),
        modifier = Modifier.testTag("device-confirmation-purpose"),
    )
    Text(
        stringResource(UiR.string.perm_confirm_audit_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun RequestDetails(capability: String, operation: String, parameters: String) {
    val action = remember(capability, operation, parameters) { deviceRequestAction(capability, operation, parameters) }
    val parameterLines = remember(parameters) { deviceRequestParameterLines(parameters) }
    Text(action, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("screen-confirmation-action"))
    Text(
        stringResource(
            UiR.string.perm_confirm_operation_format,
            operation.ifBlank { stringResource(UiR.string.perm_auth_not_provided) },
        ),
    )
    Text(stringResource(UiR.string.perm_confirm_params_title), style = MaterialTheme.typography.titleSmall)
    parameterLines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
    Text(
        deviceRequestSensitiveNotice(capability),
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.testTag("device-confirmation-sensitive"),
    )
    Text(
        stringResource(UiR.string.perm_confirm_notice),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun RequestExpiry(remaining: Long) {
    Text(
        if (remaining <= 0L) {
            stringResource(UiR.string.perm_confirm_expired)
        } else {
            stringResource(UiR.string.perm_confirm_remaining_seconds_format, (remaining + 999L) / 1_000L)
        },
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag("device-confirmation-expiry"),
    )
}

@Composable
private fun TechnicalDetails(pluginId: String, capability: String, parameters: String) {
    var showTechnical by remember { mutableStateOf(false) }
    TextButton(
        onClick = { showTechnical = !showTechnical },
        shapes = ButtonDefaults.shapes(),
        modifier = Modifier.heightIn(min = Dimensions.MinimumTouchTarget).testTag("screen-confirmation-details-toggle"),
    ) {
        Text(
            if (showTechnical) {
                stringResource(UiR.string.perm_confirm_hide_details)
            } else {
                stringResource(UiR.string.perm_confirm_show_details)
            },
        )
    }
    if (showTechnical) {
        Text(
            stringResource(UiR.string.perm_confirm_details_format, pluginId, capability, parameters),
            style = AppTextStyles.MonoSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().testTag("screen-confirmation-details"),
        )
    }
}

@Composable
private fun ApprovalChoices(expiresAtMillis: Long, expired: Boolean, onApprove: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
        approvalDurations.forEach { duration ->
            TextButton(
                onClick = { if (System.currentTimeMillis() < expiresAtMillis) onApprove(duration) },
                enabled = !expired,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().heightIn(min = Dimensions.MinimumTouchTarget)
                    .testTag("device-confirmation-allow:$duration"),
            ) {
                Text(
                    when (duration) {
                        0 -> stringResource(UiR.string.perm_action_allow_once)
                        60 -> stringResource(UiR.string.perm_action_allow_one_hour)
                        else -> stringResource(UiR.string.perm_action_allow_duration_format, duration)
                    },
                )
            }
        }
    }
}
