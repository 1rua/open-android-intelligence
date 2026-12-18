package com.openandroidintelligence.device.primitives

import java.io.IOException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException

/** 权限、请求格式、连接或系统服务发生可恢复故障时，仅记录故障类型。 */
internal inline fun <T> screenProviderCall(onFailure: (Exception) -> T, block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: SecurityException) {
    onFailure(failure)
} catch (failure: IllegalArgumentException) {
    onFailure(failure)
} catch (failure: IllegalStateException) {
    onFailure(failure)
} catch (failure: IOException) {
    onFailure(failure)
} catch (failure: UnsupportedOperationException) {
    onFailure(failure)
}

internal fun <T> reportProviderFailure(failure: Exception, fallback: T): T {
    Logger.getLogger("RemoteScreenRuntime").fine("SCREEN_PROVIDER_FAILURE:" + failure.javaClass.simpleName)
    return fallback
}
