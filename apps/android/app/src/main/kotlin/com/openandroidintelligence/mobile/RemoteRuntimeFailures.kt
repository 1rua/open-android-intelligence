package com.openandroidintelligence.mobile

import android.database.sqlite.SQLiteException
import android.util.Log
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/** 将已知的远程调用与工作区存储失败交由调用方更新状态。 */
internal inline fun <T> runWorkspaceOperation(onFailure: (Throwable) -> T, block: () -> T): T =
    captureWorkspaceStorageFailure { captureWorkspaceRequestFailure(block) }.getOrElse(onFailure)

private inline fun <T> captureWorkspaceRequestFailure(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (failure: TimeoutCancellationException) {
    Result.failure(failure)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IllegalStateException) {
    // RPC 和会话异常均继承此类型，原始对象保留协议错误码。
    Result.failure(failure)
} catch (failure: IllegalArgumentException) {
    Result.failure(failure)
} catch (failure: ArithmeticException) {
    Result.failure(failure)
} catch (failure: NoSuchElementException) {
    // Harness 的工作区流可能在基线到达前正常结束。
    Result.failure(failure)
} catch (failure: IOException) {
    Result.failure(failure)
}

private inline fun <T> captureWorkspaceStorageFailure(block: () -> Result<T>): Result<T> = try {
    block()
} catch (failure: GeneralSecurityException) {
    Result.failure(failure)
} catch (failure: ProviderException) {
    // Android Keystore 生成密钥时可报告提供方故障。
    Result.failure(failure)
} catch (failure: SecurityException) {
    Result.failure(failure)
} catch (failure: SQLiteException) {
    Result.failure(failure)
} catch (failure: ClassCastException) {
    // 偏好设置中旧值的类型可能与当前读取类型不匹配。
    Result.failure(failure)
}

/** 所有句柄都尝试释放后，优先传播协程取消，并附上其他已知失败。 */
internal class RemoteWorkspaceCleanup {
    private var firstFailure: Throwable? = null

    inline fun close(action: () -> Unit) {
        try {
            runWorkspaceOperation(onFailure = { remember(it) }, block = action)
        } catch (cancelled: CancellationException) {
            remember(cancelled)
        }
    }

    fun remember(failure: Throwable) {
        val first = firstFailure
        when {
            first == null -> firstFailure = failure
            first === failure -> Unit
            failure is CancellationException && first !is CancellationException -> {
                failure.addSuppressed(first)
                firstFailure = failure
            }
            else -> first.addSuppressed(failure)
        }
    }

    fun throwIfFailed() {
        firstFailure?.let { throw it }
    }

    fun logFailureOrThrowCancellation(code: String) {
        val failure = firstFailure ?: return
        logRecoverableWorkspaceCleanupFailure(code, failure)
    }
}

internal inline fun logWorkspaceCleanupFailure(code: String, action: () -> Unit) {
    runWorkspaceOperation(onFailure = { logRecoverableWorkspaceCleanupFailure(code, it) }, block = action)
}

internal fun logRecoverableWorkspaceCleanupFailure(code: String, failure: Throwable) {
    if (failure is CancellationException) throw failure
    Log.w("RemoteRuntime", code, failure)
}
