package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 每次调用仍属于同一条推送通道，迟到的目录响应与写入不能跨代使用。 */
internal class RemotePushChannel(
    private val channel: RemoteRpcChannel,
    val peer: AuthenticatedRemotePeer,
    val isCurrent: () -> Boolean,
) {
    fun guarded(beforeRequest: () -> Unit = {}): RemoteRpcChannel = object : RemoteRpcChannel by channel {
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            currentCoroutineContext().ensureActive()
            requireCurrent(beforeRequest)
            val result = channel.invoke(method, params, requestId, timeoutMs)
            requireCurrent(beforeRequest)
            return result
        }
    }

    private fun requireCurrent(beforeRequest: () -> Unit) {
        beforeRequest()
        check(isCurrent()) { "PUSH_SESSION_CHANGED" }
    }
}
