package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.conversation.data.remote.AcpSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteSessionCarrier
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** 每次调用仍属于同一条推送通道，迟到的目录响应与写入不能跨代使用。 */
internal class RemotePushChannel(
    private val channel: RemoteRpcChannel,
    val peer: AuthenticatedRemotePeer,
    val isCurrent: () -> Boolean,
) {
    fun guarded(beforeRequest: () -> Unit = {}): RemoteRpcChannel = guarded(beforeRequest, push = false)

    private fun guarded(beforeRequest: () -> Unit, push: Boolean): RemoteRpcChannel =
        object : RemoteRpcChannel by channel {
            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
                beforeRequest()
                if (!currentCoroutineContext().isActive || !isCurrent()) throw RemotePushNotDispatched("PUSH_SESSION_CHANGED")
                val result = try {
                    channel.invoke(method, params, requestId, timeoutMs)
                } catch (failure: RemoteRpcException) {
                    // 文本引用走单个提交 RPC。此前的会话准备 RPC 不会提交该引用。
                    // 只接受底层本机的未发帧分级，包括通道关闭、超时未写与并发背压。
                    if (push && failure.isLocalNotSent()) throw RemotePushNotDispatched(failure.code, failure)
                    throw failure
                }
                check(isCurrent()) { "PUSH_SESSION_CHANGED" }
                return result
            }
        }

    fun bindSession(
        target: RemotePushTarget,
        identityCurrent: () -> Boolean,
        carriers: (RemoteRpcChannel) -> List<RemoteSessionCarrier>,
    ): RemotePushSession = object : RemotePushSession {
        override val target = target
        override fun isCurrent(): Boolean = this@RemotePushChannel.isCurrent() && identityCurrent()

        override suspend fun notifyReference(requestId: String, reference: RemotePushReference, beforeSend: () -> Unit) {
            val carrier = carriers(guarded(beforeSend, push = true)).firstOrNull { it.backend == target.backend }
                ?: error("PUSH_BACKEND_UNAVAILABLE")
            val content = Json.of(mapOf("type" to "text", "text" to Json.canonical(reference.encode())))
            try {
                carrier.prompt(target.sessionId, requestId, listOf(content))
            } catch (failure: RemoteRpcException) {
                if (carrier is AcpSessionCarrier && failure.isAcpOwnershipRejection()) {
                    throw RemotePushNotDispatched(ACP_SESSION_OWNED, failure)
                }
                throw failure
            }
        }
    }
}

private fun RemoteRpcException.isLocalNotSent(): Boolean =
    origin != RemoteRpcFailureOrigin.REMOTE && deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT

// 固定 ACP Host 在把 prompt 交给后端之前检查所有权。仅信任认证 RPC 的明确拒绝。
private fun RemoteRpcException.isAcpOwnershipRejection(): Boolean =
    origin == RemoteRpcFailureOrigin.REMOTE && deliveryOutcome == RemoteDeliveryOutcome.REJECTED &&
        diagnostic?.wireCode == ACP_SESSION_OWNED

private const val ACP_SESSION_OWNED = "CURSOR_SESSION_OWNED"
