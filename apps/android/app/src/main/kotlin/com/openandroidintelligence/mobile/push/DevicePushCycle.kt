package com.openandroidintelligence.mobile.push

import java.util.logging.Logger
import kotlinx.coroutines.CancellationException

/** 每轮处理获准的采集和投递。结果未明的请求不再触发重试。 */
internal suspend fun runDevicePushCycle(
    local: DevicePushRuntime,
    transport: PushTransport,
    captureActiveNotifications: () -> Unit,
    captureSmsPage: () -> Boolean,
): Boolean {
    if (local.isCollectionAllowed(PushKind.NOTIFICATION)) captureActiveNotifications()
    val moreSmsPages = if (local.isCollectionAllowed(PushKind.SMS)) captureSmsPage() else false
    local.deliver(transport)
    return pushCycleComplete(local.maintain(), moreSmsPages)
}

internal fun pushCycleComplete(snapshot: PushSnapshot, moreSmsPages: Boolean): Boolean =
    !moreSmsPages && snapshot.pendingDeliveries == snapshot.unknownDeliveries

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
