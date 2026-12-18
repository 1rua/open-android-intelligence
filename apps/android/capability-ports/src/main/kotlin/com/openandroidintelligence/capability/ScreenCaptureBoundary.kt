package com.openandroidintelligence.capability

import java.nio.BufferUnderflowException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException

/** 系统可能撤回投屏许可或在取帧时关闭显示器，只记录失败类型，避免输出窗口与像素内容。 */
internal inline fun <T> captureBoundary(onFailure: () -> T, block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: SecurityException) {
    screenFailure(failure, onFailure)
} catch (failure: IllegalStateException) {
    screenFailure(failure, onFailure)
} catch (failure: IllegalArgumentException) {
    screenFailure(failure, onFailure)
} catch (failure: UnsupportedOperationException) {
    screenFailure(failure, onFailure)
} catch (failure: BufferUnderflowException) {
    screenFailure(failure, onFailure)
} catch (failure: android.os.RemoteException) {
    screenFailure(failure, onFailure)
}

internal inline fun <T> screenFailure(failure: Exception, onFailure: () -> T): T {
    Logger.getLogger("ScreenCapture").fine("CAPTURE_UNAVAILABLE:" + failure.javaClass.simpleName)
    return onFailure()
}
