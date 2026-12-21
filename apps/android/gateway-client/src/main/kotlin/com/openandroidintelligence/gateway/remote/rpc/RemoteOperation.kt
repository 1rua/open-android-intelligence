package com.openandroidintelligence.gateway.remote.rpc

import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException

/** 网络和本地凭据操作共用的可恢复异常边界。保留异常对象供上层按协议分类，取消立即传播。 */
internal inline fun <T> remoteOperation(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IOException) {
    Result.failure(failure)
} catch (failure: IllegalStateException) {
    Result.failure(failure)
} catch (failure: IllegalArgumentException) {
    Result.failure(failure)
} catch (failure: SecurityException) {
    Result.failure(failure)
} catch (failure: GeneralSecurityException) {
    Result.failure(failure)
} catch (failure: ProviderException) {
    Result.failure(failure)
} catch (failure: TimeoutException) {
    Result.failure(failure)
} catch (failure: UnsupportedOperationException) {
    Result.failure(failure)
}

/** 仅输出固定阶段与错误类型，禁止把凭据、对端消息和本地路径写入诊断。 */
internal fun recordRemoteFailure(stage: String, failure: Throwable) {
    java.util.logging.Logger.getLogger("Remote").warning(stage + ":" + failure.javaClass.simpleName)
}
