package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.CancellationException

/** 原生方法可能同步等待另一个线程的回调。生命周期锁只保护准入和在途计数。 */
internal class RemoteRtcCallbackBoundary(
    private val cleanup: () -> Unit,
    private val onClosing: () -> Unit,
    private val executor: Executor,
) {
    private val lifecycle = Any()
    private var inFlight = 0
    @Volatile var isClosed = false
        private set

    fun callback(action: () -> Unit): Boolean {
        if (!enter()) return false
        runCallback(closeOnFailure = true, action)
        return true
    }

    /** 等待异步移交结束才释放 PeerConnection，非关键的观测事件可在失败时丢弃。 */
    fun dispatchCallback(dispatcher: Executor, closeOnFailure: Boolean = true, action: () -> Unit): Boolean {
        if (!enter()) return false
        try {
            dispatcher.execute { runCallback(closeOnFailure, action) }
        } catch (failure: RejectedExecutionException) {
            logRtcFailure("RTC_CALLBACK_DISPATCH_REJECTED", failure)
            try { if (closeOnFailure) close() } finally { leave() }
            return false
        }
        return true
    }

    private fun runCallback(closeOnFailure: Boolean, action: () -> Unit) {
        var completed = false
        try {
            reportCallbackFailure("RTC_CALLBACK_FAILED") {
                action()
                completed = true
            }
        } finally {
            finishCall(completed, closeOnFailure)
        }
    }

    fun <T> native(closeOnFailure: Boolean = true, action: () -> T): T {
        if (!enter()) throw RemoteRpcException("RTC_CLOSED")
        var completed = false
        try {
            return action().also { completed = true }
        } finally {
            finishCall(completed, closeOnFailure)
        }
    }

    private fun finishCall(completed: Boolean, closeOnFailure: Boolean) {
        try {
            if (!completed && closeOnFailure) close()
        } finally {
            leave()
        }
    }

    fun close() {
        synchronized(lifecycle) {
            if (isClosed) return
            isClosed = true
            // 关闭通知也占一个在途名额，确保清理发生在通知结束后。
            inFlight++
        }
        try {
            reportCallbackFailure("RTC_CLOSE_NOTIFICATION_FAILED", onClosing)
        } finally {
            leave()
        }
    }

    private fun enter(): Boolean = synchronized(lifecycle) {
        if (isClosed) return@synchronized false
        inFlight++
        true
    }

    private fun leave() {
        val scheduleCleanup = synchronized(lifecycle) {
            inFlight--
            isClosed && inFlight == 0
        }
        if (scheduleCleanup) executor.execute {
            reportCallbackFailure("RTC_CLEANUP_FAILED", cleanup)
        }
    }

    private inline fun reportCallbackFailure(event: String, action: () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            logRtcFailure(event, failure)
        } catch (failure: IllegalArgumentException) {
            logRtcFailure(event, failure)
        } catch (failure: IOException) {
            logRtcFailure(event, failure)
        } catch (failure: RejectedExecutionException) {
            logRtcFailure(event, failure)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            logRtcFailure(event, failure)
        }
    }
}
