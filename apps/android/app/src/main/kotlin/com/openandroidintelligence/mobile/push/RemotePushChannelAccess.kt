package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.conversation.data.remote.AcpSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemotePushResult
import com.openandroidintelligence.conversation.data.remote.RemoteSessionCarrier
import com.openandroidintelligence.conversation.data.remote.dispatchPushText
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcCancellationEvidence
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.coroutines.CoroutineContext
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

    private fun guarded(beforeRequest: () -> Unit, dispatch: TextDispatch?): RemoteRpcChannel =
        object : RemoteRpcChannel by channel {
            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
                val stage = dispatch?.stageFor(method)
                val context = currentCoroutineContext()
                requireCurrentBeforeRequest(beforeRequest, stage, context)
                if (dispatch == null) {
                    val result = channel.invoke(method, params, requestId, timeoutMs)
                    check(isCurrent()) { "PUSH_SESSION_CHANGED" }
                    return result
                }
                // 每片正文与最终提交都在获得发送权后重新核验，随后由 RPC 在同一把锁下认领。
                val guard = RemoteRpcSendGuard(context[RemotePushAttempt]?.authorizationLock ?: dispatch) {
                    requireCurrentBeforeRequest(beforeRequest, stage, context)
                    true
                }
                val result = try {
                    withContext(guard) {
                        if (stage == DispatchStage.SUBMITTING) dispatch.submit(channel, method, params, requestId, timeoutMs)
                        else channel.invoke(method, params, requestId, timeoutMs)
                    }
                } catch (failure: RemoteRpcException) {
                    throw dispatch.classify(stage, failure)
                }
                if (!isCurrent()) {
                    if (stage == DispatchStage.PREPARING) throw RemotePushNotDispatched("PUSH_SESSION_CHANGED")
                    error("PUSH_SESSION_CHANGED")
                }
                return result
            }
        }

    private fun requireCurrentBeforeRequest(beforeRequest: () -> Unit, stage: DispatchStage?, context: CoroutineContext) {
        try {
            beforeRequest()
            context.ensureActive()
            if (!isCurrent()) throw RemotePushNotDispatched("PUSH_SESSION_CHANGED")
        } catch (failure: RemotePushNotDispatched) {
            context.ensureActive()
            if (stage != DispatchStage.AFTER_SUBMISSION) throw failure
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

        override suspend fun sendText(
            requestId: String, text: String, beforeSend: () -> Unit, beginDispatch: () -> Unit,
        ): PushOutcome {
            val dispatch = TextDispatch(beginDispatch)
            val carrier = carriers(guarded(beforeSend, dispatch)).firstOrNull { it.backend == target.backend }
                ?: return PushOutcome.NOT_SENT
            dispatch.isAcp = carrier is AcpSessionCarrier
            try {
                val receipt = carrier.dispatchPushText(target.sessionId, requestId, text, dispatch::beforeSubmission)
                if (!isCurrent()) return PushOutcome.OUTCOME_UNKNOWN
                return when (receipt) {
                    RemotePushResult.DELIVERED -> PushOutcome.DELIVERED
                    RemotePushResult.REJECTED -> PushOutcome.REJECTED
                    RemotePushResult.TOO_LARGE -> PushOutcome.TOO_LARGE
                    RemotePushResult.UNKNOWN -> PushOutcome.OUTCOME_UNKNOWN
                }
            } catch (cancelled: CancellationException) {
                if (cancelled is RemotePushNotDispatched || dispatch.definitelyNotSubmitted) {
                    currentCoroutineContext()[RemotePushAttempt]?.confirmNotSent()
                }
                throw cancelled
            }
        }
    }
}

private enum class DispatchStage { PREPARING, SUBMITTING, AFTER_SUBMISSION }

/** 只有载体指明的提交请求会将正文送入目标会话。准备和后续读取独立校验授权。 */
private class TextDispatch(private val beginDispatch: () -> Unit) {
    var isAcp = false
    private var stage = DispatchStage.PREPARING
    private var submission: RemoteRpcCancellationEvidence? = null
    val definitelyNotSubmitted: Boolean
        get() = stage != DispatchStage.AFTER_SUBMISSION || submission?.retiredBeforeSend == true

    fun beforeSubmission() {
        check(stage == DispatchStage.PREPARING)
        stage = DispatchStage.SUBMITTING
    }

    // 三种载体都只通过直接调用或分片提交派发正文。提交前取消仍会单独关闭传输。
    fun stageFor(method: String): DispatchStage = when {
        stage != DispatchStage.SUBMITTING -> stage
        method.endsWith(".call") || method.endsWith(".transfer.commit") -> DispatchStage.SUBMITTING
        else -> DispatchStage.PREPARING
    }

    suspend fun submit(
        channel: RemoteRpcChannel, method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long,
    ): JsonValue {
        val evidence = RemoteRpcCancellationEvidence(channel.scope, requestId)
        return withContext(evidence) {
            beginDispatch()
            currentCoroutineContext().ensureActive()
            stage = DispatchStage.AFTER_SUBMISSION
            submission = evidence
            channel.invoke(method, params, requestId, timeoutMs)
        }
    }

    fun classify(stage: DispatchStage?, failure: RemoteRpcException): Exception = when {
        stage == DispatchStage.PREPARING -> RemotePushNotDispatched(failure.code, failure)
        stage != DispatchStage.SUBMITTING -> failure
        failure.isLocalNotSent() -> RemotePushNotDispatched(failure.code, failure)
        isAcp && failure.isAcpOwnershipRejection() -> RemotePushNotDispatched(ACP_SESSION_OWNED, failure)
        else -> failure
    }
}

private fun RemoteRpcException.isLocalNotSent(): Boolean =
    origin != RemoteRpcFailureOrigin.REMOTE && deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT

// 固定 ACP Host 在把 prompt 交给后端之前检查所有权。仅信任认证 RPC 的明确拒绝。
private fun RemoteRpcException.isAcpOwnershipRejection(): Boolean =
    origin == RemoteRpcFailureOrigin.REMOTE && deliveryOutcome == RemoteDeliveryOutcome.REJECTED &&
        diagnostic?.wireCode == ACP_SESSION_OWNED

private const val ACP_SESSION_OWNED = "CURSOR_SESSION_OWNED"
