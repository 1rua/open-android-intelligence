package com.openandroidintelligence.calls

import java.io.IOException
import java.security.GeneralSecurityException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException

/** 固定错误类别，禁止将异常消息、通话记录或系统返回的号码带出设备边界。 */
internal fun <T> diagnosed(failure: Exception, result: T): T {
    Logger.getLogger("CallLog").fine("CALL_LOG_OPERATION_FAILED:" + failure.javaClass.simpleName)
    return result
}

/** 统一存储和平台操作的可恢复故障，取消由最外层任务按协议处理。 */
internal inline fun <T> callOperation(onFailure: (Exception) -> T, operation: () -> T): T = try {
    operation()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IllegalArgumentException) {
    onFailure(failure)
} catch (failure: IllegalStateException) {
    onFailure(failure)
} catch (failure: IOException) {
    onFailure(failure)
} catch (failure: GeneralSecurityException) {
    onFailure(failure)
} catch (failure: SecurityException) {
    onFailure(failure)
} catch (failure: android.database.SQLException) {
    onFailure(failure)
} catch (failure: UnsupportedOperationException) {
    onFailure(failure)
} catch (failure: ArithmeticException) {
    onFailure(failure)
}

internal inline fun <T> callOr(default: T, block: () -> T): T =
    callOperation({ diagnosed(it, default) }, block)

internal inline fun bestEffortAudit(block: () -> Unit) {
    try {
        callOr(Unit, block)
    } catch (failure: CancellationException) {
        // 审计依赖自己的取消不能覆盖原始调用的取消原因或已落盘结果。
        diagnosed(failure, Unit)
    }
}
