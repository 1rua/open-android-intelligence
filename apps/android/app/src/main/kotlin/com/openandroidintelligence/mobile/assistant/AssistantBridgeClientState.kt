package com.openandroidintelligence.mobile.assistant

import android.os.Message
import android.os.Messenger
import com.openandroidintelligence.conversation.assistant.AssistantHandoffState
import com.openandroidintelligence.conversation.assistant.AssistantSendReceiptDto
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.mobile.RemoteRuntime
import kotlinx.coroutines.Job

/** 一个客户端的会话与发布状态；全部字段只在主线程读写。 */
internal class AssistantBridgeClientState(
    val reply: Messenger,
    var token: String,
    val scope: AssistantClientScope,
    var account: RemoteActiveAccount?,
    var identity: RemoteRuntime.AssistantWorkspaceIdentity? = null,
    var sendReceipt: AssistantSendReceiptDto? = null,
    var sendNotice: String? = null,
    var handoffJob: Job? = null,
    var sessionToken: String? = null,
    var controller: WorkbenchController? = null,
    var observer: Job? = null,
    /** 界面是否已声明正在展示当前会话（用于抑制原生气泡）。 */
    var visible: Boolean = false,
    /** 单调递增的状态帧序号；接收方据此丢弃乱序帧。 */
    var revision: Long = 0L,
    /** 当前活跃正文延续到终态，避免助理吐字被预算截断。 */
    var protectedReplyId: String? = null,
    var protectedThreadId: String? = null,
    /** 上述结果所属的请求代次；与客户端这一次上滑带来的 `handoffId` 对应。 */
    var handoffId: String? = null,
) {
    private var pendingBridgeRejection: AssistantHandoffResult.Rejected? = null

    /** 最近一次交接尝试的结果；没有请求时不随帧发送。 */
    var handoff: AssistantHandoffResult? = null
        set(value) {
            if (field !== value) pendingBridgeRejection = null
            field = value
        }

    fun rejectBeforePreparation(handoffId: String, reason: String) {
        val rejection = AssistantHandoffResult.Rejected(reason)
        handoff = rejection
        this.handoffId = handoffId
        pendingBridgeRejection = rejection
    }

    fun sendStateFrame(
        frame: Message,
        send: (Message) -> Unit = reply::send,
        onBridgeRejectionSent: (AssistantHandoffResult.Rejected) -> Unit,
    ) {
        val rejection = bridgeRejectionIn(frame)
        send(frame)
        if (rejection == null) return
        // 只有成功发送包含当前拒绝的帧才消费标记，重复回执与后续发布沿用已有结果。
        pendingBridgeRejection = null
        onBridgeRejectionSent(rejection)
    }

    private fun bridgeRejectionIn(frame: Message): AssistantHandoffResult.Rejected? {
        val pending = pendingBridgeRejection ?: return null
        val receipt = frame.data.getString("state")?.let(::decodeState)?.handoff ?: return null
        return pending.takeIf { receipt.handoffId == handoffId && receipt.state == AssistantHandoffState.REJECTED.wireValue }
    }
}
