package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

internal const val RTC_ROUTE_TIMEOUT_MILLIS = 5_000L

/** 将 ICE 通知移出原生回调线程，并合并查询期间到达的刷新请求。 */
internal class RtcTransportObserver(
    scope: CoroutineScope,
    private val boundary: RemoteRtcCallbackBoundary,
    private val channelTasks: Executor,
    private val readSelectedTransport: suspend () -> String,
) {
    private val mutableObservedTransport = MutableStateFlow<RemoteTransportType?>(null)
    val observedTransport: StateFlow<RemoteTransportType?> = mutableObservedTransport.asStateFlow()
    private val dispatchPending = AtomicBoolean()
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)
    private val statsRequest = Mutex()
    private val refreshJob = scope.launch(start = CoroutineStart.LAZY) {
        for (ignored in refreshRequests) {
            if (boundary.isClosed) break
            refreshTransport()
        }
    }

    private suspend fun refreshTransport() {
        try {
            selectedTransport()
        } catch (failure: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            logRtcFailure("RTC_ROUTE_REFRESH_TIMEOUT", failure)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            logRtcFailure("RTC_ROUTE_REFRESH_FAILED", failure)
        } catch (failure: IllegalArgumentException) {
            logRtcFailure("RTC_ROUTE_REFRESH_FAILED", failure)
        } catch (failure: IOException) {
            logRtcFailure("RTC_ROUTE_REFRESH_FAILED", failure)
        }
    }

    fun requestRefresh() {
        if (boundary.isClosed || !dispatchPending.compareAndSet(false, true)) return
        val dispatched = boundary.dispatchCallback(channelTasks, closeOnFailure = false) {
            dispatchPending.set(false)
            if (!boundary.isClosed && refreshRequests.trySend(Unit).isSuccess) refreshJob.start()
        }
        if (!dispatched) dispatchPending.set(false)
    }

    suspend fun selectedTransport(): String = withTimeout(RTC_ROUTE_TIMEOUT_MILLIS) {
        // 主动选路与后台刷新共用查询顺序，防止旧结果晚于新结果回填。
        statsRequest.withLock {
            if (boundary.isClosed) throw RemoteRpcException("RTC_CLOSED")
            val raw = readSelectedTransport()
            currentCoroutineContext().ensureActive()
            val updated = RemoteTransportType.fromWireValue(raw)
            if (boundary.isClosed) throw RemoteRpcException("RTC_CLOSED")
            if (updated != null && updated != RemoteTransportType.RELAY) mutableObservedTransport.value = updated
            raw
        }
    }

    fun close() {
        refreshJob.cancel()
        refreshRequests.cancel()
    }
}
