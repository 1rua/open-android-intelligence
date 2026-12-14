package com.openandroidintelligence.mobile

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.ButtonDefaults
import com.openandroidintelligence.design.components.AppLoadingIndicator
import com.openandroidintelligence.conversation.theme.Dimensions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.openandroidintelligence.ui.resources.R as UiR

/** 只有协议要求的服务器/Host 确认和电脑验证码步骤；验证码不提供复制或分享入口。 */
@Composable
fun RemotePairingDialog(bridge: RemoteLoginEntryBridge) {
    val state by bridge.state.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, bridge) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) bridge.setForeground(true)
            if (event == Lifecycle.Event.ON_STOP) bridge.setForeground(false)
        }
        lifecycle.addObserver(observer)
        bridge.setForeground(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        onDispose { lifecycle.removeObserver(observer); bridge.setForeground(false) }
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { bridge.scanned(it.contents) }
    val prompt = stringResource(UiR.string.remote_pairing_scan_prompt)
    LaunchedEffect(state.scanRequested) {
        if (state.scanRequested) {
            try {
                scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt(prompt)
                    .setBeepEnabled(false).setBarcodeImageEnabled(false).setOrientationLocked(false)
                    .setCaptureActivity(RemotePairingCaptureActivity::class.java))
            } catch (_: Exception) { bridge.scannerUnavailable() }
        }
    }
    val visible = state.awaitingBrowser || state.pairingState != null
    if (!visible) return
    RemotePairingAlertDialog(state, bridge::cancel, bridge::confirmOrigin, bridge::confirmHost, bridge::retryPairing)
}

@Composable
internal fun RemotePairingAlertDialog(
    state: RemoteLoginEntryState,
    onCancel: () -> Unit,
    onConfirmOrigin: () -> Unit,
    onConfirmHost: () -> Unit,
    onRetry: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(
            // 仅核对服务与电脑身份时须显式关闭，浏览器等待、验证码和恢复步骤沿用外部点击取消。
            dismissOnClickOutside = state.awaitingBrowser || (state.pairingState != "origin" && state.pairingState != "confirm"),
            securePolicy = SecureFlagPolicy.SecureOn,
        ),
        title = { Text(stringResource(if (state.awaitingBrowser) UiR.string.remote_oauth_wait_title else UiR.string.remote_pairing_title)) },
        text = { RemotePairingDialogBody(state) },
        confirmButton = { RemotePairingConfirmButton(state, onConfirmOrigin, onConfirmHost, onRetry) },
        dismissButton = { TextButton(shapes = ButtonDefaults.shapes(), onClick = onCancel) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@Composable
private fun RemotePairingDialogBody(state: RemoteLoginEntryState) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact)) {
        when {
            state.awaitingBrowser -> Text(stringResource(UiR.string.remote_oauth_wait_body))
            state.pairingState == "origin" -> Text(stringResource(UiR.string.remote_pairing_origin_body))
            state.session != null -> {
                Text(stringResource(UiR.string.remote_pairing_host_identity, state.session.hostName, state.session.fingerprint))
                if (state.pairingState == "confirm") Text(stringResource(UiR.string.remote_pairing_confirm_body))
                else {
                    state.verificationCode?.let { Text(it, style = MaterialTheme.typography.headlineLarge, modifier = Modifier.fillMaxWidth()) }
                    Text(stringResource(UiR.string.remote_pairing_code_body))
                }
            }
        }
        if (state.busy && !state.awaitingBrowser) AppLoadingIndicator()
        if (state.errorCode != null) {
            Text(
                stringResource(UiR.string.remote_pairing_retry_body),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun RemotePairingConfirmButton(
    state: RemoteLoginEntryState,
    onConfirmOrigin: () -> Unit,
    onConfirmHost: () -> Unit,
    onRetry: () -> Unit,
) {
    when (state.pairingState) {
        "origin" -> TextButton(shapes = ButtonDefaults.shapes(), onClick = onConfirmOrigin, enabled = !state.busy) {
            Text(stringResource(UiR.string.remote_pairing_confirm_origin))
        }
        "confirm" -> TextButton(shapes = ButtonDefaults.shapes(), onClick = onConfirmHost, enabled = !state.busy) {
            Text(stringResource(UiR.string.remote_pairing_confirm_host))
        }
        else -> if (state.errorCode != null && !state.awaitingBrowser) {
            TextButton(shapes = ButtonDefaults.shapes(), onClick = onRetry) { Text(stringResource(UiR.string.remote_pairing_recover)) }
        }
    }
}
