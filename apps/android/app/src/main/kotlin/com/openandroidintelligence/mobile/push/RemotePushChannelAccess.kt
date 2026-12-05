package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.conversation.data.remote.AcpSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteSessionCarrier
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcCancellationEvidence
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** 每次调用仍属于同一条推送通道，迟到的目录响应与写入不能跨代使用。 */
internal class RemotePushChannel(
    private val channel: RemoteRpcChannel,
    val peer: AuthenticatedRemotePeer,
    val isCurrent: () -> Boolean,
) {
    fun guarded(beforeRequest: () -> Unit = {}): RemoteRpcChannel = guarded(beforeRequest, dispatch = null)

    private fun guarded(beforeRequest: () -> Unit, dispatch: ReferenceDispatch?): RemoteRpcChannel =
        object : RemoteRpcChannel by channel {
            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
                val stage = dispatch?.stage
                requireCurrentBeforeRequest(beforeRequest, stage)
                val result = try {
                    if (dispatch != null && stage == ReferenceStage.SUBMITTING) {
                        dispatch.submit(channel, method, params, requestId, timeoutMs)
                    } else channel.invoke(method, params, requestId, timeoutMs)
                } catch (failure: RemoteRpcException) {
                    throw dispatch?.classify(stage, failure) ?: failure
                }
                if (!isCurrent()) {
                    if (stage == ReferenceStage.PREPARING) throw RemotePushNotDispatched("PUSH_SESSION_CHANGED")
                    error("PUSH_SESSION_CHANGED")
                }
                return result
            }
        }

    private suspend fun requireCurrentBeforeRequest(beforeRequest: () -> Unit, stage: ReferenceStage?) {
        val context = currentCoroutineContext()
        try {
            beforeRequest()
            context.ensureActive()
            if (!isCurrent()) throw RemotePushNotDispatched("PUSH_SESSION_CHANGED")
        } catch (failure: RemotePushNotDispatched) {
            context.ensureActive()
            if (stage != ReferenceStage.AFTER_SUBMISSION) throw failure
            throw IllegalStateException(failure.message, failure)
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
            val dispatch = ReferenceDispatch()
            val carrier = carriers(guarded(beforeSend, dispatch)).firstOrNull { it.backend == target.backend }
                ?: error("PUSH_BACKEND_UNAVAILABLE")
            dispatch.isAcp = carrier is AcpSessionCarrier
            val content = Json.of(mapOf("type" to "text", "text" to Json.canonical(reference.encode())))
            try {
                carrier.dispatchPrompt(target.sessionId, requestId, listOf(content), model = null) {
                    dispatch.beforeSubmission()
                }
            } catch (cancelled: CancellationException) {
                if (cancelled !is RemotePushNotDispatched && dispatch.definitelyNotSubmitted) {
                    cancelled.addSuppressed(UnsubmittedPushReference(reference))
                }
                throw cancelled
            }
        }
    }
}

private enum class ReferenceStage { PREPARING, SUBMITTING, AFTER_SUBMISSION }

/** 准备 RPC 不会把引用提交给会话。回调后的第一条 RPC 才提交引用。 */
private class ReferenceDispatch {
    var isAcp = false
    var stage = ReferenceStage.PREPARING
        private set
    private var submission: RemoteRpcCancellationEvidence? = null
    val definitelyNotSubmitted: Boolean
        get() = stage != ReferenceStage.AFTER_SUBMISSION || submission?.retiredBeforeSend == true

    fun beforeSubmission() {
        check(stage == ReferenceStage.PREPARING)
        stage = ReferenceStage.SUBMITTING
    }

    suspend fun submit(
        channel: RemoteRpcChannel, method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long,
    ): JsonValue {
        val evidence = RemoteRpcCancellationEvidence(channel.scope, requestId)
        return withContext(evidence) {
            stage = ReferenceStage.AFTER_SUBMISSION
            submission = evidence
            channel.invoke(method, params, requestId, timeoutMs)
        }
    }

    fun classify(stage: ReferenceStage?, failure: RemoteRpcException): Exception = when {
        stage == ReferenceStage.PREPARING -> RemotePushNotDispatched(failure.code, failure)
        stage != ReferenceStage.SUBMITTING -> failure
        failure.isLocalNotSent() -> RemotePushNotDispatched(failure.code, failure)
        isAcp && failure.isAcpOwnershipRejection() -> RemotePushNotDispatched(ACP_SESSION_OWNED, failure)
        else -> failure
    }
}

/** 绑定本次调用的引用实例，重试同一投递编号时需要重新取得证据。 */
private class UnsubmittedPushReference(val reference: RemotePushReference) : Throwable(null, null, false, false)

internal fun CancellationException.provesReferenceNotSent(reference: RemotePushReference): Boolean =
    this is RemotePushNotDispatched || suppressed.any { it is UnsubmittedPushReference && it.reference === reference }

private fun RemoteRpcException.isLocalNotSent(): Boolean =
    origin != RemoteRpcFailureOrigin.REMOTE && deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT

// 固定 ACP Host 在把 prompt 交给后端之前检查所有权。仅信任认证 RPC 的明确拒绝。
private fun RemoteRpcException.isAcpOwnershipRejection(): Boolean =
    origin == RemoteRpcFailureOrigin.REMOTE && deliveryOutcome == RemoteDeliveryOutcome.REJECTED &&
        diagnostic?.wireCode == ACP_SESSION_OWNED

private const val ACP_SESSION_OWNED = "CURSOR_SESSION_OWNED"
