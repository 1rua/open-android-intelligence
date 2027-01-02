package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.ports.AgentCommandResult
import com.openandroidintelligence.conversation.ports.AgentCommandResultKind
import com.openandroidintelligence.conversation.state.CommandFeedback
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.ui.resources.R as UiR

/** 回执可能包含多页技能或文件差异，允许滚动与复制。 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun WorkbenchCommandResult(controller: WorkbenchController) {
    val feedback = key(controller) { controller.commandFeedback.collectAsState().value } ?: return
    val dismiss = { controller.dismissCommandFeedback(feedback) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(feedback.command) },
        text = {
            SelectionContainer(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                val text = when (feedback) {
                    is CommandFeedback.Completed -> commandResultText(feedback.result)
                    is CommandFeedback.Failed -> commandFailureText(feedback.code)
                }
                // 弹窗使用独立窗口，需在此处启用系统测试可读的资源标识。
                Text(text, Modifier.testTag("chat-command-result").semantics { testTagsAsResourceId = true })
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(UiR.string.common_action_close)) } },
    )
}

@Composable
private fun commandResultText(result: AgentCommandResult): String {
    val detail = result.detail
    val text = when (result.kind) {
        AgentCommandResultKind.STATUS -> commandStatus(result)
        AgentCommandResultKind.PERMISSION ->
            stringResource(UiR.string.conv_command_permission, detail.ifBlank { stringResource(UiR.string.conv_command_missing) })
        AgentCommandResultKind.FORK -> stringResource(UiR.string.conv_command_fork, detail)
        AgentCommandResultKind.GOAL ->
            stringResource(UiR.string.conv_command_goal, result.status, detail)
        AgentCommandResultKind.DIFF -> detail
        AgentCommandResultKind.SKILLS -> detail.ifBlank { stringResource(UiR.string.conv_menu_empty) }
        else -> stringResource(commandNotice(result.kind))
    }
    return if (result.truncated) stringResource(UiR.string.conv_command_truncated, text) else text
}

@Composable
private fun commandStatus(result: AgentCommandResult): String {
    val missing = stringResource(UiR.string.conv_command_missing)
    return stringResource(UiR.string.conv_command_status,
        result.status.ifBlank { missing }, result.model.ifBlank { missing }, result.permission.ifBlank { missing })
}

// 启动压缩或审查只说明已经开始，完成状态由后续会话事件提供。
private fun commandNotice(kind: AgentCommandResultKind) = when (kind) {
    AgentCommandResultKind.GOAL_CLEARED -> UiR.string.conv_command_goal_cleared
    AgentCommandResultKind.NO_GOAL -> UiR.string.conv_command_no_goal
    AgentCommandResultKind.NO_DIFF -> UiR.string.conv_command_no_diff
    AgentCommandResultKind.NOT_GIT -> UiR.string.conv_command_not_git
    AgentCommandResultKind.BINARY_DIFF -> UiR.string.conv_command_binary_diff
    AgentCommandResultKind.REVIEW_STARTED -> UiR.string.conv_command_review_started
    AgentCommandResultKind.COMPACT_STARTED -> UiR.string.conv_command_compact_started
    else -> UiR.string.conv_command_missing
}

@Composable
private fun commandFailureText(code: String): String = when (code) {
    "AGENT_OFFLINE" -> stringResource(UiR.string.conv_state_agent_offline)
    "COMMAND_OUTCOME_UNKNOWN" -> stringResource(UiR.string.conv_command_outcome_unknown)
    "COMMAND_ATTACHMENTS_UNSUPPORTED" -> stringResource(UiR.string.conv_command_attachments)
    "COMMAND_INVALID_ARGUMENT" -> stringResource(UiR.string.conv_command_invalid_argument)
    "COMMAND_UNSUPPORTED" -> stringResource(UiR.string.conv_command_unsupported)
    "CODEX_THREAD_BUSY" -> stringResource(UiR.string.conv_command_busy)
    "REMOTE_PERMISSION_NOT_CONFIRMED" -> stringResource(UiR.string.conv_command_permission_unconfirmed)
    else -> stringResource(UiR.string.conv_command_failed, code)
}
