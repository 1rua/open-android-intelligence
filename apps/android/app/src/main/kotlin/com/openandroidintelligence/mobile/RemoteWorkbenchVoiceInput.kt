package com.openandroidintelligence.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.conversation.voice.VoiceRecorder
import com.openandroidintelligence.conversation.voice.VoiceRecorderState
import com.openandroidintelligence.conversation.voice.RecordedVoice
import com.openandroidintelligence.conversation.voice.VoiceRejection
import com.openandroidintelligence.conversation.voice.activeRecording
import com.openandroidintelligence.conversation.voice.voiceRejectionMessage
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 工作台语音录制的界面控制句柄。 */
internal data class RemoteVoiceInputController(
    val activeRecording: ActiveVoiceRecording?,
    val start: () -> Unit,
    val cancel: () -> Unit,
    val finish: () -> Unit,
)

private typealias VoiceDeliveryTarget = Pair<WorkbenchController, String?>

private const val VOICE_LOG_TAG = "RemoteVoiceInput"

/** 管理远端工作台的录音生命周期、权限请求与安全交付。 */
@Composable
internal fun rememberRemoteVoiceInput(
    app: OpenAndroidIntelligenceApplication,
    runtime: RemoteRuntime,
    activity: ComponentActivity,
    controller: WorkbenchController?,
    snackbar: SnackbarHostState,
    notice: (String) -> Unit,
): RemoteVoiceInputController {
    val uiScope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val voiceTarget = remember { AtomicReference<VoiceDeliveryTarget?>(null) }
    val sendingTarget = remember { AtomicReference<VoiceDeliveryTarget?>(null) }
    var permissionTarget by remember { mutableStateOf<VoiceDeliveryTarget?>(null) }
    val startFailure = remember { AtomicBoolean(false) }

    val recorder = remember(app) {
        createRemoteVoiceRecorder(app, runtime, uiScope, sendingTarget, startFailure, notice)
    }
    DisposableEffect(recorder) { onDispose { recorder.close() } }

    val voiceState by recorder.state.collectAsState()
    val cancelRecording: () -> Unit = { if (recorder.cancel()) voiceTarget.set(null) }
    val finishRecording: () -> Unit = { finishRemoteRecordedVoice(runtime, recorder, voiceTarget, sendingTarget) }
    val beginRecording: (VoiceDeliveryTarget) -> Unit = { target ->
        startRemoteRecordedVoice(app, runtime, voiceState, target, recorder, voiceTarget, startFailure, notice)
    }
    val audioPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val target = permissionTarget
        permissionTarget = null
        if (granted && target != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            beginRecording(target)
        } else if (!granted) {
            uiScope.launch { showRemoteAudioPermissionDenied(activity, snackbar) }
        }
    }
    val startVoiceInput: () -> Unit = {
        requestRemoteVoiceInput(
            app = app,
            activity = activity,
            controller = controller,
            voiceState = voiceState,
            permissionTarget = permissionTarget,
            onSetPermissionTarget = { permissionTarget = it },
            onRequestPermission = { audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
            onBeginRecording = beginRecording,
            notice = notice,
        )
    }

    BindRemoteVoiceLifecycle(controller, lifecycle, recorder, voiceTarget) {
        permissionTarget = null
        cancelRecording()
    }
    return RemoteVoiceInputController(
        activeRecording = voiceState.activeRecording(),
        start = startVoiceInput,
        cancel = cancelRecording,
        finish = finishRecording,
    )
}

private fun createRemoteVoiceRecorder(
    app: OpenAndroidIntelligenceApplication,
    runtime: RemoteRuntime,
    uiScope: CoroutineScope,
    sendingTarget: AtomicReference<VoiceDeliveryTarget?>,
    startFailure: AtomicBoolean,
    notice: (String) -> Unit,
): VoiceRecorder = VoiceRecorder.create(
    context = app,
    onRecorded = { voice, sessionKey ->
        deliverRecordedVoice(app, runtime, uiScope, sendingTarget, voice, sessionKey, notice)
    },
    onRejected = { rejection ->
        if (rejection != VoiceRejection.ALREADY_SENDING) sendingTarget.set(null)
        val message = resolveVoiceRejectionNotice(app, rejection, startFailure)
        uiScope.launch { notice(message) }
    },
)

private fun deliverRecordedVoice(
    app: OpenAndroidIntelligenceApplication,
    runtime: RemoteRuntime,
    uiScope: CoroutineScope,
    sendingTarget: AtomicReference<VoiceDeliveryTarget?>,
    voice: RecordedVoice,
    sessionKey: String?,
    notice: (String) -> Unit,
) {
    if (uiScope.coroutineContext[Job]?.isActive != true) {
        voice.close()
        sendingTarget.set(null)
        return
    }
    val target = sendingTarget.get()
    uiScope.launch {
        try {
            sendRecordedVoiceToTarget(app, runtime, target, voice, sessionKey, notice)
        } catch (error: IOException) {
            Log.w(VOICE_LOG_TAG, "语音附件读取失败", error)
            notice(app.getString(UiR.string.remote_voice_not_sent))
        } catch (error: IllegalStateException) {
            Log.w(VOICE_LOG_TAG, "语音附件状态异常", error)
            notice(app.getString(UiR.string.remote_voice_not_sent))
        } catch (error: IllegalArgumentException) {
            Log.w(VOICE_LOG_TAG, "语音附件参数无效", error)
            notice(app.getString(UiR.string.remote_voice_not_sent))
        } catch (error: SecurityException) {
            Log.w(VOICE_LOG_TAG, "语音附件权限受限", error)
            notice(app.getString(UiR.string.remote_voice_not_sent))
        } finally {
            voice.close()
            sendingTarget.set(null)
        }
    }
}

