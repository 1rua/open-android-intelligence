package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.HarnessSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteBackgroundJobLogEvent
import com.openandroidintelligence.conversation.data.remote.RemoteQuickControlUpdate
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

/** 未提供目录时才沿用上次报告，空列表表示宿主已经撤回全部选项。 */
internal fun SessionPermissionState?.withMissingOptions(options: List<PermissionPresetOption>?): SessionPermissionState? =
    if (this?.supported == true && !optionsReported && options != null) copy(options = options, optionsReported = true) else this

internal val SessionPermissionState?.reportedOptions: List<PermissionPresetOption>?
    get() = this?.takeIf { it.supported && it.optionsReported }?.options

/** 只有经过当前会话归属与来源检查的快照才能更新控制流的目录。 */
internal fun RemoteSessionCarrier.rememberProjectedOptions(id: String, permission: SessionPermissionState?) {
    if (this is HarnessSessionCarrier && permission?.optionsReported == true) retainPermissionOptions(id, permission)
}

/** 回读明确报告的字段优先，缺失时才沿用切换期间最新推送，包括空目录。 */
internal fun SessionQuickControlState.finishPermissionSelection(
    carrier: RemoteSessionCarrier,
    pending: RemoteQuickControlUpdate.PermissionUpdated?,
    readback: SessionPermissionState?,
    error: String?,
): SessionQuickControlState {
    val latest = if (pending != null) pending.permission else snapshot.permission
    val permission = readback.withMissingOptions(latest.reportedOptions).retainHarnessCurrent(carrier, latest) ?: latest
    val result = permission?.copy(busy = false, error = error ?: permission.error)
    return copy(snapshot = snapshot.copy(permission = result), permissionError = error)
}
