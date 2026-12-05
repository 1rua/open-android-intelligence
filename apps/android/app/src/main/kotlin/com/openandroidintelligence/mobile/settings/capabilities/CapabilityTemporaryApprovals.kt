package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.openandroidintelligence.conversation.components.SettingsSectionCard
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.kernel.DeviceOperation
import com.openandroidintelligence.kernel.LocalCapabilityApproval
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay

/** 剩余秒数向上取整；已过期返回 0，绝不把过期批准显示成还有时间。 */
internal fun remainingSeconds(millis: Long): Long = millis.coerceAtLeast(0L) / 1000L +
    if (millis > 0 && millis % 1000L != 0L) 1 else 0

/**
 * 一项能力当前生效的临时授权，以及就地撤销。
 *
 * 主页面不再单列「临时授权」区域，但临时授权机制本身必须保留：撤销入口随能力走，
 * 用户在这一项能力里看到的是它真实生效的批准，而不是一张混着所有能力的清单。
 */
@Composable
internal fun CapabilityTemporaryApprovals(
    grants: PairingGrantStateHolder,
    capabilityKeys: Set<String>,
    modifier: Modifier = Modifier,
) {
    val controller = grants.authorization
    val localState by grants.state.collectAsState()
    val changes by controller.changes.collectAsState()
    val revision = localState?.revision
    var approvals by remember(controller) { mutableStateOf<List<LocalCapabilityApproval>>(emptyList()) }
    var clockTick by remember(controller) { mutableStateOf(0L) }
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(controller, revision, changes, lifecycle, capabilityKeys) {
        lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            fun mine(): List<LocalCapabilityApproval> =
                if (revision == null) emptyList() else controller.activeApprovals(revision).filter { it.scope.capability in capabilityKeys }
            approvals = mine()
            while (approvals.isNotEmpty()) {
                delay(1_000L)
                approvals = mine()
                clockTick++
            }
        }
    }
    if (approvals.isEmpty()) return

    var revokeAll by remember { mutableStateOf(false) }
    if (revokeAll) {
        RevokeTemporaryApprovalsDialog(
            onConfirm = { approvals.forEach { controller.revoke(it.id) }; revokeAll = false },
            onDismiss = { revokeAll = false },
        )
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
        SettingsSectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                Text(stringResource(UiR.string.capability_detail_approval_active), style = MaterialTheme.typography.titleSmall)
                approvals.forEach { approval ->
                    TemporaryApprovalItemRow(approval, clockTick, controller::remainingMillis) { controller.revoke(approval.id) }
                }
                TextButton(onClick = { revokeAll = true }, modifier = Modifier.testTag("revoke-capability-approvals")) {
                    Text(stringResource(UiR.string.capability_detail_approval_revoke_all))
                }
            }
        }
    }
}

@Composable
private fun RevokeTemporaryApprovalsDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AppRadius.Card),
        title = { Text(stringResource(UiR.string.capability_detail_approval_confirm_title)) },
        text = { Text(stringResource(UiR.string.capability_detail_approval_confirm_body)) },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("confirm-revoke-capability-approvals")) {
                Text(stringResource(UiR.string.capability_detail_approval_revoke))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(UiR.string.settings_plugin_dialog_cancel)) } },
    )
}

@Composable
private fun TemporaryApprovalItemRow(
    approval: LocalCapabilityApproval,
    clockTick: Long,
    remainingMillis: (LocalCapabilityApproval) -> Long,
    onRevoke: () -> Unit,
) {
    val operation = when (approval.scope.operation) {
        DeviceOperation.READ -> UiR.string.capability_detail_approval_action_read
        DeviceOperation.WRITE -> UiR.string.capability_detail_approval_action_write
        DeviceOperation.CONTROL -> UiR.string.capability_detail_approval_action_control
    }
    val scope = if (approval.onlyRequestId != null) UiR.string.capability_detail_approval_single else UiR.string.capability_detail_approval_same
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                stringResource(UiR.string.capability_detail_approval_row_format, stringResource(operation), stringResource(scope)),
                style = MaterialTheme.typography.bodyMedium,
            )
            val seconds = remember(approval, clockTick) { remainingSeconds(remainingMillis(approval)) }
            Text(stringResource(UiR.string.capability_detail_approval_remaining_seconds, seconds),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = onRevoke, modifier = Modifier.testTag("revoke-capability-approval:${approval.id}")) {
            Text(stringResource(UiR.string.capability_detail_approval_revoke))
        }
    }
}