private suspend fun sendRecordedVoiceToTarget(
    app: OpenAndroidIntelligenceApplication,
    runtime: RemoteRuntime,
    target: VoiceDeliveryTarget?,
    voice: RecordedVoice,
    sessionKey: String?,
    notice: (String) -> Unit,
) {
    when {
        target == null -> notice(app.getString(UiR.string.remote_voice_lost))
        runtime.controller.value !== target.first -> notice(app.getString(UiR.string.remote_voice_target_changed))
        target.first.state.value.activeThreadId != sessionKey -> notice(app.getString(UiR.string.remote_voice_target_changed))
        !target.first.sendVoiceAttachment(voice.selection(), target.second) -> notice(app.getString(UiR.string.remote_voice_not_sent))
    }
}

private fun resolveVoiceRejectionNotice(
    app: OpenAndroidIntelligenceApplication,
    rejection: VoiceRejection,
    startFailure: AtomicBoolean,
): String = when {
    rejection != VoiceRejection.RECORDING_FAILED -> voiceRejectionMessage(rejection)
    startFailure.getAndSet(false) -> app.getString(UiR.string.perm_audio_error_start_failed)
    else -> app.getString(UiR.string.remote_voice_failed)
}

private fun finishRemoteRecordedVoice(
    runtime: RemoteRuntime,
    recorder: VoiceRecorder,
    voiceTarget: AtomicReference<VoiceDeliveryTarget?>,
    sendingTarget: AtomicReference<VoiceDeliveryTarget?>,
) {
    if (sendingTarget.get() != null) return
    val target = voiceTarget.getAndSet(null)
    sendingTarget.set(target)
    val accepted = recorder.send { runtime.controller.value?.state?.value?.activeThreadId }
    if (!accepted) sendingTarget.set(null)
}

private fun startRemoteRecordedVoice(
    app: OpenAndroidIntelligenceApplication,
    runtime: RemoteRuntime,
    voiceState: VoiceRecorderState,
    target: VoiceDeliveryTarget,
    recorder: VoiceRecorder,
    voiceTarget: AtomicReference<VoiceDeliveryTarget?>,
    startFailure: AtomicBoolean,
    notice: (String) -> Unit,
) {
    when {
        runtime.controller.value !== target.first || target.first.state.value.activeThreadId != target.second ->
            notice(app.getString(UiR.string.remote_voice_restart_after_switch))
        !target.first.canSendVoiceAttachment(target.second) ->
            notice(app.getString(UiR.string.remote_voice_wait))
        voiceState is VoiceRecorderState.Sending ->
            notice(voiceRejectionMessage(VoiceRejection.ALREADY_SENDING))
        voiceState is VoiceRecorderState.Idle -> {
            voiceTarget.set(target)
            startFailure.set(true)
            val started = recorder.start(target.second)
            startFailure.set(false)
            if (!started) voiceTarget.compareAndSet(target, null)
        }
    }
}

private fun requestRemoteVoiceInput(
    app: OpenAndroidIntelligenceApplication,
    activity: ComponentActivity,
    controller: WorkbenchController?,
    voiceState: VoiceRecorderState,
    permissionTarget: VoiceDeliveryTarget?,
    onSetPermissionTarget: (VoiceDeliveryTarget) -> Unit,
    onRequestPermission: () -> Unit,
    onBeginRecording: (VoiceDeliveryTarget) -> Unit,
    notice: (String) -> Unit,
) {
    when {
        controller == null -> notice(app.getString(UiR.string.remote_conversation_not_ready))
        !controller.canSendVoiceAttachment(controller.state.value.activeThreadId) -> notice(app.getString(UiR.string.remote_voice_wait))
        voiceState is VoiceRecorderState.Sending -> notice(voiceRejectionMessage(VoiceRejection.ALREADY_SENDING))
        voiceState is VoiceRecorderState.Idle && permissionTarget == null -> {
            val target = controller to controller.state.value.activeThreadId
            val granted = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                onBeginRecording(target)
            } else {
                onSetPermissionTarget(target)
                onRequestPermission()
            }
        }
    }
}

@Composable
private fun BindRemoteVoiceLifecycle(
    controller: WorkbenchController?,
    lifecycle: Lifecycle,
    recorder: VoiceRecorder,
    voiceTarget: AtomicReference<VoiceDeliveryTarget?>,
    onStopCancel: () -> Unit,
) {
    LaunchedEffect(controller) {
        val active = controller ?: return@LaunchedEffect
        active.state.collect { value -> if (recorder.onSessionChanged(value.activeThreadId)) voiceTarget.set(null) }
    }
    DisposableEffect(lifecycle, recorder) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) onStopCancel()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            onStopCancel()
        }
    }
}
