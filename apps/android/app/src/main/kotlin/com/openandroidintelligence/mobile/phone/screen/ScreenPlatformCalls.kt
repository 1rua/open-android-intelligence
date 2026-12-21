package com.openandroidintelligence.screen

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import com.openandroidintelligence.control.ScreenEffectNotStartedException
import com.openandroidintelligence.control.ScreenOperationException
import java.io.IOException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException

/** 亮屏和解锁是两个条件。广播迟到时，派发和交付前仍须核实系统即时状态。 */
internal fun Context.screenBlocked(): Boolean =
    getSystemService(PowerManager::class.java)?.isInteractive != true ||
        getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false

/** 仅处理授权、窗口、节点、编码和系统服务的已知失败。取消始终由调用方处理。 */
internal inline fun <T> screenCall(onFailure: (Exception) -> T, operation: () -> T): T = try {
    operation()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: SecurityException) {
    onFailure(failure)
} catch (failure: IllegalArgumentException) {
    onFailure(failure)
} catch (failure: IllegalStateException) {
    onFailure(failure)
} catch (failure: UnsupportedOperationException) {
    onFailure(failure)
} catch (failure: ScreenEffectNotStartedException) {
    onFailure(failure)
} catch (failure: IOException) {
    onFailure(failure)
}

internal fun <T> screenFailure(failure: Exception, fallback: T): T {
    // 系统异常可能包含包名、正文和节点内容，仅记录类型。
    Logger.getLogger("AndroidScreen").fine("SCREEN_PLATFORM_FAILURE:" + failure.javaClass.simpleName)
    return fallback
}

internal inline fun <T> screenOr(fallback: T, operation: () -> T): T =
    screenCall({ screenFailure(it, fallback) }, operation)

internal fun failScreenRead(failure: Exception, fallback: String = "SCREEN_READ_FAILED"): Nothing {
    if (failure is ScreenOperationException) throw failure
    val code = if (failure is SecurityException) "ACCESSIBILITY_SERVICE_UNAVAILABLE" else fallback
    throw ScreenOperationException(code).initCause(failure)
}
