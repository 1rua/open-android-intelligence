package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.HarnessSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteBackgroundJobLogEvent
import com.openandroidintelligence.conversation.data.remote.RemoteSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteSessionException
import com.openandroidintelligence.conversation.remote.BackgroundJobItem
import com.openandroidintelligence.conversation.remote.BackgroundJobLogState
import com.openandroidintelligence.conversation.remote.BackgroundJobStatus
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.protocol.RemoteProtocolException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun handleRemoteFailure(onFailure: (Throwable) -> Unit, action: suspend () -> Unit) {
    try {
        action()
    } catch (failure: TimeoutCancellationException) {
        // 请求自己的超时可呈现为错误，调用方取消时继续传播取消。
        currentCoroutineContext().ensureActive()
        onFailure(failure)
    } catch (failure: RemoteRpcException) {
        onFailure(failure)
    } catch (failure: RemoteSessionException) {
        onFailure(failure)
    } catch (failure: RemoteProtocolException) {
        onFailure(failure)
    } catch (failure: ArithmeticException) {
        onFailure(failure)
    } catch (failure: ClosedSendChannelException) {
        onFailure(failure)
    }
}

internal fun SessionQuickControlState.withJobRows(jobs: List<BackgroundJobItem>): SessionQuickControlState {
    val running = jobs.filter { it.status == BackgroundJobStatus.RUNNING }.mapTo(hashSetOf()) { it.id }
    val errors = jobErrorsById.filterKeys { it in running }
    return copy(snapshot = snapshot.copy(jobs = jobs), jobErrorsById = errors,
        jobError = if (errors == jobErrorsById) jobError else errors.values.lastOrNull())
}

internal fun BackgroundJobLogState.appendEvent(event: RemoteBackgroundJobLogEvent): BackgroundJobLogState = copy(
    content = content + event.contentDelta,
    truncatedBefore = truncatedBefore || event.truncatedBefore,
    lossy = lossy || event.lossy,
    nextOffset = event.nextOffset ?: event.openedFromOffset ?: nextOffset,
    loading = false,
)

internal fun SessionQuickControlState.finishJobStop(jobId: String, error: String?): SessionQuickControlState {
    val errors = if (error == null) jobErrorsById - jobId else jobErrorsById + (jobId to error)
    val currentLog = activeJobLog
    val log = if (error != null && currentLog?.jobId == jobId) currentLog.copy(error = error) else currentLog
    return copy(
        activeJobLog = log, killingJobIds = killingJobIds - jobId,
        jobErrorsById = errors, jobError = error ?: errors.values.lastOrNull(),
    )
}

/** Harness 分开发送目录和值。单独刷新目录不撤销已经确认的权限。 */
internal fun SessionPermissionState?.retainHarnessCurrent(
    carrier: RemoteSessionCarrier, previous: SessionPermissionState?,
): SessionPermissionState? {
    if (this == null || carrier !is HarnessSessionCarrier || !supported || !optionsReported) return this
    if (currentReported || currentPreset != null || previous == null) return this
    return copy(currentPreset = previous.currentPreset, currentReported = previous.currentReported)
}

internal fun SessionPermissionState?.withMissingOptions(options: List<PermissionPresetOption>): SessionPermissionState? =
    if (this?.supported == true && !this.optionsReported && options.isNotEmpty()) copy(options = options, optionsReported = true) else this
