package com.openandroidintelligence.mobile.push

import java.io.IOException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 每轮处理本机撤销，再推进本轮获准的采集和投递。 */
internal suspend fun runDevicePushCycle(
    local: DevicePushRuntime,
    transport: PushTransport,
    revoke: suspend (PushRevocation) -> Unit,
    captureActiveNotifications: () -> Unit,
    captureSmsPage: () -> Boolean,
    onRevocationFailure: (Exception) -> Unit,
): Boolean {
    for (revocation in local.pendingRevocations()) {
        try {
            revoke(revocation)
            local.acknowledgeRevocation(revocation)
        } catch (cancelled: CancellationException) {
            // 任务自身取消时结束本轮，单条撤销失败则留待下轮处理。
            currentCoroutineContext().ensureActive()
            onRevocationFailure(cancelled)
        } catch (failure: IllegalStateException) {
            onRevocationFailure(failure)
        } catch (failure: IOException) {
            onRevocationFailure(failure)
        }
    }
    // 清理失败的记录留待重试，其余仍获准的目标可以继续投递。
    if (local.isCollectionAllowed(PushKind.NOTIFICATION)) captureActiveNotifications()
    val moreSmsPages = if (local.isCollectionAllowed(PushKind.SMS)) captureSmsPage() else false
    val snapshot = local.snapshot()
    if (snapshot.pendingDeliveries > 0 || snapshot.configuration.sms.enabled || snapshot.configuration.notifications.enabled)
        local.deliver(transport)
    return pushCycleComplete(local.maintain(), moreSmsPages)
}

internal fun pushCycleComplete(snapshot: PushSnapshot, moreSmsPages: Boolean): Boolean =
    !moreSmsPages && snapshot.pendingDeliveries == 0 && snapshot.pendingRevocations == 0

/** 系统调度失败时保留已提交队列，并向调用方报告失败。 */
internal fun pushCallbackFailed(code: String, callback: () -> Unit): Boolean = try {
    callback()
    false
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IllegalStateException) {
    reportCallbackFailure(code, failure)
} catch (failure: IllegalArgumentException) {
    reportCallbackFailure(code, failure)
} catch (failure: SecurityException) {
    reportCallbackFailure(code, failure)
}

private fun reportCallbackFailure(code: String, failure: Exception): Boolean {
    Logger.getLogger("DevicePushCycle").warning("$code:${failure.javaClass.simpleName}")
    return true
}
